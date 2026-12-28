"use server";

import prisma from "@/lib/prisma";
import { requirePermission } from "@/lib/auth";
import { PERMISSION_CODES } from "@/lib/rbac";
import { createPrescriptionSchema } from "@/lib/validations";
import { findAllergyConflicts } from "@/lib/clinical";
import { buildInstructions } from "@/lib/dosage";
import { revalidatePath } from "next/cache";
import { PrescriptionStatus, Prisma } from "@prisma/client";
import { enqueueOutbox } from "@/lib/outbox";
import { localDay } from "@/lib/report";

// Generate sequential prescription code
async function generatePrescriptionCode(): Promise<string> {
  const today = localDay(new Date()).replace(/-/g, "");
  const count = await prisma.prescription.count({
    where: { code: { startsWith: `RX-${today}` } },
  });
  return `RX-${today}-${String(count + 1).padStart(4, "0")}`;
}

export async function createPrescriptionAction(
  formData: FormData
): Promise<{ ok: boolean; to?: string; error?: string }> {
  const actor = await requirePermission(PERMISSION_CODES.PRESCRIPTION_CREATE);

  let doseTimesRaw: string[] = [];
  try {
    doseTimesRaw = JSON.parse((formData.get("doseTimes-json") as string) || "[]");
  } catch {
    // dikosongkan; zod tetap memvalidasi
  }
  const intervalDaysRaw = formData.get("intervalDays");

  const raw = {
    patientId: formData.get("patientId") as string,
    notes: (formData.get("notes") as string) || null,
    items: JSON.parse((formData.get("items") as string) || "[]"),
    doseTimes: doseTimesRaw,
    priority: formData.get("priority") || undefined,
    repeatMode: formData.get("repeatMode") || undefined,
    intervalDays: intervalDaysRaw != null && intervalDaysRaw !== "" ? Number(intervalDaysRaw) : undefined,
  };

  const parsed = createPrescriptionSchema.safeParse(raw);
  if (!parsed.success) {
    return { ok: false, error: parsed.error.issues[0].message };
  }

  // Cek alergi di server: dokter harus mengakui risiko bila ada kecocokan.
  const [patient, meds] = await Promise.all([
    prisma.patient.findUnique({ where: { id: parsed.data.patientId }, select: { allergies: true } }),
    prisma.medicine.findMany({ where: { id: { in: parsed.data.items.map((i) => i.medicineId) } }, select: { name: true } }),
  ]);
  const conflicts = findAllergyConflicts(patient?.allergies ?? [], meds);
  if (conflicts.length > 0 && formData.get("allergyAck") !== "1") {
    return {
      ok: false,
      error: `Peringatan alergi: ${conflicts.map((c) => `${c.medicine} (alergi ${c.allergy})`).join(", ")}. Centang pernyataan risiko untuk melanjutkan.`,
    };
  }

  const code = await generatePrescriptionCode();

  await prisma.$transaction(async (tx) => {
    const rx = await tx.prescription.create({
      data: {
        code,
        patientId: parsed.data.patientId,
        doctorId: actor.userId,
        notes: parsed.data.notes,
        status: "SUBMITTED",
        priority: parsed.data.priority,
        doseTimes: parsed.data.doseTimes,
        repeatMode: parsed.data.repeatMode,
        intervalDays:
          parsed.data.repeatMode === "INTERVAL" ? parsed.data.intervalDays ?? null : null,
        items: {
          create: parsed.data.items.map((item) => ({
            medicineId: item.medicineId,
            quantity: item.quantity,
            doseAmount: item.doseAmount,
            doseUnit: item.doseUnit.trim(),
            timesPerDay: item.timesPerDay,
            mealTiming: item.mealTiming,
            durationDays: item.durationDays ?? null,
            adminRoute: item.adminRoute,
            doseNote: item.doseNote?.trim() || null,
            instructions: buildInstructions({
              amount: item.doseAmount, unit: item.doseUnit.trim(), timesPerDay: item.timesPerDay, mealTiming: item.mealTiming,
              durationDays: item.durationDays ?? null, route: item.adminRoute, note: item.doseNote ?? null,
            }),
          })),
        },
      },
    });

    await tx.auditLog.create({
      data: {
        entityType: "PRESCRIPTION",
        entityId: rx.id,
        action: "CREATE_PRESCRIPTION",
        actorId: actor.userId,
        details: { code: rx.code, patientId: rx.patientId, itemCount: parsed.data.items.length, priority: parsed.data.priority, allergyOverride: conflicts.length > 0 },
      },
    });
  });

  revalidatePath("/resep");
  return { ok: true, to: "/resep" };
}

// Valid transitions enforced server-side
const ALLOWED_TRANSITIONS: Partial<Record<PrescriptionStatus, PrescriptionStatus[]>> = {
  DRAFT: ["SUBMITTED", "CANCELLED"],
  SUBMITTED: ["CANCELLED"],
};

export async function updatePrescriptionStatusAction(
  prescriptionId: string,
  newStatus: PrescriptionStatus,
): Promise<{ success: boolean; error?: string }> {
  if (newStatus !== "CANCELLED" && newStatus !== "SUBMITTED") {
    return { success: false, error: "Keputusan obat wajib dilakukan per item oleh apoteker" };
  }
  const actor = await requirePermission(PERMISSION_CODES.PRESCRIPTION_CREATE);

  const rx = await prisma.prescription.findUnique({ where: { id: prescriptionId } });
  if (!rx) return { success: false, error: "Resep tidak ditemukan" };

  const allowed = ALLOWED_TRANSITIONS[rx.status] ?? [];
  if (!allowed.includes(newStatus)) {
    return {
      success: false,
      error: `Transisi ${rx.status} → ${newStatus} tidak diperbolehkan`,
    };
  }
  if (newStatus === "CANCELLED" && await prisma.prescriptionItem.count({
    where: { prescriptionId, verificationStatus: "APPROVED" },
  })) return { success: false, error: "Resep memiliki obat disetujui; tinjau penugasan NEVO sebelum membatalkan" };

  await prisma.$transaction(async (tx) => {
    await tx.prescription.update({ where: { id: prescriptionId }, data: { status: newStatus } });
    await tx.auditLog.create({ data: { entityType: "PRESCRIPTION", entityId: prescriptionId,
      action: "STATUS_CHANGE", actorId: actor.userId,
      details: { from: rx.status, to: newStatus } } });
  });

  revalidatePath(`/resep/${prescriptionId}`);
  revalidatePath("/resep");
  revalidatePath("/dashboard");
  return { success: true };
}

type ItemDecision = { itemId: string; decision: "APPROVED" | "REJECTED"; reason?: string };

export async function verifyPrescriptionItemsAction(
  prescriptionId: string, decisions: ItemDecision[]
): Promise<{ ok: boolean; error?: string }> {
  const actor = await requirePermission(PERMISSION_CODES.PRESCRIPTION_VERIFY);
  if (typeof prescriptionId !== "string" || !prescriptionId ||
      !Array.isArray(decisions) || decisions.length === 0 || decisions.length > 100 ||
      decisions.some((d) => !d || typeof d.itemId !== "string" ||
        !["APPROVED", "REJECTED"].includes(d.decision) ||
        (d.decision === "REJECTED" && (typeof d.reason !== "string" || !d.reason.trim()))) ||
      new Set(decisions.map((d) => d.itemId)).size !== decisions.length) {
    return { ok: false, error: "Keputusan obat tidak valid; alasan penolakan wajib diisi" };
  }
  try {
    await prisma.$transaction(async (tx) => {
      const rx = await tx.prescription.findUnique({
        where: { id: prescriptionId },
        include: { patient: true, items: true },
      });
      if (!rx || !["SUBMITTED", "VERIFIED", "REJECTED"].includes(rx.status))
        throw new Error("Resep tidak tersedia untuk verifikasi per obat");
      const byId = new Map(rx.items.map((item) => [item.id, item]));
      for (const decision of decisions) {
        const item = byId.get(decision.itemId);
        if (!item) throw new Error("Item obat bukan bagian dari resep ini");
        if (item.verificationStatus === decision.decision) continue;
        const revoking = item.verificationStatus === "APPROVED" && decision.decision === "REJECTED";
        if (item.verificationStatus !== "PENDING" && !revoking)
          throw new Error("Perubahan keputusan obat ini memerlukan review klinis terpisah");
        await tx.prescriptionItem.update({
          where: { id: item.id },
          data: { verificationStatus: decision.decision, decidedById: actor.userId,
            decidedAt: new Date(), rejectionReason: decision.decision === "REJECTED" ? decision.reason!.trim() : null },
        });
        if (decision.decision === "APPROVED" && rx.patient.isInfectious &&
            !rx.patient.dischargedAt && rx.patient.roomCode && rx.patient.bedId) {
          const requestCode = `DELIV-ITEM-${item.id}`;
          const delivery = await tx.deliveryRequest.create({
            data: { requestCode, prescriptionId: rx.id, prescriptionItemId: item.id,
              roomCode: rx.patient.roomCode, requestedById: actor.userId,
              status: "DELIVERY_REQUESTED", notes: "Otomatis setelah persetujuan item obat" },
          });
          await tx.deliveryEvent.create({ data: { deliveryRequestId: delivery.id,
            eventType: "STATUS_CHANGE", statusAfter: "DELIVERY_REQUESTED",
            actorId: actor.userId, isSimulation: false, notes: "Item obat disetujui apoteker" } });
          await enqueueOutbox(tx, { requestCode, from: null, to: "DELIVERY_REQUESTED" });
        }
        await tx.auditLog.create({ data: { entityType: "PRESCRIPTION_ITEM", entityId: item.id,
          action: revoking ? "REVOKE_MEDICATION_APPROVAL" : "VERIFY_MEDICATION_ITEM", actorId: actor.userId,
          details: { prescriptionId, decision: decision.decision,
            previousDecision: item.verificationStatus,
            reason: decision.decision === "REJECTED" ? decision.reason!.trim() : null } } });
      }
      const latest = await tx.prescriptionItem.findMany({ where: { prescriptionId }, select: { verificationStatus: true } });
      const approved = latest.some((item) => item.verificationStatus === "APPROVED");
      const pending = latest.some((item) => item.verificationStatus === "PENDING");
      await tx.prescription.update({ where: { id: prescriptionId }, data: {
        status: pending ? "SUBMITTED" : approved ? "VERIFIED" : "REJECTED",
        verifiedById: actor.userId, verifiedAt: new Date(),
      } });
    }, { isolationLevel: Prisma.TransactionIsolationLevel.Serializable });
  } catch (problem) {
    return { ok: false, error: problem instanceof Error ? problem.message : "Keputusan obat tidak tersimpan" };
  }
  revalidatePath(`/resep/${prescriptionId}`);
  revalidatePath("/resep");
  revalidatePath("/pengantaran");
  revalidatePath("/dashboard");
  return { ok: true };
}
