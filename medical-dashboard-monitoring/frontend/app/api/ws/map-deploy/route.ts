/**
 * POST /api/ws/map-deploy {mapId, robotId} — kirim file peta ke robot (frame MAP_DATA, pola TIFA mapActivation).
 * Paket (zip base64 + robotMapId integer) diambil dari backend dengan sesi pengguna, jadi payload besar
 * tidak lewat browser. Langkah berikutnya (MAP_SELECTED setelah ACK MAP_DATA RECEIVED) dikirim halaman Peta.
 * Hanya OPERATOR; ikut gate ALLOW_ROBOT_MOTION karena MAP_SELECTED me-restart navigasi robot.
 */
import { NextRequest, NextResponse } from 'next/server';
import { simrsUrl } from '../../../lib/ws-config.server';
import { rosterSnapshot, sendDownlink } from '../../../lib/ws-relay';
import { validBffMutation } from '../../../lib/bff-csrf';

type Profile = { username: string; role: string };
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

async function currentUser(cookie: string): Promise<Profile | null> {
  try {
    const res = await fetch(`${simrsUrl()}/api/v1/auth/me`, { headers: { cookie }, cache: 'no-store' });
    return res.ok ? await res.json() as Profile : null;
  } catch {
    return null;
  }
}

export async function POST(req: NextRequest) {
  const cookie = req.headers.get('cookie') || '';
  const profile = cookie ? await currentUser(cookie) : null;
  if (!profile) return NextResponse.json({ error: 'UNAUTHENTICATED' }, { status: 401 });
  if (!validBffMutation(req)) return NextResponse.json({ error: 'CSRF_ORIGIN_INVALID' }, { status: 403 });
  if (profile.role.toUpperCase() !== 'OPERATOR') return NextResponse.json({ error: 'FORBIDDEN' }, { status: 403 });
  if (process.env.ALLOW_ROBOT_MOTION !== 'true') return NextResponse.json({ error: 'DEVICE_AUTH_UNAVAILABLE' }, { status: 409 });

  const body = await req.json().catch(() => ({}));
  const mapId = typeof body?.mapId === 'string' ? body.mapId : '';
  const robotId = typeof body?.robotId === 'string' ? body.robotId.trim() : '';
  if (!UUID_RE.test(mapId) || !robotId) return NextResponse.json({ error: 'INVALID_PARAMS' }, { status: 400 });
  if (!rosterSnapshot().some((r) => r.robot_id === robotId)) {
    return NextResponse.json({ error: 'ROBOT_OFFLINE' }, { status: 409 });
  }

  let pkg: { robotMapId?: unknown; format?: unknown; encoding?: unknown; payload?: unknown };
  try {
    const res = await fetch(`${simrsUrl()}/api/v1/maps/${mapId}/robot-package`, { headers: { cookie }, cache: 'no-store' });
    if (!res.ok) {
      const err = await res.json().catch(() => ({}));
      return NextResponse.json({ error: 'PACKAGE_UNAVAILABLE', message: err?.message || err?.detail || res.status }, { status: 409 });
    }
    pkg = await res.json();
  } catch {
    return NextResponse.json({ error: 'BACKEND_UNAVAILABLE' }, { status: 502 });
  }
  if (!Number.isInteger(pkg.robotMapId) || typeof pkg.payload !== 'string' || !pkg.payload) {
    return NextResponse.json({ error: 'PACKAGE_INVALID' }, { status: 502 });
  }

  const sent = sendDownlink({
    code: 'MAP_DATA',
    data: { robot_id: robotId, map_id: pkg.robotMapId, format: 'zip', encoding: 'base64', payload: pkg.payload },
  });
  console.info(`[ws/map-deploy] MAP_DATA peta ${mapId} (robot map_id ${pkg.robotMapId}) -> ${robotId} oleh ${profile.username}: ${sent ? 'terkirim' : 'relay putus'}`);
  if (!sent) return NextResponse.json({ error: 'RELAY_NOT_CONNECTED' }, { status: 503 });
  return NextResponse.json({ accepted: true, outcome: 'QUEUED_UNCONFIRMED', robotId, robotMapId: pkg.robotMapId });
}
