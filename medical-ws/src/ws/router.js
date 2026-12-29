const logger = require('../utils/logger');
const config = require('../config/env');
const { parseChannels } = require('../core/channels');
const sessionManager = require('./session-manager');
const kafkaProducer = require('../kafka/producer');
const { TOPICS } = require('../kafka/config');
const { generateMessageId } = require('../utils/uuid');
const registry = require('./registry-client');
const backendEvents = require('./backend-events');
const { uiFrame, commandFrames } = require('../core/robot-frames');
const { normalizeHmiReport } = require('../core/hmi-report');
const path = require('path');
const { DeviceRegistry, safeEqual } = require('../core/devices');
const { EstopLatch } = require('../core/estop-latch');
const { BedsideTracker } = require('../core/bedside');

// Registry pairing tablet (kontrak robot-ws-tifa.md §3a). Dibuat saat pertama dipakai agar
// impor modul (self-check) tidak menyentuh berkas.
let deviceRegistry = null;
function devices() {
  if (!deviceRegistry) {
    deviceRegistry = new DeviceRegistry({ file: path.resolve(config.DEVICES_FILE), ttlMs: config.PAIRING_TTL_SEC * 1000 });
  }
  return deviceRegistry;
}

// Kunci henti darurat (§5c), satu direktori dengan DEVICES_FILE agar ikut volume yang sama.
let estopLatch = null;
function latch() {
  if (!estopLatch) estopLatch = new EstopLatch(path.join(path.dirname(path.resolve(config.DEVICES_FILE)), 'estop.json'));
  return estopLatch;
}
// Permintaan bantuan tablet yang masih terbuka (HMI_ATTENTION): dikirim ulang ke UI yang baru tersambung.
const openAttention = new Map(); // robotId -> frame
// Pelayanan di samping pasien yang sedang berjalan: dikirim ulang hanya ke tablet terpasang yang baru tersambung.
const bedside = new BedsideTracker();
const tokenPrefix = (t) => `${String(t).slice(0, 4)}…`; // aturan 7: token di log hanya prefix 4 karakter

const teleopCfg = () => ({ maxLinear: config.TELEOP_MAX_LINEAR, maxAngular: config.TELEOP_MAX_ANGULAR });
const { allowFrame, sendBounded } = require('./traffic-control');

function send(socket, payload) {
  return sendBounded(socket, payload);
}

function sendError(socket, code, detail) {
  send(socket, { type: 'ERROR', code, detail });
}

// ---------------------------------------------------------------------------
// Protokol robot TIFA (kontrak docs/api-contracts/robot-ws-tifa.md):
// - SI di dalam sesi (bukan di upgrade): ROBOT tanpa token, UI wajib token
//   (WS_AUTH_TOKEN kosong -> semua SI UI ditolak). Upgrade anonim.
// - Duplicate -> ERROR berisi DUPLICATE_ROBOT_ID / DUPLICATE_UI_ID (string
//   persis, klien deteksi via substring), socket TIDAK ditutup paksa —
//   klien retry sendiri.
// - Uplink robot direlay verbatim (enrichment robot_id/timestamp/message_id)
//   ke Kafka + semua sesi UI; downlink UI->robot direlay verbatim dua arah.
// ---------------------------------------------------------------------------

async function handleSI(socket, data) {
  if (!data || typeof data !== 'object') {
    send(socket, { code: 'ERROR', data: { error: 'INVALID_SI', message: 'SI wajib {type:"ROBOT"|"UI", ...}' } });
    return;
  }
  if (data.type === 'ROBOT') {
    if (typeof data.robot_id !== 'string' || !data.robot_id) {
      send(socket, { code: 'ERROR', data: { error: 'INVALID_SI', message: 'SI ROBOT wajib robot_id:string' } });
      return;
    }
    // Robot asli tidak punya identitas perangkat. Lewat proxy publik, siapa pun bisa menyamar jadi robot,
    // jadi SI ROBOT dari jalur itu wajib membawa ROBOT_SI_TOKEN (isi file ~/nevo_ws_token di robot).
    if (sessionManager.get(socket)?.proxied &&
        (!config.ROBOT_SI_TOKEN || typeof data.token !== 'string' || !safeEqual(data.token, config.ROBOT_SI_TOKEN))) {
      logger.warn(`[Router] SI ROBOT lewat proxy ditolak (token): ${data.robot_id}`);
      send(socket, { code: 'ERROR', data: { error: 'UNAUTHORIZED', message: 'SI ROBOT lewat jalur publik wajib bertoken' } });
      return;
    }
    const registered = await registry.lookup(data.robot_id);
    if (!registered.ok) {
      send(socket, { code: 'ERROR', data: { error: registered.reason } });
      return;
    }
    if (!sessionManager.get(socket) || socket.readyState !== socket.OPEN) return;
    const result = sessionManager.attachRobot(socket, data.robot_id);
    if (!result.success) {
      logger.warn(`[Router] SI ROBOT ditolak (duplikat): ${data.robot_id}`);
      send(socket, {
        code: 'ERROR',
        data: { error: 'DUPLICATE_ROBOT_ID', message: `Duplicate ROBOT_ID: ${data.robot_id}`, timestamp: new Date().toISOString() }
      });
      return;
    }
    logger.info(`[Router] robot cocok dengan registry, identitas fisik belum terautentikasi: ${data.robot_id}`);
    send(socket, { code: 'ACK_SOFT', data: { robot_id: data.robot_id, authenticated: false, timestamp: new Date().toISOString() } });
    broadcastToUis(presenceFrame(data.robot_id, true, sessionManager.get(socket)), data.robot_id);
    // Robot tersambung lagi saat masih terkunci: henti yang tadi mungkin tidak sampai, kirim ulang.
    if (latch().has(data.robot_id)) {
      emergencyFrames(data.robot_id, { reason: 'ESTOP_LATCHED' }).forEach((f) => send(socket, f));
      logger.warn(`[Router] ${data.robot_id} tersambung saat henti darurat terkunci: frame henti dikirim ulang`);
    }
    return;
  }
  if (data.type === 'UI') {
    const uiId = typeof data.ui_id === 'string' ? data.ui_id : '';
    const instanceId = DeviceRegistry.validInstanceId(data.instance_id) ? data.instance_id : null;
    const hasDevice = typeof data.device_token === 'string' && !!data.device_token;
    const hasShared = typeof data.token === 'string' && !!data.token;
    if (!uiId || (!hasDevice && !hasShared) || (hasDevice && !instanceId)) {
      send(socket, { code: 'ERROR', data: { error: 'INVALID_SI', message: 'SI UI wajib {ui_id, token} atau {ui_id, instance_id, device_token}' } });
      return;
    }
    let auth;
    if (hasDevice) {
      // Tablet terpasang (pairing): token perangkat harus cocok dengan ui_id + instance_id.
      if (!devices().verify(uiId, instanceId, data.device_token)) {
        logger.warn(`[Router] SI UI ditolak (perangkat tidak terpasang): ${uiId} token ${tokenPrefix(data.device_token)}`);
        send(socket, { code: 'ERROR', data: { error: 'DEVICE_UNPAIRED', message: 'Perangkat belum/tidak lagi dipasangkan. Pasangkan ulang.' } });
        return;
      }
      auth = 'device';
    } else {
      if (!config.WS_AUTH_TOKEN || !safeEqual(data.token, config.WS_AUTH_TOKEN)) {
        logger.warn(`[Router] SI UI ditolak (token): ${uiId}`);
        send(socket, { code: 'ERROR', data: { error: 'UNAUTHORIZED', message: 'Token UI tidak valid' } });
        return;
      }
      auth = 'shared';
    }
    const result = sessionManager.attachUI(socket, uiId, { instanceId, auth, force: data.force === true });
    if (!result.success) {
      logger.warn(`[Router] SI UI ditolak (duplikat): ${uiId}`);
      send(socket, {
        code: 'ERROR',
        data: { error: 'DUPLICATE_UI_ID', message: `Duplicate UI_ID: ${uiId}`, timestamp: new Date().toISOString() }
      });
      return;
    }
    if (result.replaced) {
      // Sesi lama (hantu dari tablet yang sama, atau diambil alih manual) ditutup; klien lama tidak boleh reconnect.
      logger.info(`[Router] sesi UI lama diganti: ${uiId}${data.force === true ? ' (ambil alih)' : ''}`);
      try { result.replaced.close(4001, 'SESSION_REPLACED'); } catch { /* sudah tertutup */ }
    }
    logger.info(`[Router] UI terdaftar (SI, ${auth}): ${uiId}`);
    send(socket, { code: 'ACK_SOFT', data: { ui_id: uiId, auth, timestamp: new Date().toISOString() } });
    // Sebelum presence: bila henti darurat terkunci, layar merah mencatat pelayanan ini untuk dipulihkan nanti.
    if (auth === 'device') for (const frame of bedside.frames()) send(socket, frame);
    // UI yang baru tersambung (dashboard restart, tablet baru buka) langsung tahu robot mana yang tersambung.
    for (const robotId of sessionManager.listRobots()) {
      const rs = sessionManager.get(sessionManager.getRobot(robotId));
      if (rs) send(socket, presenceFrame(robotId, true, rs));
    }
    for (const [robotId, info] of latch().entries()) send(socket, estopFrame(robotId, info.reason, info.by));
    for (const frame of openAttention.values()) send(socket, frame);
    return;
  }
  send(socket, { code: 'ERROR', data: { error: 'INVALID_SI', message: 'type wajib ROBOT atau UI' } });
}

const PAIR_LIMIT = 5, PAIR_WINDOW_MS = 60_000;

/** PAIR (sebelum SI): tukar kode 6 digit dengan token perangkat. Gagal apa pun -> PAIR_INVALID. */
function handlePair(socket, data) {
  const session = sessionManager.get(socket);
  if (!session) return;
  if (session.identity) return send(socket, { code: 'ERROR', data: { error: 'SESSION_ALREADY_IDENTIFIED' } });
  const now = Date.now();
  session.pairTimes = (session.pairTimes || []).filter((t) => now - t < PAIR_WINDOW_MS);
  if (session.pairTimes.length >= PAIR_LIMIT) {
    return send(socket, { code: 'ERROR', data: { error: 'PAIR_RATE_LIMITED', message: 'Terlalu banyak percobaan. Tunggu 1 menit.' } });
  }
  session.pairTimes.push(now);
  const d = data && typeof data === 'object' ? data : {};
  const res = devices().redeem(d.ui_id, d.code, d.instance_id);
  if (!res.ok) {
    logger.warn(`[Router] PAIR ditolak: ${DeviceRegistry.validUiId(d.ui_id) ? d.ui_id : '(ui_id tidak valid)'}`);
    return send(socket, { code: 'ERROR', data: { error: 'PAIR_INVALID', message: 'Kode pairing salah atau kedaluwarsa.' } });
  }
  // Satu ui_id = satu perangkat: sesi perangkat lama (instance lain) dicabut.
  if (res.replaced && res.replaced.instance_id !== d.instance_id) closeDeviceSession(d.ui_id, 'DEVICE_REVOKED');
  logger.info(`[Router] perangkat dipasangkan: ${d.ui_id} token ${tokenPrefix(res.device_token)}`);
  send(socket, { code: 'PAIR_OK', data: { ui_id: d.ui_id, device_token: res.device_token, paired_at: res.paired_at } });
}

/** Tutup sesi UI hidup milik perangkat terpasang (auth device) untuk ui_id. */
function closeDeviceSession(uiId, reason) {
  const sock = sessionManager.getUI(uiId);
  const s = sock && sessionManager.get(sock);
  if (!s || !s.identity || s.identity.auth !== 'device') return false;
  sessionManager.detach(sock);
  try { sock.close(4002, reason); } catch { /* sudah tertutup */ }
  return true;
}

/** UNPAIR dari tablet sendiri (sesi SI-UI auth device): cabut token, balas, lalu tutup normal. */
function handleUnpair(socket) {
  const s = sessionManager.get(socket);
  if (!s || !s.identity || s.identity.type !== 'UI' || s.identity.auth !== 'device') {
    return send(socket, { code: 'ERROR', data: { error: 'DEVICE_SESSION_REQUIRED', message: 'UNPAIR hanya dari tablet yang dipasangkan' } });
  }
  const uiId = s.identity.id;
  devices().revoke(uiId);
  logger.info(`[Router] perangkat dilupakan (UNPAIR): ${uiId}`);
  send(socket, { code: 'UNPAIR_OK', data: { ui_id: uiId, timestamp: new Date().toISOString() } });
  sessionManager.detach(socket);
  try { socket.close(1000, 'UNPAIRED'); } catch { /* sudah tertutup */ }
}

/** Admin (HTTP internal / CLI): buat kode, cabut, daftar perangkat. */
const pairing = {
  createCode(uiId) {
    const r = devices().createCode(uiId);
    if (r.ok) logger.info(`[Router] kode pairing dibuat untuk ${uiId}, berlaku s.d. ${r.expires_at}`);
    return r;
  },
  revoke(uiId) {
    const revoked = devices().revoke(uiId);
    const closed = closeDeviceSession(uiId, 'DEVICE_REVOKED');
    if (revoked) logger.info(`[Router] perangkat dicabut admin: ${uiId}`);
    return { revoked, closed };
  },
  list() { return devices().list(); },
  codes() { return devices().activeCodes(); }
};

// Label titik MAPPING_FLAG terakhir per robot: ACK FLAGGED robot tidak membawa goal_name, jadi gateway
// menitipkannya (field tambahan `goal_name`) agar tablet/dashboard tahu titik mana yang baru ditandai.
const pendingFlagLabel = new Map();

async function handleUplink(socket, msg) {
  const session = sessionManager.get(socket);
  if (!session || !session.identity || session.identity.type !== 'ROBOT') {
    return send(socket, { code: 'ERROR', data: { error: 'NO_SESSION', message: 'Kirim SI ROBOT lebih dulu' } });
  }
  const robotId = session.identity.id;
  if (sessionManager.getRobot(robotId) !== socket) return; // obsolete transport session
  const gatewayReceivedAt = new Date().toISOString();
  const sourceTimestamp = typeof msg.data?.timestamp === 'string' ? msg.data.timestamp : null;
  const gatewayReceiveSequence = ++session.gatewayReceiveSequence;
  const extra = {};
  if (msg.code === 'ACK' && msg.data && msg.data.command_id === 'MAPPING_FLAG' && pendingFlagLabel.has(robotId)) {
    if (!msg.data.goal_name) extra.goal_name = pendingFlagLabel.get(robotId);
    pendingFlagLabel.delete(robotId);
  }
  // Legacy timestamp remains gateway receive time; source time is preserved separately.
  const enriched = {
    code: msg.code,
    message_id: msg.message_id || generateMessageId(),
    data: { ...msg.data, ...extra, robot_id: robotId, timestamp: gatewayReceivedAt,
      sourceTimestamp, gatewayReceivedAt, sessionEpoch: session.sessionEpoch,
      gatewayReceiveSequence, freshness: 'FRESH',
      device_authenticated: false }
  };
  const sameBed = bedside.uplink(robotId, msg.code, msg.data); // sebelum await: BRIEF/ROUTE backend menyusul setelah ini
  await kafkaProducer.produce(TOPICS.SIMRS_ROBOT_EVENTS, enriched, robotId);
  if (sessionManager.getRobot(robotId) !== socket) return;
  broadcastToUis(enriched, robotId);
  backendEvents.forward(enriched);
  if (msg.code === 'GOAL_COMPLETE') clearAttention(robotId, sameBed); // robot sudah pindah tujuan/berputar: permintaan lama tidak berlaku
}

/** Relay uplink robot ke sesi UI: sesi SI-UI menerima SEMUA (by identity),
 *  UI legacy (tanpa identity) tetap by channel `all`/`robot:<id>` (tanpa frame dobel). */
function broadcastToUis(frame, robotId) {
  for (const [sock, s] of sessionManager.sessions) {
    if (s.identity && s.identity.type === 'UI') {
      send(sock, frame);
    } else if (!s.identity && s.channels.size > 0) {
      if (s.channels.has('all') || s.channels.has(`robot:${robotId}`)) send(sock, frame);
    }
  }
}

/**
 * BRIEF dari backend (envelope HMI_BRIEF) ke tablet HMI: obat, identitas aman (mrnHash/inisial/alergi), letak tray.
 * Hanya sesi UI hasil pairing (auth device). Relay dashboard (token bersama) tidak menerima data pasien ini.
 * Tablet memfilter sendiri berdasarkan robot_id. Tidak diteruskan ke robot maupun Kafka.
 */
function deliverHmiBrief(data) {
  if (!data || typeof data !== 'object' || typeof data.robot_id !== 'string' || !data.robot_id
      || !Array.isArray(data.items) || data.items.length === 0) return { ok: false, reason: 'INVALID_BRIEF' };
  bedside.brief(data.robot_id, data);
  const frame = { code: 'BRIEF', data };
  let sent = 0;
  for (const [sock, s] of sessionManager.sessions) {
    if (s.identity && s.identity.type === 'UI' && s.identity.auth === 'device') { send(sock, frame); sent += 1; }
  }
  logger.info(`[Router] BRIEF seq=${data.sequence} robot=${data.robot_id} -> ${sent} tablet terpasang`);
  return { ok: true, sent };
}

/**
 * ROUTE dari backend (envelope HMI_ROUTE) ke tablet HMI: ruangan tujuan tiap urutan manifest, untuk teks
 * "Berjalan menuju ruangan X". Hanya kode ruangan (tanpa data pasien). Sama seperti BRIEF: hanya sesi UI hasil pairing,
 * tidak ke robot maupun Kafka, best effort.
 */
function deliverHmiRoute(data) {
  if (!data || typeof data !== 'object' || typeof data.robot_id !== 'string' || !data.robot_id
      || !Array.isArray(data.stops) || data.stops.length === 0 || data.stops.length > 24) return { ok: false, reason: 'INVALID_ROUTE' };
  const stops = [];
  for (const s of data.stops) {
    if (!s || !Number.isInteger(s.sequence) || s.sequence < 1 || typeof s.room !== 'string' || !s.room.trim()) return { ok: false, reason: 'INVALID_ROUTE' };
    stops.push({ sequence: s.sequence, room: s.room.trim().slice(0, 40) });
  }
  bedside.route(data.robot_id, stops);
  const frame = { code: 'ROUTE', data: { robot_id: data.robot_id, stops } };
  let sent = 0;
  for (const [sock, s] of sessionManager.sessions) {
    if (s.identity && s.identity.type === 'UI' && s.identity.auth === 'device') { send(sock, frame); sent += 1; }
  }
  logger.info(`[Router] ROUTE robot=${data.robot_id} stops=${stops.length} -> ${sent} tablet terpasang`);
  return { ok: true, sent };
}

const CALL_TO_TABLET = new Set(['CALL_PROBE', 'CALL_REQUEST', 'CALL_SIGNAL', 'CALL_END']);
const CALL_FROM_TABLET = new Set(['CALL_ACCEPT', 'CALL_DECLINE', 'CALL_SIGNAL', 'CALL_END']);
const callSockets = new Map(); // call_id -> tablet yang mengangkat

/**
 * Panggilan suara perawat (envelope HMI_CALL) ke tablet terpasang. Kotak surat dan izin panggilan tetap di backend;
 * gateway hanya mengantar. Isinya SDP (alamat jaringan), jadi tidak disiarkan ke dashboard, Kafka, atau robot.
 * CALL_PROBE hanya memeriksa. Panggilan baru hanya boleh saat robot berhenti di bed.
 */
function deliverHmiCall(input) {
  if (!input || typeof input !== 'object' || typeof input.robot_id !== 'string' || !input.robot_id || !CALL_TO_TABLET.has(input.code)
      || (input.code !== 'CALL_PROBE' && (typeof input.call_id !== 'string' || !input.call_id))) return { ok: false, status: 400, reason: 'INVALID_CALL' };
  const { code, ...data } = input;
  const opening = code === 'CALL_PROBE' || code === 'CALL_REQUEST';
  const owner = callSockets.get(data.call_id);
  const tablets = owner ? [owner] : [...sessionManager.sessions]
    .filter(([, s]) => s.identity && s.identity.type === 'UI' && s.identity.auth === 'device').map(([sock]) => sock);
  if (code === 'CALL_END') callSockets.delete(data.call_id);
  if (opening && tablets.length === 0) return { ok: false, status: 409, reason: 'TABLET_OFFLINE' };
  if (opening && !bedside.atBed(data.robot_id)) return { ok: false, status: 409, reason: 'ROBOT_NOT_AT_BED' };
  if (code === 'CALL_PROBE') return { ok: true, sent: 0 };
  let sent = 0;
  for (const sock of tablets) if (send(sock, { code, data })) sent += 1;
  if (opening && sent === 0) return { ok: false, status: 409, reason: 'TABLET_OFFLINE' };
  return { ok: true, sent };
}

/** CALL_* dari tablet terpasang ke backend, berurutan per sambungan. Tidak ke robot, dashboard, atau Kafka. */
function handleHmiCall(socket, session, msg) {
  if (session.identity.auth !== 'device') return send(socket, { code: 'ERROR', data: { error: 'DEVICE_SESSION_REQUIRED' } });
  const target = resolveTarget(msg);
  const callId = msg.data && msg.data.call_id;
  if (!target || typeof callId !== 'string' || !callId || callId.length > 64) return send(socket, { code: 'ERROR', data: { error: 'INVALID_CALL' } });
  const { reason, kind, payload } = msg.data;
  const frame = { code: msg.code, data: { robot_id: target, call_id: callId, reason, kind, payload } };
  // Tanpa kabar ini tablet menunggu di layar "Menyambungkan" padahal panggilannya sudah tidak ada.
  const gone = () => send(socket, { code: 'CALL_END', data: { robot_id: target, call_id: callId, reason: 'CALL_UNAVAILABLE' } });
  const step = async () => {
    const owner = callSockets.get(callId);
    if (owner && owner !== socket) { if (msg.code === 'CALL_ACCEPT') gone(); return; }
    const ok = await backendEvents.call(frame);
    if (ok && msg.code === 'CALL_ACCEPT') callSockets.set(callId, socket);
    if (msg.code === 'CALL_END' || msg.code === 'CALL_DECLINE') callSockets.delete(callId);
    if (!ok && (msg.code === 'CALL_ACCEPT' || kind === 'answer')) gone();
  };
  session.callQueue = (session.callQueue || Promise.resolve()).then(step)
    .catch((err) => logger.warn('[Router] panggilan suara gagal diteruskan:', err.message));
  return session.callQueue;
}

/**
 * Umumkan robot OFFLINE saat socket SI ROBOT terputus. Ini mengisi kontrak
 * join/leave roster agar BFF tidak mempertahankan status READY yang stale.
 * Event ini hanya menyatakan koneksi gateway putus; bukan bukti robot berhenti.
 */
function handleDisconnect(socket) {
  for (const [id, sock] of callSockets) if (sock === socket) callSockets.delete(id);
  const session = sessionManager.get(socket);
  if (!session || !session.identity || session.identity.type !== 'ROBOT') return;
  const robotId = session.identity.id;
  if (sessionManager.robots.get(robotId) !== socket) return;
  const frame = {
    code: 'READY',
    message_id: generateMessageId(),
    data: { robot_id: robotId, status: 'OFFLINE', mode: 'OFFLINE', timestamp: new Date().toISOString(),
      sessionEpoch: session.sessionEpoch, gatewayReceiveSequence: ++session.gatewayReceiveSequence,
      freshness: 'UNKNOWN', device_authenticated: false }
  };
  broadcastToUis(frame, robotId);
  broadcastToUis(presenceFrame(robotId, false, session), robotId);
  kafkaProducer.produce(TOPICS.SIMRS_ROBOT_EVENTS, frame, robotId)
    .catch((err) => logger.error('[Router] publish robot OFFLINE gagal:', err.message));
}

/**
 * Kehadiran robot di gateway (hanya koneksi, BUKAN bukti robot siap atau aman bergerak). Robot idle tidak mengirim
 * frame, jadi tanpa ini dashboard menganggapnya offline setelah TTL, dan tablet tidak tahu robot sedang restart.
 * Tidak dikirim ke Kafka.
 */
function presenceFrame(robotId, online, session) {
  return {
    code: 'ROBOT_PRESENCE',
    message_id: generateMessageId(),
    // Tanpa gatewayReceiveSequence: urutan itu milik frame telemetri; presence yang menyalipnya membuat BATTERY/POSITION ditolak relay sebagai basi.
    data: { robot_id: robotId, online, timestamp: new Date().toISOString(),
      sessionEpoch: session ? session.sessionEpoch : undefined,
      estop_latched: latch().has(robotId),
      freshness: 'UNKNOWN', device_authenticated: false }
  };
}

/** Denyut kehadiran semua robot yang tersambung (dipanggil berkala server.js). */
function broadcastPresence() {
  bedside.sweep();
  for (const robotId of sessionManager.listRobots()) {
    const rs = sessionManager.get(sessionManager.getRobot(robotId));
    if (rs) broadcastToUis(presenceFrame(robotId, true, rs), robotId);
  }
}

// ---------------------------------------------------------------------------
// Downlink UI -> robot. Hanya dari sesi SI-UI; kode whitelist. Target:
// data.robot_id (atau top-level {action:'robot', id}) -> satu robot
// (robot_id di-inject); absen -> broadcast semua robot (robot filter sendiri,
// ACK IGNORED bila bukan miliknya).
// ---------------------------------------------------------------------------

const DOWNLINK_CODES = new Set([
  'TELEOP', 'MOVE', 'OP', 'MODE',
  'MAPPING_START', 'MAPPING_STOP', 'MAPPING_SAVE', 'MAPPING_FLAG',
  'MAP_SELECTED', 'MAP_DATA',
  'INTERRUPT', 'INTERRUPT_CONFIRM', 'INTERRUPT_CANCEL',
  'PICKUP_CONFIRM',
  // HMI tablet -> robot (bukan gerak): selesai menjelaskan obat, status video call
  'PRESENT_DONE', 'CALL_STATE',
  // Stop darurat perangkat lunak (pola TIFA): EMERGENCY_STOP selalu lolos dan mengunci; ESTOP_RESET melepas kunci.
  'EMERGENCY_STOP', 'ESTOP_RESET'
]);
const NON_MOTION_CODES = new Set(['PRESENT_DONE', 'CALL_STATE']);

function resolveTarget(msg) {
  const d = msg.data;
  if (d && typeof d === 'object' && typeof d.robot_id === 'string' && d.robot_id.trim()) return d.robot_id.trim();
  if (msg.action === 'robot' && typeof msg.id === 'string' && msg.id.trim()) return msg.id.trim();
  return null;
}

function isTargetedStop(code, data) {
  if (code === 'EMERGENCY_STOP') return true;
  return code === 'TELEOP' && data && typeof data === 'object' &&
    data.linear === 0 && data.angular === 0;
}

function stopCommandId(data) {
  const id = data?.command_id;
  return typeof id === 'string' && /^[0-9a-f-]{36}$/.test(id) ? id : undefined;
}

function stopDelivery(socket, target, data, outcome) {
  return send(socket, { code: 'STOP_DELIVERY', data: {
    robot_id: target, command_id: stopCommandId(data), sent: 'EMERGENCY_STOP', outcome, source: 'GATEWAY'
  } });
}

/**
 * Robot yang belum mengenal EMERGENCY_STOP membuang kode tak dikenal. Karena itu E-stop juga
 * mengirim TELEOP nol (hentikan gerak manual) dan INTERRUPT (jeda goal Nav2; robot diam → REJECTED tanpa efek).
 * Melanjutkan setelah reset tetap keputusan operator: INTERRUPT_CANCEL (lanjut) / INTERRUPT_CONFIRM (batal).
 */
function emergencyFrames(robotId, data) {
  const base = { robot_id: robotId };
  const commandId = stopCommandId(data);
  if (commandId) base.command_id = commandId;
  return [
    { code: 'EMERGENCY_STOP', data: { ...base, reason: typeof data?.reason === 'string' ? data.reason.slice(0, 80) : 'WEB' } },
    { code: 'TELEOP', data: { ...base, linear: { x: 0, y: 0, z: 0 }, angular: { x: 0, y: 0, z: 0 } } },
    { code: 'INTERRUPT', data: { ...base } }
  ];
}

/**
 * HMI_REPORT dari tablet terpasang: laporan interaksi satu tujuan. Tidak dikirim ke robot.
 * Divalidasi (whitelist), disimpan backend, lalu ke Kafka + semua UI, dan baru setelah itu dibalas ack.
 * Backend belum terjangkau -> ERROR REPORT_NOT_STORED: tablet menyimpan laporannya dan mengirim ulang.
 */
async function handleHmiReport(socket, session, msg) {
  if (session.identity.auth !== 'device') return send(socket, { code: 'ERROR', data: { error: 'DEVICE_SESSION_REQUIRED' } });
  const target = resolveTarget(msg);
  if (!target) return send(socket, { code: 'ERROR', data: { error: 'ROBOT_ID_REQUIRED' } });
  const norm = normalizeHmiReport(msg.data);
  if (!norm.ok) return send(socket, { code: 'ERROR', data: { error: norm.error, robot_id: target } });
  const frame = {
    code: 'HMI_REPORT',
    message_id: msg.message_id || generateMessageId(),
    data: { ...norm.report, robot_id: target, timestamp: new Date().toISOString(), source: 'HMI' }
  };
  const { missionId, revision, outcome } = norm.report;
  if (outcome === 'NOT_COLLECTED' && missionId) bedside.skipped(target, missionId);
  let result = { stored: false, reason: 'NO_MISSION_ID' };
  if (missionId) {
    result = await backendEvents.store(frame);
    if (!result) return send(socket, { code: 'ERROR', data: { error: 'REPORT_NOT_STORED', robot_id: target, missionId, revision } });
  }
  await kafkaProducer.produce(TOPICS.SIMRS_ROBOT_EVENTS, frame, target);
  broadcastToUis(frame, target);
  send(socket, { code: 'HMI_REPORT_ACK', data: { robot_id: target, sequence: norm.report.sequence, missionId, revision,
    stored: result.stored === true, reason: result.reason || null, message_id: frame.message_id } });
}

/** Siaran henti darurat ke UI; `latched` = gateway menolak perintah gerak sampai ESTOP_RESET. */
function estopFrame(robotId, reason, by) {
  return { code: 'EMERGENCY_STOP', data: { robot_id: robotId, reason: reason || 'WEB', source: 'GATEWAY', latched: latch().has(robotId), from_ui: by, timestamp: new Date().toISOString() } };
}

const ATTENTION_REASONS = new Set(['PICKUP_TIMEOUT', 'IDENTITY_BLOCKED', 'NURSE_REQUEST']);

/** `sameBed`: robot hanya berputar di bed yang sama, jadi pasien yang memanggil perawat masih menunggu. */
function clearAttention(robotId, sameBed = false) {
  const open = openAttention.get(robotId);
  if (!open || (sameBed && open.data.reason === 'NURSE_REQUEST')) return;
  openAttention.delete(robotId);
  broadcastToUis({ ...open, message_id: generateMessageId(), data: { ...open.data, active: false, timestamp: new Date().toISOString() } }, robotId);
}

/**
 * HMI_ATTENTION dari tablet terpasang: perawat diminta datang (obat belum diambil / gelang tidak cocok).
 * Tidak dikirim ke robot dan tidak menggerakkan apa pun. Disiarkan ke UI dan dicatat backend sebagai peristiwa misi.
 */
function handleHmiAttention(socket, session, msg) {
  if (session.identity.auth !== 'device') return send(socket, { code: 'ERROR', data: { error: 'DEVICE_SESSION_REQUIRED' } });
  const target = resolveTarget(msg);
  const d = msg.data || {};
  if (!target) return send(socket, { code: 'ERROR', data: { error: 'ROBOT_ID_REQUIRED' } });
  if (!Number.isInteger(d.sequence) || d.sequence < 1 || d.sequence > 1000 || !ATTENTION_REASONS.has(d.reason) || typeof d.active !== 'boolean') {
    return send(socket, { code: 'ERROR', data: { error: 'INVALID_ATTENTION', robot_id: target } });
  }
  if (!d.active) return clearAttention(target);
  const frame = { code: 'HMI_ATTENTION', message_id: generateMessageId(),
    data: { robot_id: target, sequence: d.sequence, reason: d.reason, active: true, source: 'HMI', timestamp: new Date().toISOString() } };
  const prev = openAttention.get(target);
  openAttention.set(target, frame);
  broadcastToUis(frame, target);
  if (!prev || prev.data.sequence !== d.sequence || prev.data.reason !== d.reason) backendEvents.forward(frame); // satu catatan per kejadian
}

/**
 * ESTOP_RESET melepas kunci walau robot offline atau gate gerak mati (melepas kunci bukan perintah gerak).
 * Tablet tidak boleh melepas: hanya sesi token bersama, yang peran OPERATOR-nya diperiksa BFF.
 */
async function handleEstopReset(socket, session, target) {
  if (session.identity.auth === 'device') {
    return send(socket, { code: 'ERROR', data: { error: 'ESTOP_RESET_OPERATOR_ONLY', robot_id: target } });
  }
  latch().release(target);
  logger.warn(`[Router] ESTOP_RESET ${target} oleh ${session.identity.id}`);
  broadcastToUis({ code: 'ESTOP_RESET', data: { robot_id: target, source: 'GATEWAY', from_ui: session.identity.id, timestamp: new Date().toISOString() } }, target);
  let delivered = false;
  if (config.ALLOW_ROBOT_MOTION && (await registry.lookup(target)).ok) {
    const sock = sessionManager.getRobot(target);
    // STOP baru bisa masuk selama lookup: jangan kirim reset yang sudah basi.
    if (sock && !latch().has(target)) delivered = send(sock, { code: 'ESTOP_RESET', data: { robot_id: target } });
  }
  send(socket, { code: 'DOWNLINK_SENT', data: { robot_id: target, sent: 'ESTOP_RESET', outcome: delivered ? 'SENT_UNCONFIRMED' : 'LATCH_RELEASED' } });
}

async function handleUIDownlink(socket, msg) {
  const session = sessionManager.get(socket);
  if (!session || !session.identity || session.identity.type !== 'UI') {
    return send(socket, { code: 'ERROR', data: { error: 'UI_SESSION_REQUIRED', message: 'Downlink hanya dari sesi SI UI' } });
  }
  if (msg.code === 'HMI_REPORT') return handleHmiReport(socket, session, msg);
  if (msg.code === 'HMI_ATTENTION') return handleHmiAttention(socket, session, msg);
  if (CALL_FROM_TABLET.has(msg.code)) return handleHmiCall(socket, session, msg);
  if (!DOWNLINK_CODES.has(msg.code)) {
    return send(socket, { code: 'ERROR', data: { error: 'CODE_NOT_ALLOWED', message: `Kode downlink tidak diizinkan: ${msg.code}` } });
  }
  const target = resolveTarget(msg);
  if (!target) return send(socket, { code: 'ERROR', data: { error: 'ROBOT_ID_REQUIRED' } });
  if (msg.code === 'ESTOP_RESET') return handleEstopReset(socket, session, target);
  if (!config.ALLOW_ROBOT_MOTION && !NON_MOTION_CODES.has(msg.code) && !isTargetedStop(msg.code, msg.data)) {
    return send(socket, { code: 'ERROR', data: { error: 'DEVICE_AUTH_UNAVAILABLE' } });
  }
  const stopFrame = isTargetedStop(msg.code, msg.data);
  // Upaya berhenti tidak boleh tertahan registry/backend yang lambat atau mati.
  if (!stopFrame) {
    const eligible = await registry.lookup(target);
    if (!eligible.ok) return send(socket, { code: 'ERROR', data: { error: eligible.reason } });
  }
  // E-stop dari web/tablet juga diumumkan ke semua sesi UI (tablet HMI menampilkan layar henti darurat),
  // karena robot asli tidak memantulkan status henti (belum ada handler EMERGENCY_STOP, rencana R2).
  if (msg.code === 'EMERGENCY_STOP') {
    const reason = typeof msg.data?.reason === 'string' ? msg.data.reason.slice(0, 80) : 'WEB';
    // Kunci dipasang sebelum cek offline: robot yang sedang putus tetap terkunci saat kembali.
    latch().set(target, { reason, by: session.identity.id, at: new Date().toISOString() });
    broadcastToUis(estopFrame(target, reason, session.identity.id), target);
    backendEvents.stopRequested(target, stopCommandId(msg.data) || generateMessageId(), new Date().toISOString());
  }
  const sock = sessionManager.getRobot(target);
  if (!sock && msg.code === 'EMERGENCY_STOP' && stopCommandId(msg.data))
    return stopDelivery(socket, target, msg.data, 'NOT_SENT');
  if (!sock) return send(socket, { code: 'ERROR', data: { error: 'ROBOT_OFFLINE', robot_id: target } });
  if (msg.code === 'EMERGENCY_STOP') {
    const sentAll = emergencyFrames(target, msg.data).map((f) => send(sock, f)).every(Boolean);
    logger.warn(`[Router] EMERGENCY_STOP -> ${target} (${sentAll ? 'terkirim' : 'sebagian gagal'})`);
    return stopDelivery(socket, target, msg.data, sentAll ? 'SENT_UNCONFIRMED' : 'UNKNOWN');
  }
  const frame = uiFrame(msg.code, { ...msg.data, robot_id: target }, teleopCfg());
  if (!frame) return send(socket, { code: 'ERROR', data: { error: 'INVALID_PARAMS', robot_id: target } });
  // Diperiksa tepat sebelum kirim (setelah lookup): STOP yang masuk belakangan tetap menang.
  if (latch().has(target) && !stopFrame && msg.code !== 'INTERRUPT' && !NON_MOTION_CODES.has(msg.code)) {
    return send(socket, { code: 'ERROR', data: { error: 'ESTOP_LATCHED', robot_id: target, sent: msg.code } });
  }
  const delivered = send(sock, frame);
  if (delivered && msg.code === 'PICKUP_CONFIRM') {
    clearAttention(target, bedside.confirmed(target, msg.data));
    // Backend tidak melihat downlink UI. Hanya tablet terpasang yang boleh jadi sumber catatan pengambilan obat.
    if (session.identity.auth === 'device' && Number.isInteger(msg.data?.sequence)) {
      backendEvents.forward({ code: 'PICKUP_CONFIRM', message_id: generateMessageId(), data: { robot_id: target, sequence: msg.data.sequence,
        collected: msg.data.collected !== false, method: typeof msg.data.method === 'string' ? msg.data.method.slice(0, 40) : 'UNKNOWN', source: 'HMI', timestamp: new Date().toISOString() } });
    }
  }
  if (delivered && msg.code === 'PRESENT_DONE') bedside.presentDone(target);
  if (delivered && msg.code === 'MAPPING_FLAG' && frame.data && typeof frame.data.goal_name === 'string') pendingFlagLabel.set(target, frame.data.goal_name.slice(0, 80));
  send(socket, {
    code: isTargetedStop(msg.code, msg.data) ? 'STOP_DELIVERY' : 'DOWNLINK_SENT',
    data: { robot_id: target, sent: msg.code, outcome: delivered ? 'SENT_UNCONFIRMED' : 'UNKNOWN' }
  });
}

/**
 * Downlink envelope ROBOT_COMMAND dari bridge HTTP backend (kontrak
 * robot-command.md) -> dikonversi frame TIFA verbatim ke robot. Robot tak
 * dikenal/offline -> uplink sintetis ROBOT_COMMAND_RESULT {REJECTED,
 * UNKNOWN_ROBOT} (Kafka + broadcast UI) agar dedupe commandId tetap jalan.
 */
async function deliverRobotCommand(envelope) {
  const data = envelope.data || {};
  const robotId = data.robotId || data.robot_id;
  if (typeof robotId !== 'string' || !robotId.trim()) return { accepted: false, reason: 'ROBOT_ID_REQUIRED' };
  // Terjemahkan ke frame TIFA yang dimengerti robot (src/core/robot-frames.js).
  const built = commandFrames(data.command, data.params, robotId, data.commandId, teleopCfg());
  if (built.error) return { accepted: false, reason: built.error };
  // Administrative eligibility is checked even though hardware possession cannot yet be proved.
  const eligible = await registry.lookup(robotId);
  if (!eligible.ok) return { accepted: false, reason: eligible.reason };
  // Tanpa ALLOW_ROBOT_MOTION hanya "stop nol" yang boleh (identitas fisik belum terautentikasi).
  if (!config.ALLOW_ROBOT_MOTION &&
      (data.command !== 'CMD_TELEOP_DRIVE' || !data.params || data.params.linear !== 0 || data.params.angular !== 0)) {
    return { accepted: false, reason: 'DEVICE_AUTH_UNAVAILABLE' };
  }
  const zeroTeleop = data.command === 'CMD_TELEOP_DRIVE' && data.params?.linear === 0 && data.params?.angular === 0;
  if (latch().has(robotId) && !zeroTeleop) return { accepted: false, reason: 'ESTOP_LATCHED' };
  const socket = sessionManager.getRobot(robotId);
  if (socket) {
    let sent = send(socket, built.frames[0]);
    if (sent && data.command === 'CMD_DISPATCH_OP') clearAttention(robotId);
    if (sent && data.command === 'CMD_PICKUP_CONFIRM') bedside.confirmed(robotId, data.params);
    // Frame berikutnya (mis. INTERRUPT lalu INTERRUPT_CONFIRM) diberi jeda agar robot sempat berpindah mode.
    built.frames.slice(1).forEach((f, i) => setTimeout(() => { if (!latch().has(robotId)) send(socket, f); }, 400 * (i + 1)));
    return { accepted: sent, reason: sent ? 'SENT_UNCONFIRMED' : 'ROBOT_OFFLINE',
      sessionEpoch: sessionManager.get(socket)?.sessionEpoch };
  }
  logger.warn(`[Router] downlink ditolak, robot tidak terhubung: ${robotId}`);
  const result = {
    code: 'ROBOT_COMMAND_RESULT',
    message_id: generateMessageId(),
    data: {
      commandId: data.commandId,
      robotId,
      result: 'REJECTED',
      reason: 'UNKNOWN_ROBOT',
      robot_id: robotId,
      timestamp: new Date().toISOString()
    }
  };
  await kafkaProducer.produce(TOPICS.SIMRS_ROBOT_EVENTS, result, robotId);
  broadcastToUis(result, robotId);
  return { accepted: false, reason: 'ROBOT_OFFLINE' };
}

async function handleTifa(socket, msg) {
  if (typeof msg.code !== 'string' || !msg.code) {
    return send(socket, { code: 'ERROR', data: { error: 'INVALID_MESSAGE', message: 'code wajib string' } });
  }
  if (msg.code === 'SI') return handleSI(socket, msg.data);
  if (msg.code === 'PAIR') return handlePair(socket, msg.data);
  const session = sessionManager.get(socket);
  if (session && session.identity && session.identity.type === 'UI') {
    if (msg.code === 'UNPAIR') return handleUnpair(socket);
    return handleUIDownlink(socket, msg);
  }
  return handleUplink(socket, msg);
}

/**
 * Router pesan masuk (client -> server):
 * - Jalur TIFA  : { code: "SI"|"TELEOP"|"ACK"|"READY"|..., data: {...} }
 * - Jalur UI lama: { action: "subscribe", channels: [...] }
 */
async function handleIncoming(socket, rawData) {
  let msg;
  try {
    msg = JSON.parse(rawData.toString());
  } catch {
    if (!allowFrame(sessionManager.get(socket), 'invalid')) { socket.terminate(); return; }
    sendError(socket, 'INVALID_JSON', 'message is not valid JSON');
    return;
  }

  const category = msg?.code === 'SI' ? 'handshake' :
    msg?.code && sessionManager.get(socket)?.identity?.type === 'ROBOT' ? 'telemetry' :
    msg?.code && sessionManager.get(socket)?.identity?.type === 'UI' ?
      (isTargetedStop(msg.code, msg.data) ? 'stop' : 'command') :
    msg?.action === 'subscribe' ? 'handshake' : 'invalid';
  // Stop/E-stop tidak pernah dibatasi rate (pola TIFA): memutus sesi saat operator menekan STOP berulang berbahaya.
  if (category !== 'stop' && !allowFrame(sessionManager.get(socket), category)) {
    if (category === 'command') {
      const bucket = sessionManager.get(socket)?.rateBuckets?.command;
      if (bucket && !bucket.warned) { bucket.warned = true; sendError(socket, 'RATE_LIMITED', category); }
    } else {
      socket.terminate();
    }
    return;
  }

  if (msg && typeof msg === 'object' && 'code' in msg) {
    try {
      await handleTifa(socket, msg);
    } catch (err) {
      logger.error('[Router] TIFA error:', err.message);
      send(socket, { code: 'ERROR', data: { error: 'INTERNAL_ERROR' } });
    }
    return;
  }

  switch (msg && msg.action) {
    case 'subscribe': {
      const s = sessionManager.get(socket);
      // Jalur subscribe legacy wajib Bearer valid (atau sesi SI UI yang
      // sendiri ikut langganan envelope delivery).
      if (!s || (!s.bearer && !(s.identity && s.identity.type === 'UI'))) {
        sendError(socket, 'UNAUTHORIZED', 'subscribe legacy wajib Bearer valid atau sesi SI UI');
        return;
      }
      const keys = parseChannels(msg.channels);
      if (keys.length === 0) {
        sendError(socket, 'NO_VALID_CHANNEL', 'allowed: all | ward:<code> | delivery:<code> | robot:<robotId>');
        return;
      }
      sessionManager.setChannels(socket, keys);
      send(socket, { type: 'SUBSCRIBED', channels: keys });
      logger.debug('[Router] subscribed channels:', keys);
      break;
    }
    default:
      sendError(socket, 'UNKNOWN_ACTION', 'available actions: subscribe');
  }
}

module.exports = { handleIncoming, handleDisconnect, broadcastPresence, sendError, send, deliverRobotCommand, deliverHmiBrief, deliverHmiRoute, deliverHmiCall, pairing,
  _internal: { setDeviceRegistry: (r) => { deviceRegistry = r; }, setEstopLatch: (l) => { estopLatch = l; } } };
