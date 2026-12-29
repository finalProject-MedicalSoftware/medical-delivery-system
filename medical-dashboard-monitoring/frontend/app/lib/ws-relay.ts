/**
 * Satu koneksi WS per proses (protokol TIFA): BFF membuka upgade anonim lalu
 * mendaftar sebagai SI UI `{code:'SI', data:{type:'UI', ui_id, token}}`.
 * Setelah ACK_SOFT, semua frame TIFA uplink + envelope Kafka dari UI dit-forward
 * verbatim ke subscriber SSE per channel; READY/POSITION/BATTERY juga masuk
 * roster cache (burst awal SSE + GET /api/ws/command).
 * Dipakai oleh api/ws/stream & api/ws/command; `resetRelay()` dipanggil
 * setelah setConnection/setIdentity agar koneksi baru memakai konfigurasi itu.
 *
 * ponytail: subscriber & roster in-memory — 1 proses. Multi-node nanti pakai pub/sub.
 */
import { randomBytes } from 'crypto';
import WebSocket from 'ws';
import { wsBackendUrl, wsAuthToken } from './ws-config.server';
import { getSession } from './ws-session';
import { applyBootStatus, applyAlerts, batteryFrameVoltage, GATEWAY_FRAMES, type RobotAlerts, reportedRobotMode, rosterFreshness } from './robot-roster';

// ---- channel matching (mirror medical-ws/src/core/channels.js) ----
export type Channel = { kind: 'all' | 'ward' | 'delivery' | 'robot'; code?: string };

function matches(item: any, channels: Channel[]): boolean {
  const isEnvelope = typeof item?.type === 'string'; // envelope Kafka v1 (type) vs frame TIFA (code)
  return channels.some((c) => {
    if (c.kind === 'all') return true;
    if (isEnvelope) {
      return (c.kind === 'ward' && item.wardCode === c.code) ||
        (c.kind === 'delivery' && item.requestCode === c.code) ||
        (c.kind === 'robot' && c.code && ['ROBOT_COMMAND', 'ROBOT_COMMAND_RESULT'].includes(item.type) &&
          (item.data?.robotId === c.code || item.data?.robot_id === c.code));
    }
    return c.kind === 'robot' && item.data?.robot_id === c.code; // frame TIFA uplink
  });
}

// ---- roster cache (dari uplink robot: READY/POSITION/BATTERY/ERROR) ----
export interface RosterEntry extends RobotAlerts { robot_id: string; lastCode: string; lastSeen: number; status: string; online?: boolean; mode?: string; position: any; battery: number | null; batteryVoltage?: number | null; batteryAt?: string; diag?: 'INITIALIZING' | 'READY' | 'FAILED'; initMessage?: string; freshness?: 'FRESH' | 'STALE' | 'UNKNOWN'; sessionEpoch?: number; gatewayReceiveSequence?: number; sourceTimestamp?: string | null; gatewayReceivedAt?: string; }

const ROBOT_STATE_CODES = new Set(['ROBOT_PRESENCE', 'READY', 'MODE', 'MAPPING_STATUS', 'POSITION', 'BATTERY',
  'EMERGENCY_STOP', 'ESTOP_RESET', 'HMI_ATTENTION', 'ROBOT_STUCK', 'GOAL_COMPLETE', 'ACK']);

// ---- state relay di globalThis ----
// Next (dev & prod) mem-bundle tiap route terpisah → module instance ws-relay
// beda-beda. Tanpa globalThis, /ws/session & /ws/stream membuka 2 socket dengan
// ui_id sama → gateway menolak DUPLICATE_UI_ID dan relay masuk loop retry.
interface RelayState {
  ws: WebSocket | null;
  reconnectTimer: NodeJS.Timeout | null;
  registered: boolean;
  roster: Map<string, RosterEntry>;
  stops: Map<string, PendingStop>;
  subs: Map<string, { channels: Channel[]; send: (s: string) => void }>;
}
type StopOutcome = 'SENT_UNCONFIRMED' | 'QUEUED_UNCONFIRMED' | 'NOT_SENT' | 'UNKNOWN';
type PendingStop = { robotId: string; complete: (outcome: StopOutcome) => void };

const g = globalThis as unknown as { __nevoWsRelay?: RelayState };
const state: RelayState = g.__nevoWsRelay ??= { ws: null, reconnectTimer: null, registered: false, roster: new Map(), stops: new Map(), subs: new Map() };

function publishRelayState(connected: boolean): void {
  const message = JSON.stringify({ type: 'SSE_RELAY', connected, robots: connected ? rosterSnapshot() : [] });
  for (const sub of state.subs.values()) sub.send(message);
}

// Suffix unik per proses untuk ui_id default (`dashboard-*`): dua instans
// dashboard (dev :3000 & :3100, atau replica) yang login akun sama tidak lagi
// bertabrakan di gateway. Set-identity manual (bukan dashboard-*) tidak disentuh.
const PROCESS_SALT = randomBytes(3).toString('hex');

/** ui_id efektif untuk registrasi SI UI (base settings + suffix proses). */
export function relayUiId(): string | null {
  const base = getSession().identity?.uiId?.trim();
  if (!base) return null;
  return base.startsWith('dashboard-') ? `${base}-${PROCESS_SALT}` : base;
}

const TELEMETRY_TTL_MS = (() => {
  const value = Number(process.env.WS_TELEMETRY_TTL_MS ?? '45000');
  return Number.isSafeInteger(value) && value > 0 ? value : 45000;
})(); // Three gateway 15s heartbeat intervals; telemetry itself can be event-based.

function trackRoster(frame: any): boolean {
  const id = frame?.data?.robot_id;
  if (typeof id !== 'string' || !id) return false;
  const e: RosterEntry = state.roster.get(id) ?? { robot_id: id, lastCode: frame.code, lastSeen: 0, status: 'UNKNOWN', position: null, battery: null };
  const d = frame.data || {};
  if (GATEWAY_FRAMES.has(frame.code) || (d.source === 'GATEWAY' && ['EMERGENCY_STOP', 'ESTOP_RESET'].includes(frame.code))) {
    applyAlerts(e, frame.code, d, Date.now());
    state.roster.set(id, e); // lastSeen/status sengaja tidak diubah
    return true;
  }
  const epoch = d.sessionEpoch;
  const sequence = d.gatewayReceiveSequence;
  const validEpoch = Number.isSafeInteger(epoch) && epoch > 0;
  if (e.sessionEpoch !== undefined && (!validEpoch || epoch < e.sessionEpoch)) return false;
  if (frame.code !== 'ROBOT_PRESENCE') {
    if (validEpoch && (!Number.isSafeInteger(sequence) || sequence < 1)) return false;
    if (e.sessionEpoch === epoch && e.gatewayReceiveSequence !== undefined &&
        (!Number.isSafeInteger(sequence) || sequence <= e.gatewayReceiveSequence)) return false;
  }
  if (validEpoch && epoch !== e.sessionEpoch) {
    e.sessionEpoch = epoch;
    e.gatewayReceiveSequence = undefined;
    e.status = 'UNKNOWN';
    e.diag = undefined;
    e.initMessage = undefined;
    e.mode = undefined;
    e.batteryVoltage = null;
    e.battery = null;
    e.batteryAt = undefined;
    e.position = null;
    e.online = undefined;
  }
  if (frame.code === 'ROBOT_PRESENCE') {
    // Presence tidak ikut guard urutan telemetri (tidak membawa sequence); hanya mengatur status tersambung/putus.
    e.lastSeen = Date.now();
    applyAlerts(e, frame.code, d, e.lastSeen);
    if (typeof d.online === 'boolean') e.online = d.online;
    if (d.online === false) {
      e.status = 'OFFLINE';
      e.mode = undefined;
      e.batteryVoltage = null;
      e.battery = null;
      e.batteryAt = undefined;
      e.position = null;
    }
    else if (e.status === 'UNKNOWN' || e.status === 'OFFLINE') e.status = 'CONNECTED';
    state.roster.set(id, e);
    return true;
  }
  if (Number.isSafeInteger(sequence) && sequence > 0) e.gatewayReceiveSequence = sequence;
  e.lastCode = frame.code;
  e.lastSeen = Date.now();
  applyAlerts(e, frame.code, d, e.lastSeen);
  e.freshness = d.freshness === 'UNKNOWN' ? 'UNKNOWN' : 'FRESH';
  e.sourceTimestamp = typeof d.sourceTimestamp === 'string' ? d.sourceTimestamp : null;
  e.gatewayReceivedAt = typeof d.gatewayReceivedAt === 'string' ? d.gatewayReceivedAt : undefined;
  if (frame.code === 'POSITION') e.position = d;
  if (frame.code === 'BATTERY') {
    const percent = d.battery_percent ?? d.battery;
    e.battery = typeof percent === 'number' && Number.isFinite(percent) && percent >= 0 && percent <= 100 ? percent : null;
    e.batteryAt = e.gatewayReceivedAt;
    e.batteryVoltage = batteryFrameVoltage(d);
  }
  applyBootStatus(e, frame.code, d);
  // READY robot_api dikirim berkala sejak boot; selama diagnostic belum lolos, status persiapan diutamakan.
  if (frame.code === 'READY' && e.diag !== 'INITIALIZING' && e.diag !== 'FAILED') e.status = d.status === 'OFFLINE' ? 'OFFLINE' :
    d.device_authenticated === true ? (d.status || 'UNKNOWN') :
    // Robot melapor siap tetapi identitas perangkat belum terverifikasi: tampilkan apa adanya, bukan bukti aman gerak.
    d.ready === true ? 'READY_UNVERIFIED' : 'UNKNOWN';
  if (frame.code === 'ERROR' && e.diag !== 'FAILED') e.status = d.status === 'OFFLINE' ? 'OFFLINE' : 'ERROR';
  if (frame.code === 'READY' && d.status === 'OFFLINE') {
    e.online = false;
    e.mode = undefined;
    e.batteryVoltage = null;
    e.battery = null;
    e.batteryAt = undefined;
    e.position = null;
  } else if (['READY', 'MODE', 'POSITION', 'MAPPING_STATUS'].includes(frame.code)) {
    e.mode = reportedRobotMode(d.mode) ?? e.mode;
  }
  // READY hanya dikirim robot saat konek; bila terlewat (relay/dashboard restart), telemetri segar = terhubung.
  if (e.status === 'UNKNOWN' && frame.code !== 'READY' && frame.code !== 'ERROR') e.status = 'CONNECTED';
  state.roster.set(id, e);
  return true;
}

export function rosterSnapshot(): RosterEntry[] {
  const now = Date.now();
  return [...state.roster.values()].map((entry) => {
    const stale = now - entry.lastSeen >= TELEMETRY_TTL_MS;
    const fresh = rosterFreshness(entry, now, TELEMETRY_TTL_MS);
    return {
      ...entry,
      ...(stale ? { freshness: 'STALE' as const, status: 'UNKNOWN', online: undefined, mode: undefined } : {}),
      battery: fresh.battery ? entry.battery : null,
      batteryVoltage: fresh.battery ? entry.batteryVoltage : null,
      position: fresh.position ? entry.position : null,
    };
  }).sort((a, b) => a.robot_id.localeCompare(b.robot_id));
}

export function requestEmergencyStop(robotId: string, reason: string, commandId: string): Promise<StopOutcome> {
  return new Promise((resolve) => {
    const complete = (outcome: StopOutcome) => {
      clearTimeout(timer);
      state.stops.delete(commandId);
      resolve(outcome);
    };
    const timer = setTimeout(() => complete('QUEUED_UNCONFIRMED'), 1200);
    state.stops.set(commandId, { robotId, complete });
    try {
      if (!sendDownlink({ code: 'EMERGENCY_STOP', data: { robot_id: robotId, reason, command_id: commandId } }))
        complete('NOT_SENT');
    } catch {
      complete('UNKNOWN');
    }
  });
}

function connect(): void {
  const url = wsBackendUrl();
  const token = wsAuthToken();
  const uiId = relayUiId();
  if (state.ws || state.reconnectTimer || !token || !uiId) return;
  const socket = new WebSocket(url);
  state.ws = socket;
  state.registered = false;

  socket.on('open', () => {
    if (state.ws !== socket) return; // koneksi basi — sudah di-disconnect saat setengah jalan.
    console.log('[BFF/relay] connected:', url, 'ui_id:', uiId);
    socket.send(JSON.stringify({ code: 'SI', data: { type: 'UI', ui_id: uiId, token } }));
    state.roster.clear(); // burst baru setelah connect (posisi lama pasti stale)
  });

  socket.on('message', (raw: Buffer) => {
    let item: any;
    try { item = JSON.parse(raw.toString()); } catch { return; }
    if (item?.code === 'SNAPSHOT_REQUIRED') return; // harmless broadcast saat connect
    if (state.ws !== socket) return;
    if (item?.code === 'ACK_SOFT' && item.data?.ui_id === uiId) {
      state.registered = true;
      publishRelayState(true);
      console.log('[BFF/relay] SI UI terdaftar:', uiId);
      return;
    }
    if (item?.code === 'ERROR' && item.data?.error === 'DUPLICATE_UI_ID') {
      console.warn('[BFF/relay] SI ditolak (DUPLICATE_UI_ID) — retry 3s');
      state.registered = false;
      publishRelayState(false);
      socket.close(); // gateway tidak close; close handler yang memicu reconnect 3s
      return;
    }
    if (!state.registered) return; // Ignore uplink until this socket has a valid SI UI ACK.
    if (getSession().conn.on !== true) return; // relay OFF -> diamkan subscriber.
    if (item?.code === 'STOP_DELIVERY') {
      const detail = item.data;
      const pending = state.stops.get(detail?.command_id);
      if (pending && pending.robotId === detail.robot_id && detail.source === 'GATEWAY'
          && detail.gatewayReceivedAt === undefined
          && ['SENT_UNCONFIRMED', 'NOT_SENT', 'UNKNOWN'].includes(detail.outcome))
        pending.complete(detail.outcome);
      return;
    }
    if (item?.code && item.data?.robot_id && (item.data.sessionEpoch != null || ROBOT_STATE_CODES.has(item.code)) && !trackRoster(item)) return;
    const text = JSON.stringify(item);
    const entry = ROBOT_STATE_CODES.has(item?.code) ? rosterSnapshot().find(robot => robot.robot_id === item?.data?.robot_id) : undefined;
    const summary = entry ? JSON.stringify({ type: 'SSE_ROBOT_STATE', robot: entry }) : null;
    for (const sub of state.subs.values()) {
      if (matches(item, sub.channels)) {
        sub.send(text);
        if (summary) sub.send(summary);
      }
    }
  });

  socket.on('close', (code) => {
    if (state.ws !== socket) return; // close dari koneksi lama — abaikan.
    console.warn(`[BFF/relay] closed (${code}), reconnect 3s`);
    state.registered = false;
    state.roster.clear();
    publishRelayState(false);
    for (const stop of state.stops.values()) stop.complete('UNKNOWN');
    state.ws = null;
    state.reconnectTimer = setTimeout(() => { state.reconnectTimer = null; connect(); }, 3000);
  });

  socket.on('error', (err) => {
    if (state.ws !== socket) return;
    console.error('[BFF/relay] error:', err.message);
    state.registered = false;
    state.roster.clear();
    publishRelayState(false);
    socket.close();
  });
}

/** Pastikan koneksi relay hidup (idempoten). */
export function ensureRelay(): void { connect(); }

/** Putus paksa (dipakai setelah setConnection/setIdentity agar konfigurasi baru gregak). */
export function resetRelay(): void {
  if (state.reconnectTimer) { clearTimeout(state.reconnectTimer); state.reconnectTimer = null; }
  if (state.ws) { state.ws.close(); state.ws = null; }
  state.registered = false;
  state.roster.clear();
  for (const stop of state.stops.values()) stop.complete('UNKNOWN');
  publishRelayState(false);
}

/** Daftarkan subscriber SSE; hapus otomatis melepas WS saat kosong. */
export function addSubscriber(id: string, channels: Channel[], send: (s: string) => void): void {
  state.subs.set(id, { channels, send });
  connect();
}

export function removeSubscriber(id: string): void {
  state.subs.delete(id);
  if (state.subs.size === 0) resetRelay(); // tidak ada subscriber -> lepas WS.
}

/** Kirim frame downlink TIFA `{code,data}` verbatim; false bila belum SI. */
export function sendDownlink(frame: { code: string; data: Record<string, unknown> }): boolean {
  if (!state.ws || !state.registered || state.ws.readyState !== WebSocket.OPEN) return false;
  state.ws.send(JSON.stringify(frame));
  return true;
}

export function relayRegistered(): boolean { return state.registered; }
