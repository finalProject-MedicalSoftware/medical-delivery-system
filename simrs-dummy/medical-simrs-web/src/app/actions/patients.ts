"use server";

import prisma from "@/lib/prisma";
import { Prisma } from "@prisma/client";
import { requirePermission } from "@/lib/auth";
import { PERMISSION_CODES } from "@/lib/rbac";
import { patientSchema } from "@/lib/validations";
import { createPatient } from "@/lib/master-data";
import { claimBedForPatient, releaseBedIfUnused } from "@/lib/bed-availability";
import { ACTIVE_DELIVERY_STATUSES, requestStatusAfter } from "@/lib/delivery-status";
import { enqueueOutbox } from "@/lib/outbox";
import { parseAllergies } from "@/lib/clinical";
import { revalidatePath } from "next/cache";

/**
 * Ubah error teknis jadi pesan ramah untuk UI.
 * P2003 pada audit berarti actorId sesi tidak ada di DB (sesi basi
 * setelah reset/seed). UNAUTHORIZED berarti sesi hilang atau user
 * dinonaktifkan. Keduanya pulih dengan logout lalu login ulang.
 */
function patientActionError(e: unknown, fallback: string): string {
  if (e instanceof Prisma.PrismaClientKnownRequestError && e.code === "P2003") {
    return "Sesi login tidak valid (data akun berubah setelah reset). Silakan logout lalu login ulang.";
  }
  if (e instanceof Error) {
    if (e.message.startsWith("UNAUTHORIZED")) {
      return "Sesi Anda kedaluwarsa atau akun berubah. Silakan logout lalu login ulang.";
    }
    return e.message;
  }
  return fallback;
}

export async function createPatientAction(
  formData: FormData
): Promise<{ ok: boolean; to?: string; error?: string }> {
  let actor;
  try {
    actor = await requirePermission(PERMISSION_CODES.MASTER_MANAGE);
  } catch (e) {
    return { ok: false, error: patientActionError(e, "Gagal menambah pasien") };
  }

  const raw = {
    mrn: ((formData.get("mrn") as string) || "").trim().toUpperCase(),
    fullName: ((formData.get("fullName") as string) || "").trim(),
    dateOfBirth: formData.get("dateOfBirth") as string,
    gender: formData.get("gender") as string,
    roomCode: (formData.get("roomCode") as string) || null,
    bedId: (formData.get("bedId") as string) || null,
    notes: (formData.get("notes") as string) || null,
    diagnosis: ((formData.get("diagnosis") as string) || "").trim() || null,
    isInfectious: formData.get("isInfectious") === "1",
    allergies: parseAllergies(formData.get("allergies") as string),
  };

  const parsed = patientSchema.safeParse(raw);
  if (!parsed.success) {
    return { ok: false, error: parsed.error.issues[0].message };
  }

  let patientId: string;
  try {
    const patient = await createPatient(parsed.data, actor.userId);
    patientId = patient.id;
  } catch (e) {
    return { ok: false, error: patientActionError(e, "Gagal menambah pasien") };
  }

  // Tanpa ruang rawat: arahkan ke detail agar alert + CTA buat resep terlihat.
  revalidatePath("/pasien");
  revalidatePath("/bangsal");
  return {
    ok: true,
    to: parsed.data.roomCode ? "/pasien" : `/pasien/${patientId}`,
  };
}

export async function updatePatientAction(
  formData: FormData
): Promise<{ ok: boolean; to?: string; error?: string }> {
  let actor;
  try {
    actor = await requirePermission(PERMISSION_CODES.MASTER_MANAGE);
  } catch (e) {
    return { ok: false, error: patientActionError(e, "Gagal mengubah pasien") };
  }

  const patientId = formData.get("patientId") as string;
  if (!patientId) return { ok: false, error: "ID pasien tidak valid" };

  const raw = {
    mrn: ((formData.get("mrn") as string) || "").trim().toUpperCase(),
    fullName: ((formData.get("fullName") as string) || "").trim(),
    dateOfBirth: formData.get("dateOfBirth") as string,
    gender: formData.get("gender") as string,
    roomCode: (formData.get("roomCode") as string) || null,
    bedId: (formData.get("bedId") as string) || null,
    notes: (formData.get("notes") as string) || null,
    diagnosis: ((formData.get("diagnosis") as string) || "").trim() || null,
    isInfectious: formData.get("isInfectious") === "1",
    allergies: parseAllergies(formData.get("allergies") as string),
  };

  const parsed = patientSchema.safeParse(raw);
  if (!parsed.success) {
    return { ok: false, error: parsed.error.issues[0].message };
  }

  const existing = await prisma.patient.findUnique({ where: { id: patientId } });
  if (!existing) return { ok: false, error: "Pasien tidak ditemukan" };

  const mrnTaken = await prisma.patient.findFirst({
    where: { mrn: parsed.data.mrn, NOT: { id: patientId } },
    select: { id: true },
  });
  if (mrnTaken) {
    return { ok: false, error: `Nomor MRN '${parsed.data.mrn}' sudah dipakai pasien lain` };
  }

  // Pindah ruang saat ada pengantaran aktif membuat tujuan robot salah: tolak.
  if ((existing.roomCode ?? null) !== (parsed.data.roomCode ?? null)) {
    const active = await prisma.deliveryRequest.findFirst({
      where: { prescription: { patientId }, status: { in: ACTIVE_DELIVERY_STATUSES } },
      select: { requestCode: true },
    });
    if (active) {
      return {
        ok: false,
        error: `Pasien punya pengantaran aktif (${active.requestCode}). Selesaikan atau batalkan dulu sebelum memindahkan ruang.`,
      };
    }
  }

  // Tanpa ruang tidak ada bed. Ganti ruang tanpa pilih bed melepas bed lama.
  const newBedId = parsed.data.roomCode ? (parsed.data.bedId ?? null) : null;
  if (parsed.data.roomCode && !newBedId) {
    return { ok: false, error: `Pilih bed untuk ruang ${parsed.data.roomCode}. Bila penuh, pilih ruang lain.` };
  }

  try {
    await prisma.$transaction(async (tx) => {
      await tx.patient.update({
        where: { id: patientId },
        data: {
          mrn: parsed.data.mrn,
          fullName: parsed.data.fullName,
          dateOfBirth: new Date(parsed.data.dateOfBirth),
          gender: parsed.data.gender,
          roomCode: parsed.data.roomCode,
          bedId: newBedId,
          notes: parsed.data.notes,
          diagnosis: parsed.data.diagnosis,
          isInfectious: parsed.data.isInfectious,
          allergies: parsed.data.allergies,
        },
      });

      if (newBedId && parsed.data.roomCode) {
        await claimBedForPatient(tx, {
          patientId,
          roomCode: parsed.data.roomCode,
          bedId: newBedId,
          previousBedId: existing.bedId,
        });
      } else if (existing.bedId) {
        await releaseBedIfUnused(tx, existing.bedId, patientId);
      }

      await tx.auditLog.create({
        data: {
          entityType: "PATIENT",
          entityId: patientId,
          action: (existing.roomCode ?? null) !== (parsed.data.roomCode ?? null) || existing.bedId !== newBedId ? "TRANSFER_PATIENT" : "UPDATE_PATIENT",
          actorId: actor.userId,
          details: {
            mrn: parsed.data.mrn,
            fullName: parsed.data.fullName,
            fromRoom: existing.roomCode ?? null,
            toRoom: parsed.data.roomCode ?? null,
          },
        },
      });
    });
  } catch (e) {
    return { ok: false, error: patientActionError(e, "Gagal mengubah pasien") };
  }

  revalidatePath("/pasien");
  revalidatePath("/bangsal");
  return { ok: true, to: `/pasien/${patientId}` };
}

export async function dischargePatientAction(
  patientId: string,
  note?: string
): Promise<{ success: boolean; error?: string }> {
  let actor;
  try {
    actor = await requirePermission(PERMISSION_CODES.MASTER_MANAGE);
  } catch (e) {
    return { success: false, error: patientActionError(e, "Gagal menyelesaikan perawatan") };
  }

  const existing = await prisma.patient.findUnique({ where: { id: patientId } });
  if (!existing) return { success: false, error: "Pasien tidak ditemukan" };
  if (existing.dischargedAt) {
    return { success: false, error: "Pasien sudah selesai rawat inap" };
  }

  // Robot masih di jalan: tunggu atau batalkan dulu. Lewat 60 menit tanpa kabar dianggap terputus (batas misi NEVO).
  const running = await prisma.deliveryRequest.findFirst({
    where: { prescription: { patientId }, status: { in: ["PENDING_INTEGRATION", "IN_TRANSIT"] },
      updatedAt: { gt: new Date(Date.now() - 60 * 60_000) } },
    select: { id: true },
  });
  if (running) {
    return { success: false, error: "Robot sedang mengantar obat ke pasien ini. Tunggu sampai tiba atau batalkan misinya di web monitoring." };
  }

  try {
    await prisma.$transaction(async (tx) => {
      // Permintaan obat yang belum tiba ditutup; yang sudah tiba tetap menjadi riwayat.
      const open = await tx.deliveryRequest.findMany({
        where: { prescription: { patientId }, status: { in: ["DELIVERY_REQUESTED", "PENDING_INTEGRATION", "IN_TRANSIT"] } },
        select: { id: true, requestCode: true, status: true,
          events: { where: { statusAfter: { in: ["PENDING_INTEGRATION", "ARRIVED_AT_ROOM"] } }, select: { statusAfter: true } } },
      });
      for (const d of open) {
        const notes = "Ditutup karena pasien selesai rawat inap";
        const everArrived = d.events.some((e) => e.statusAfter === "ARRIVED_AT_ROOM");
        const changed = await tx.deliveryRequest.updateMany({
          where: { id: d.id, status: d.status },
          data: { status: requestStatusAfter("CANCELLED", everArrived) },
        });
        if (changed.count !== 1) throw new Error("Status pengantaran baru saja berubah. Muat ulang halaman lalu coba lagi.");
        await tx.deliveryEvent.create({
          data: { deliveryRequestId: d.id, eventType: "STATUS_CHANGE", statusBefore: d.status, statusAfter: "CANCELLED",
            actorId: actor.userId, isSimulation: false, notes, payload: { source: "simrs" } },
        });
        await enqueueOutbox(tx, { requestCode: d.requestCode, from: d.status, to: "CANCELLED", note: notes,
          tripNo: d.events.filter((e) => e.statusAfter === "PENDING_INTEGRATION").length });
      }

      // Pulang otomatis membebaskan bed agar bisa dipakai pasien lain.
      // roomCode dipertahankan sebagai riwayat ruang perawatan terakhir.
      await tx.patient.update({
        where: { id: patientId },
        data: { dischargedAt: new Date(), dischargeNote: note?.trim() || null, bedId: null },
      });

      if (existing.bedId) {
        await releaseBedIfUnused(tx, existing.bedId, patientId);
      }

      await tx.auditLog.create({
        data: {
          entityType: "PATIENT",
          entityId: patientId,
          action: "DISCHARGE_PATIENT",
          actorId: actor.userId,
          details: { mrn: existing.mrn, roomCode: existing.roomCode },
        },
      });
    });
  } catch (e) {
    return { success: false, error: patientActionError(e, "Gagal menyelesaikan perawatan") };
  }

  revalidatePath(`/pasien/${patientId}`);
  revalidatePath("/pasien");
  revalidatePath("/bangsal");
  revalidatePath("/pengantaran");
  return { success: true };
}

export async function readmitPatientAction(
  patientId: string
): Promise<{ success: boolean; error?: string }> {
  let actor;
  try {
    actor = await requirePermission(PERMISSION_CODES.MASTER_MANAGE);
  } catch (e) {
    return { success: false, error: patientActionError(e, "Gagal merawat kembali") };
  }

  const existing = await prisma.patient.findUnique({ where: { id: patientId } });
  if (!existing) return { success: false, error: "Pasien tidak ditemukan" };
  if (!existing.dischargedAt) {
    return { success: false, error: "Pasien masih dalam perawatan" };
  }

  try {
    await prisma.$transaction(async (tx) => {
      await tx.patient.update({
        where: { id: patientId },
        data: { dischargedAt: null, dischargeNote: null },
      });

      await tx.auditLog.create({
        data: {
          entityType: "PATIENT",
          entityId: patientId,
          action: "READMIT_PATIENT",
          actorId: actor.userId,
          details: { mrn: existing.mrn },
        },
      });
    });
  } catch (e) {
    return { success: false, error: patientActionError(e, "Gagal merawat kembali") };
  }

  revalidatePath(`/pasien/${patientId}`);
  revalidatePath("/pasien");
  return { success: true };
}
