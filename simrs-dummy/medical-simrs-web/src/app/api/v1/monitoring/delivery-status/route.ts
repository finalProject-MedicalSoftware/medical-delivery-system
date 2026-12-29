import { NextRequest } from "next/server";
import { checkMonitoringToken, getMonitoringActorId } from "@/lib/monitoring";
import { revalidatePath } from "next/cache";
import { DeliveryStatus, Prisma } from "@prisma/client";
import { DELIVERY_STATUS_LABELS, DELIVERY_TRANSITIONS, isResend, lastVisitOutcome, requestStatusAfter, VISIT_OUTCOMES } from "@/lib/delivery-status";
import { enqueueOutbox } from "@/lib/outbox";

/**
 * Kontrak FINAL (fase mock) - Monitoring → SIMRS.
 * Monitoring melempar status pengantaran obat ke SIMRS.
 * Body: { requestCode, toStatus, note?, compartmentNo?, idempotencyKey? }
 * `compartmentNo` wajib ada saat lapor tiba: robot yang memetakan
 * requestCode -> kompartemen, SIMRS hanya menyimpannya di payload event.
 * `idempotencyKey` opsional (1-64 char A-Za-z0-9._:-): bila kombinasi
 * requestCode + toStatus sama dengan pertama kali, SIMRS membalas hasil
 * request pertama tanpa eksekusi ulang (aman untuk retry network).
 */

const KNOWN_STATUSES: DeliveryStatus[] = Object.keys(DELIVERY_STATUS_LABELS) as DeliveryStatus[];

const IDEMPOTENCY_KEY_PATTERN = /^[A-Za-z0-9._:-]{1,64}$/;
const IDEMPOTENCY_KEY_ERROR =
  "idempotencyKey harus string 1-64 karakter dari [A-Za-z0-9._:-]";

// Kontrak mesin NEVO mengecualikan HANDOVER_CONFIRMED sampai tersedia bukti
// HMI/robot yang sah. Route SIMRS /scan hanya halaman kompatibilitas read-only.
// NEVO (penugasan Farmasi) yang memulai DELIVERY_REQUESTED -> PENDING_INTEGRATION.
const MONITORING_TRANSITIONS: Partial<Record<DeliveryStatus, DeliveryStatus[]>> =
  Object.fromEntries(
    Object.entries(DELIVERY_TRANSITIONS).map(([from, tos]) => [
      from,
      (tos ?? []).filter((to) => to !== "HANDOVER_CONFIRMED"),
    ])
  ) as Partial<Record<DeliveryStatus, DeliveryStatus[]>>;

function duplicateResponse(
  requestCode: string,
  statusBefore: string | null,
  statusAfter: string
) {
  return Response.json({
    success: true,
    duplicate: true,
    requestCode,
    from: statusBefore,
    to: statusAfter,
  });
}

function equivalentReplay(existing: { statusAfter: string; notes: string | null; payload: Prisma.JsonValue },
                          toStatus: string, note: unknown, compartment: number | null): boolean {
  const stored = existing.payload && typeof existing.payload === "object" && !Array.isArray(existing.payload)
    ? existing.payload as Record<string, unknown> : {};
  const expectedNote = typeof note === "string" && note ? note : "Status dilempar dari monitoring";
  return existing.statusAfter === toStatus && existing.notes === expectedNote &&
    (toStatus !== "ARRIVED_AT_ROOM" || (stored.compartmentNo ?? null) === compartment);
}

export async function GET(req: NextRequest) {
  const gate = checkMonitoringToken(req);
  if (!gate.ok) return gate.response;

  const requestCode = req.nextUrl.searchParams.get("requestCode");
  if (!requestCode || requestCode.length > 128) {
    return Response.json({ error: "requestCode tidak valid" }, { status: 400 });
  }

  const { default: prisma } = await import("@/lib/prisma");
  const delivery = await prisma.deliveryRequest.findUnique({
    where: { requestCode },
    select: { id: true, status: true },
  });
  if (!delivery) return Response.json({ error: "Pengantaran tidak ditemukan" }, { status: 404 });

  const arrival = await prisma.deliveryEvent.findFirst({
    where: { deliveryRequestId: delivery.id, statusAfter: "ARRIVED_AT_ROOM" },
    orderBy: { createdAt: "desc" },
    select: { payload: true },
  });
  const payload = arrival?.payload;
  const compartmentNo = payload && typeof payload === "object" && !Array.isArray(payload)
    ? payload.compartmentNo ?? null : null;
  return Response.json({ requestCode, status: delivery.status, compartmentNo }, {
    headers: { "Cache-Control": "no-store" },
  });
}

export async function POST(req: NextRequest) {
  const gate = checkMonitoringToken(req);
  if (!gate.ok) return gate.response;

  let body: unknown;
  try {
    body = await req.json();
  } catch {
    return Response.json({ error: "Body harus JSON valid" }, { status: 400 });
  }

  const {
    requestCode,
    toStatus: toStatusRaw,
    note,
    compartmentNo,
    idempotencyKey: idempotencyKeyRaw,
  } = (body ?? {}) as {
    requestCode?: unknown;
    toStatus?: unknown;
    note?: unknown;
    compartmentNo?: unknown;
    idempotencyKey?: unknown;
  };

  // Terima nama lama (MOCK_*) selama masa transisi konsumen; yang dipakai dan dikirim balik nama baru.
  const toStatus = typeof toStatusRaw === "string" ? toStatusRaw.replace(/^MOCK_/, "") : toStatusRaw;

  if (typeof requestCode !== "string" || !requestCode) {
    return Response.json({ error: "requestCode wajib diisi" }, { status: 400 });
  }
  if (typeof toStatus !== "string" || !(KNOWN_STATUSES as readonly string[]).includes(toStatus)) {
    return Response.json(
      { error: `toStatus harus salah satu: ${KNOWN_STATUSES.join(", ")}` },
      { status: 400 }
    );
  }

  // idempotencyKey opsional: null/undefined berarti tidak memakai dedupe;
  // nilai lain divalidasi pola di atas sebelum dipakai.
  let idempotencyKey: string | null = null;
  if (idempotencyKeyRaw !== undefined && idempotencyKeyRaw !== null) {
    if (typeof idempotencyKeyRaw !== "string" || !IDEMPOTENCY_KEY_PATTERN.test(idempotencyKeyRaw)) {
      return Response.json({ error: IDEMPOTENCY_KEY_ERROR }, { status: 400 });
    }
    idempotencyKey = idempotencyKeyRaw;
  }

  // Pemetaan requestCode -> kompartemen milik robot. SIMRS hanya menyimpannya
  // di payload event supaya halaman scan bisa menampilkan kompartemen mana
  // yang harus dibuka saat serah-terima.
  let compartment: number | null = null;
  if (compartmentNo !== undefined && compartmentNo !== null) {
    if (typeof compartmentNo !== "number" || !Number.isInteger(compartmentNo) || compartmentNo < 0) {
      return Response.json(
        { error: "compartmentNo harus bilangan bulat >= 0" },
        { status: 400 }
      );
    }
    compartment = compartmentNo;
  }

  const { default: prisma } = await import("@/lib/prisma");
  const delivery = await prisma.deliveryRequest.findUnique({
    where: { requestCode },
    include: {
      prescription: { select: { patient: { select: { dischargedAt: true } } } },
      events: { where: { statusAfter: { in: ["PENDING_INTEGRATION", ...VISIT_OUTCOMES] } }, orderBy: { createdAt: "asc" }, select: { statusAfter: true } },
    },
  });
  if (!delivery) {
    return Response.json(
      { error: `Pengantaran '${requestCode}' tidak ditemukan` },
      { status: 404 }
    );
  }

  // Replay idempotent: bila key pernah dipakai untuk kombinasi
  // requestCode + toStatus YANG SAMA, balas hasil request pertama.
  // Kombinasi berbeda = salah kirim payload -> 409.
  if (idempotencyKey) {
    const existing = await prisma.deliveryEvent.findUnique({
      where: { idempotencyKey },
      include: { deliveryRequest: { select: { requestCode: true } } },
    });
    if (existing) {
      if (
        existing.deliveryRequest.requestCode !== requestCode ||
        !equivalentReplay(existing, toStatus, note, compartment)
      ) {
        return Response.json(
          {
            error:
              "idempotencyKey sudah dipakai untuk kombinasi requestCode + toStatus yang berbeda",
            idempotencyKeyUsedFor: {
              requestCode: existing.deliveryRequest.requestCode,
              toStatus: existing.statusAfter,
            },
          },
          { status: 409 }
        );
      }
      return duplicateResponse(requestCode, existing.statusBefore, existing.statusAfter);
    }
  }

  const allowed = MONITORING_TRANSITIONS[delivery.status] ?? [];
  const to = toStatus as DeliveryStatus;
  if (!allowed.includes(to)) {
    return Response.json(
      { error: `Transisi ${delivery.status} ke ${to} tidak diperbolehkan` },
      { status: 422 }
    );
  }

  if (isResend(delivery.status, to) && delivery.prescription.patient.dischargedAt) {
    return Response.json(
      { error: "Pasien sudah selesai rawat inap; obat tidak dapat dikirim ulang" },
      { status: 422 }
    );
  }
  if (delivery.status === "NOT_COLLECTED" && to === "PENDING_INTEGRATION" && !delivery.notCollectedAckAt) {
    return Response.json(
      { error: "Obat yang tidak diambil harus ditindaklanjuti perawat di SIMRS sebelum dikirim ulang" },
      { status: 422 }
    );
  }
  const nextStatus = requestStatusAfter(to, lastVisitOutcome(delivery.events));
  const tripNo = delivery.events.filter((e) => e.statusAfter === "PENDING_INTEGRATION").length +
    (to === "PENDING_INTEGRATION" ? 1 : 0);

  const actorId = await getMonitoringActorId();
  if (!actorId) {
    return Response.json(
      {
        error: "Akun layanan monitoring_service belum di-seed",
        hint: "Jalankan: npx prisma db seed",
      },
      { status: 503 }
    );
  }

  try {
    await prisma.$transaction(async (tx) => {
      const changed = await tx.deliveryRequest.updateMany({
        where: { id: delivery.id, status: delivery.status },
        // Kejadian tidak diambil yang baru perlu ditindaklanjuti lagi.
        data: { status: nextStatus, ...(to === "NOT_COLLECTED" ? { notCollectedAckAt: null, notCollectedAckBy: null } : {}) },
      });
      if (changed.count !== 1) throw new Error("DELIVERY_STATUS_CONFLICT");

      await tx.deliveryEvent.create({
        data: {
          deliveryRequestId: delivery.id,
          eventType: "STATUS_CHANGE",
          statusBefore: delivery.status,
          statusAfter: to,
          idempotencyKey,
          actorId: null,
          isSimulation: false,
          notes: typeof note === "string" && note ? note : "Status dilempar dari monitoring",
          payload: {
            source: "monitoring",
            // Hanya disimpan saat lapor tiba; halaman scan membacanya dari sini.
            ...(to === "ARRIVED_AT_ROOM" && compartment !== null
              ? { compartmentNo: compartment }
              : {}),
          },
        },
      });

      await tx.auditLog.create({
        data: {
          entityType: "DELIVERY_REQUEST",
          entityId: delivery.id,
          action: "MONITORING_STATUS_CHANGE",
          actorId,
          details: { from: delivery.status, to, requestCode, idempotencyKey },
        },
      });

      // Outbox F2: perubahan status ini diterbitkan ke Web Monitoring (§2.2).
      await enqueueOutbox(tx, {
        requestCode,
        from: delivery.status,
        to,
        note: typeof note === "string" && note ? note : null,
        compartmentNo: compartment,
        tripNo,
      });
    });
  } catch (err) {
    // Dua request duplikat yang mencapai server bersamaan bisa lolos cek
    // di atas secara bersamaan; constraint unique memenangkan yang pertama.
    // Yang kalah dibalas dengan hasil request pertama (200 duplicate: true).
    if (idempotencyKey && err instanceof Prisma.PrismaClientKnownRequestError && err.code === "P2002") {
      const existing = await prisma.deliveryEvent.findUnique({
        where: { idempotencyKey },
        include: { deliveryRequest: { select: { requestCode: true } } },
      });
      if (existing && existing.deliveryRequest.requestCode === requestCode &&
          equivalentReplay(existing, toStatus, note, compartment)) {
        return duplicateResponse(requestCode, existing.statusBefore, existing.statusAfter);
      }
    }
    if (err instanceof Error && err.message === "DELIVERY_STATUS_CONFLICT") {
      return Response.json({ error: "Status pengantaran berubah; baca ulang status sebelum retry" }, { status: 409 });
    }
    if (err instanceof Prisma.PrismaClientKnownRequestError && err.code === "P2034") {
      return Response.json({ error: "Transaksi status bersaing; baca ulang status sebelum retry" }, { status: 409 });
    }
    throw err;
  }

  revalidatePath(`/pengantaran/${delivery.id}`);
  revalidatePath("/pengantaran");
  revalidatePath("/dashboard");

  return Response.json({
    success: true,
    duplicate: false,
    requestCode,
    from: delivery.status,
    to,
    requestStatus: nextStatus, // beda dari `to` hanya bila perjalanan ulang dibatalkan
    ...(idempotencyKey ? { idempotencyKey } : {}),
  });
}
