import { NextRequest } from "next/server";
import { checkMonitoringToken } from "@/lib/monitoring";
import { verifyScanToken } from "@/lib/qr-token";

/** Integrity/placement check only. Never authorizes HMI tray access or delivery success. */
export async function POST(req: NextRequest) {
  const gate = checkMonitoringToken(req);
  if (!gate.ok) return gate.response;
  let body: { mrn?: unknown; scanUrl?: unknown } | null;
  try { body = await req.json(); }
  catch { return Response.json({ valid: false, error: "INVALID_BODY" }, { status: 400 }); }
  if (!body || typeof body.mrn !== "string" || !/^[A-Za-z0-9._:-]{1,100}$/.test(body.mrn) ||
      typeof body.scanUrl !== "string" || body.scanUrl.length > 512) {
    return Response.json({ valid: false, error: "INVALID_SCAN" }, { status: 400 });
  }
  let token: string;
  try {
    const scan = new URL(body.scanUrl);
    const qrBaseUrl = process.env.QR_BASE_URL;
    if (!qrBaseUrl) throw new Error('QR issuer unavailable');
    const issuer = new URL(qrBaseUrl);
    if (issuer.pathname !== '/' || issuer.search || issuer.hash || issuer.username || issuer.password ||
        scan.origin !== issuer.origin ||
        (process.env.NODE_ENV === 'production' && scan.protocol !== 'https:')) throw new Error('unexpected QR issuer');
    if (!['https:', 'http:'].includes(scan.protocol) || scan.username || scan.password || scan.hash ||
        scan.pathname !== `/scan/${encodeURIComponent(body.mrn)}` ||
        [...scan.searchParams.keys()].join() !== 't') throw new Error('bad scan URL');
    token = scan.searchParams.get('t') ?? '';
  } catch {
    return Response.json({ valid: false, error: "INVALID_SCAN" }, { status: 400 });
  }
  try {
    if (!verifyScanToken(body.mrn, token)) {
      return Response.json({ valid: false, error: "INVALID_SCAN" }, { status: 403 });
    }
  } catch {
    return Response.json({ valid: false, error: "SIGNING_UNAVAILABLE" }, { status: 503 });
  }
  const { default: prisma } = await import("@/lib/prisma");
  const patient = await prisma.patient.findUnique({
    where: { mrn: body.mrn },
    select: { dischargedAt: true, roomCode: true, bedId: true, updatedAt: true },
  });
  if (!patient || patient.dischargedAt || !patient.roomCode || !patient.bedId) {
    return Response.json({ valid: false, error: "PATIENT_NOT_ACTIVE" }, { status: 409 });
  }
  return Response.json({ valid: true, roomCode: patient.roomCode, bedId: patient.bedId,
    placementUpdatedAt: patient.updatedAt.toISOString(), physicalDeliveryConfirmed: false });
}
