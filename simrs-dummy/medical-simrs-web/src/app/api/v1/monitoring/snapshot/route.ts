import { NextRequest } from "next/server";
import { checkMonitoringToken } from "@/lib/monitoring";
import { ITEMS_SELECT, ITEM_ROW_SELECT, deliveryItems } from "@/lib/delivery-items";

/**
 * DRAF mock - SIMRS → Monitoring.
 * Snapshot pengantaran + HANYA pasien rawat inap (dischargedAt null dan
 * punya roomCode) yang berubah sejak `since`, plus seluruh ruang/bed.
 * Monitoring melakukan polling endpoint ini sampai kontrak realtime final.
 */
export async function GET(req: NextRequest) {
  const gate = checkMonitoringToken(req);
  if (!gate.ok) return gate.response;

  const { searchParams } = new URL(req.url);
  const { default: prisma } = await import("@/lib/prisma");
  const limit = Number(searchParams.get("limit") ?? 200);
  if (!Number.isInteger(limit) || limit < 1 || limit > 200) {
    return Response.json({ error: "limit harus 1..200" }, { status: 400 });
  }
  type Position = { updatedAt: string; id: string };
  type Cursor = { since: string; watermark: string; patientAfter?: Position;
    deliveryAfter?: Position; patientDone?: boolean; deliveryDone?: boolean };
  let state: Cursor;
  const rawCursor = searchParams.get("cursor");
  try {
    if (rawCursor) {
      state = JSON.parse(Buffer.from(rawCursor, "base64url").toString("utf8")) as Cursor;
      for (const value of [state.since, state.watermark,
        state.patientAfter?.updatedAt, state.deliveryAfter?.updatedAt]) {
        if (value !== undefined && (typeof value !== "string" || Number.isNaN(Date.parse(value)))) throw new Error("cursor");
      }
      if ((state.patientAfter && typeof state.patientAfter.id !== "string") ||
          (state.deliveryAfter && typeof state.deliveryAfter.id !== "string") ||
          new Date(state.since) > new Date(state.watermark)) throw new Error("cursor");
    } else {
      const since = searchParams.get("since") ?? new Date(0).toISOString();
      const [{ watermark }] = await prisma.$queryRaw<{ watermark: Date }[]>`SELECT now() AS watermark`;
      state = { since, watermark: watermark.toISOString() };
    }
  } catch {
    return Response.json({ error: "cursor tidak valid" }, { status: 400 });
  }
  const since = new Date(state.since);
  const watermark = new Date(state.watermark);
  if (isNaN(since.getTime()) || isNaN(watermark.getTime())) {
    return Response.json(
      { error: "Param since tidak valid (pakai ISO-8601)" },
      { status: 400 }
    );
  }

  const updatedFilter = (after?: Position) => ({
    AND: [
      { updatedAt: { gt: since, lte: watermark } },
      ...(after ? [{ OR: [
        { updatedAt: { gt: new Date(after.updatedAt) } },
        { updatedAt: new Date(after.updatedAt), id: { gt: after.id } },
      ] }] : []),
    ],
  });

  const [patients, deliveries, rooms] = await Promise.all([
    state.patientDone ? Promise.resolve([]) : prisma.patient.findMany({
      where: {
        ...updatedFilter(state.patientAfter),
        dischargedAt: null,
        roomCode: { not: null },
      },
      orderBy: [{ updatedAt: "asc" }, { id: "asc" }],
      take: limit + 1,
      select: {
        id: true,
        mrn: true,
        fullName: true,
        gender: true,
        roomCode: true,
        bedId: true,
        diagnosis: true,
        isInfectious: true,
        allergies: true,
        updatedAt: true,
      },
    }),
    state.deliveryDone ? Promise.resolve([]) : prisma.deliveryRequest.findMany({
      where: updatedFilter(state.deliveryAfter),
      orderBy: [{ updatedAt: "asc" }, { id: "asc" }],
      take: limit + 1,
      select: {
        id: true,
        requestCode: true,
        status: true,
        roomCode: true,
        notes: true,
        requestedAt: true,
        updatedAt: true,
        prescriptionItem: { select: { id: true, verificationStatus: true, ...ITEM_ROW_SELECT } },
        prescription: {
          select: {
            code: true,
            priority: true,
            ...ITEMS_SELECT,
            patient: { select: { mrn: true, fullName: true } },
          },
        },
      },
    }),
    prisma.room.findMany({
      orderBy: { roomCode: "asc" },
      select: {
        roomCode: true,
        name: true,
        ward: { select: { code: true, name: true } },
        beds: {
          orderBy: { bedNumber: "asc" },
          select: { id: true, bedNumber: true, isOccupied: true },
        },
      },
    }),
  ]);

  const patientPage = patients.slice(0, limit);
  const deliveryPage = deliveries.slice(0, limit);
  const patientDone = state.patientDone || patients.length <= limit;
  const deliveryDone = state.deliveryDone || deliveries.length <= limit;
  const lastPatient = patientPage.at(-1);
  const lastDelivery = deliveryPage.at(-1);
  const nextCursor = patientDone && deliveryDone ? null : Buffer.from(JSON.stringify({
    since: state.since, watermark: state.watermark,
    patientAfter: lastPatient ? { updatedAt: lastPatient.updatedAt.toISOString(), id: lastPatient.id } : state.patientAfter,
    deliveryAfter: lastDelivery ? { updatedAt: lastDelivery.updatedAt.toISOString(), id: lastDelivery.id } : state.deliveryAfter,
    patientDone, deliveryDone,
  })).toString("base64url");

  return Response.json({
    generatedAt: state.watermark,
    since: since.toISOString(),
    complete: nextCursor === null,
    nextCursor,
    counts: {
      patients: patientPage.length,
      deliveries: deliveryPage.length,
      rooms: rooms.length,
    },
    patients: patientPage,
    rooms,
    deliveries: deliveryPage.map(({ prescription, ...d }) => ({
      ...d,
      prescription: {
        code: prescription.code,
        priority: prescription.priority,
        patient: prescription.patient,
        items: deliveryItems({ prescriptionItem: d.prescriptionItem, prescription }),
      },
    })),
  });
}
