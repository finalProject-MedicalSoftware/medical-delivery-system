/**
 * Robot palsu untuk uji rantai penuh TANPA robot fisik (node scripts/fake-robot.js / npm run fake-robot).
 * Meniru robot_api_node NEVO (status ACK sama dengan source robot):
 * - SI ROBOT -> READY; OP -> ACK ENQUEUED, "berjalan" tiap tray_task -> GOAL_COMPLETE, tunggu PICKUP_CONFIRM (atau auto);
 * - TELEOP menggeser pose; INTERRUPT hanya saat MOVING (selain itu REJECTED), CANCEL lanjut, CONFIRM batal;
 * - MAPPING_START{status:true} STARTED, MAPPING_FLAG{status:true,goal_name} FLAGGED, MAPPING_STOP{status:false} STOPPED,
 *   MAPPING_SAVE{status:true,map_name} SAVED lalu unggah multipart (format robot) ke UPLOAD_URL;
 * - MAP_DATA -> ACK RECEIVED; MAP_SELECTED -> PENDING_MAP_DATA | LOADING -> SUCCESS;
 * - EMERGENCY_STOP -> hentikan semua + ACK STOPPED, TELEOP ditolak sampai ESTOP_RESET (ACK RESET).
 *   (Perilaku E-stop ini rancangan kita; robot asli belum tentu punya handler — lihat rencana R2.)
 *
 * Env: WS_URL (ws://127.0.0.1:8083/ws/v1/deliveries)  ROBOT_ID (TFRB5)  UI_ID (TFUI5)
 *      TRAVEL_MS (6000)  AUTO_PICKUP_MS (8000; 0 = tunggu PICKUP_CONFIRM sungguhan)
 *      UPLOAD_URL (http://127.0.0.1:8082/api/v1/robot-maps/upload)  UPLOAD_TOKEN (opsional, header X-Robot-Upload-Token)
 * Jangan jalankan bersamaan dengan robot fisik ber-ID sama (DUPLICATE_ROBOT_ID).
 */
const WebSocket = require('ws');

const URL_ = process.env.WS_URL || 'ws://127.0.0.1:8083/ws/v1/deliveries';
const ROBOT = process.env.ROBOT_ID || 'TFRB5';
const UI = process.env.UI_ID || 'TFUI5';
const TRAVEL_MS = Number(process.env.TRAVEL_MS || 6000);
const AUTO_PICKUP_MS = Number(process.env.AUTO_PICKUP_MS ?? 8000);
const UPLOAD_URL = process.env.UPLOAD_URL || 'http://127.0.0.1:8082/api/v1/robot-maps/upload';
const UPLOAD_TOKEN = process.env.UPLOAD_TOKEN || '';

const ws = new WebSocket(URL_);
const out = (code, data) => {
  const f = { code, data: { robot_id: ROBOT, ui_id: UI, ...data } };
  ws.send(JSON.stringify(f));
  if (code !== 'POSITION') console.log('->', JSON.stringify(f));
};
const ack = (command_id, status) => out('ACK', { command_id, status });

let mode = 'IDLE', pose = { x: 0, y: 0, yaw: 0 }, queue = [], current = null, travel = null, estop = false;
let flags = [];
const maps = new Set();
const clamp = (v) => Math.max(-1.4, Math.min(1.4, v)); // peta palsu 3x3 m, origin -1.5

function go() {
  mode = 'MOVING';
  const seq = current.seq;
  console.log(`[robot] menuju tray_task ${seq} ${JSON.stringify(current.dest)} (${TRAVEL_MS} ms)`);
  travel = setTimeout(() => {
    travel = null;
    pose = { ...current.dest };
    out('GOAL_COMPLETE', { sequence: seq });
    mode = 'PAUSED'; // menunggu PICKUP_CONFIRM manusia
    if (AUTO_PICKUP_MS > 0) setTimeout(() => pickup(seq), AUTO_PICKUP_MS);
  }, TRAVEL_MS);
}
function next() {
  current = queue.shift();
  if (!current) { mode = 'IDLE'; return; }
  go();
}
function pickup(seq) {
  if (mode !== 'PAUSED') return;
  console.log(`[robot] PICKUP_CONFIRM seq=${seq}`);
  next();
}
function halt() { if (travel) clearTimeout(travel); travel = null; }

/** PGM P5 kecil (dinding di tepi) + YAML ROS, nama file = map_name (pola slam_toolbox). */
function fakeMap(name) {
  const w = 60, h = 60;
  const px = Buffer.alloc(w * h, 254);
  for (let i = 0; i < w; i++) { px[i] = 0; px[(h - 1) * w + i] = 0; px[i * w] = 0; px[i * w + w - 1] = 0; }
  const pgm = Buffer.concat([Buffer.from(`P5\n${w} ${h}\n255\n`), px]);
  const yaml = `image: ${name}.pgm\nmode: trinary\nresolution: 0.05\norigin: [-1.5, -1.5, 0]\nnegate: 0\noccupied_thresh: 0.65\nfree_thresh: 0.25\n`;
  return { pgm, yaml };
}

async function uploadMap(name, category, categoryType) {
  const { pgm, yaml } = fakeMap(name);
  const destinations = flags.map((f) => ({
    destination_id: f.id, category_id: 1, destination_name: f.label, destination_code: `FLAG_${f.id}`,
    x: f.x, y: f.y, yaw: f.yaw, zone: '', is_home: 0,
  }));
  destinations.push({ destination_id: 99, category_id: 1, destination_name: 'Home', destination_code: 'HOME_BASE', x: 0, y: 0, yaw: 0, zone: '', is_home: 1 });
  const form = new FormData();
  form.append('mapName', name);
  form.append('uploadedBy', '1');
  form.append('pgmFile', new Blob([pgm]), `${name}.pgm`);
  form.append('yamlFile', new Blob([yaml]), `${name}.yaml`);
  form.append('categories', JSON.stringify([{ category_id: 1, category_name: category, category_type: categoryType, color: '#2563eb', sort_order: 1, is_active: 1 }]));
  form.append('destinations', JSON.stringify(destinations));
  try {
    const res = await fetch(UPLOAD_URL, { method: 'POST', body: form, headers: UPLOAD_TOKEN ? { 'X-Robot-Upload-Token': UPLOAD_TOKEN } : {} });
    const text = await res.text();
    if (res.status !== 200 && res.status !== 201) {
      out('ERROR', { error_code: 'UPLOAD_ERROR', error_message: `Upload failed HTTP ${res.status}`, severity: 'HIGH' });
      console.log('[robot] unggah gagal:', res.status, text.slice(0, 200));
      return;
    }
    console.log('[robot] unggah peta OK:', text.slice(0, 200));
    flags = [];
  } catch (e) {
    out('ERROR', { error_code: 'UPLOAD_ERROR', error_message: `Upload error: ${e.message}`, severity: 'HIGH' });
  }
}

ws.on('open', () => { ws.send(JSON.stringify({ code: 'SI', data: { type: 'ROBOT', robot_id: ROBOT } })); console.log(`[robot] SI ${ROBOT} -> ${URL_}`); });
ws.on('message', (raw) => {
  let m; try { m = JSON.parse(raw.toString()); } catch { return; }
  const d = m.data || {};
  if (m.code !== 'TELEOP') console.log('<-', JSON.stringify(m).slice(0, 300));
  switch (m.code) {
    case 'ACK_SOFT': return out('READY', { mode: 'NAV', ready: true });
    case 'OP':
      if (estop || mode !== 'IDLE') return out('ERROR', { error_code: 'MOTOR_FAIL', error_message: 'OP rejected: robot not IDLE', severity: 'MEDIUM' });
      queue = (d.tray_tasks || []).map((t, i) => ({ seq: i + 1, dest: t.dest }));
      ack('OP', 'ENQUEUED');
      return next();
    case 'PICKUP_CONFIRM': return pickup(d.sequence);
    case 'INTERRUPT':
      if (mode !== 'MOVING') return ack('INTERRUPT', 'REJECTED');
      halt(); mode = 'INTERRUPTED'; return ack('INTERRUPT', 'ACCEPTED');
    case 'INTERRUPT_CANCEL':
      if (mode !== 'INTERRUPTED' || estop) return ack('INTERRUPT_CANCEL', 'REJECTED');
      ack('INTERRUPT_CANCEL', 'RESUMED'); return go();
    case 'INTERRUPT_CONFIRM':
      if (mode !== 'INTERRUPTED') return ack('INTERRUPT_CONFIRM', 'REJECTED');
      queue = []; current = null; mode = 'IDLE'; return;
    case 'MOVE': if (!estop) { mode = 'IDLE'; pose = { ...d.dest }; } return;
    case 'TELEOP': {
      const lin = Number(d.linear?.x ?? d.linear ?? 0), ang = Number(d.angular?.z ?? d.angular ?? 0);
      if (estop) { if (lin || ang) console.log('[robot] TELEOP diabaikan: E-stop aktif'); return; }
      pose.yaw += ang * 0.15;
      pose.x = clamp(pose.x + Math.cos(pose.yaw) * lin * 0.15);
      pose.y = clamp(pose.y + Math.sin(pose.yaw) * lin * 0.15);
      if (lin || ang) console.log(`[robot] TELEOP lin=${lin} ang=${ang} pose=(${pose.x.toFixed(2)}, ${pose.y.toFixed(2)})`);
      return;
    }
    case 'EMERGENCY_STOP':
      halt(); estop = true; mode = 'EMERGENCY_STOP';
      console.log(`[robot] !!! EMERGENCY_STOP (${d.reason || '-'})`);
      return ack('EMERGENCY_STOP', 'STOPPED');
    case 'ESTOP_RESET':
      if (!estop) return ack('ESTOP_RESET', 'REJECTED');
      estop = false; mode = current ? 'INTERRUPTED' : 'IDLE'; // misi terjeda tetap butuh keputusan lanjut/batal
      return ack('ESTOP_RESET', 'RESET');
    case 'MAPPING_START':
      if (d.status !== true || estop || mode !== 'IDLE') return ack('MAPPING_START', 'REJECTED');
      mode = 'MAPPING'; flags = []; ack('MAPPING_START', 'STARTED');
      return out('MAPPING_STATUS', { mode: 'MAPPING', status: 'RUNNING' });
    case 'MAPPING_FLAG': {
      const label = d.goal_name || d.label;
      if (d.status !== true || mode !== 'MAPPING' || !label) return ack('MAPPING_FLAG', 'REJECTED');
      flags.push({ id: flags.length + 1, label, x: +pose.x.toFixed(3), y: +pose.y.toFixed(3), yaw: +pose.yaw.toFixed(3) });
      return ack('MAPPING_FLAG', 'FLAGGED');
    }
    case 'MAPPING_STOP':
      if (d.status !== false || mode !== 'MAPPING') return ack('MAPPING_STOP', 'REJECTED');
      mode = 'IDLE'; ack('MAPPING_STOP', 'STOPPED');
      return out('MAPPING_STATUS', { mode: 'IDLE', status: 'STOPPED' });
    case 'MAPPING_SAVE':
      if (d.status !== true || !d.map_name) return ack('MAPPING_SAVE', 'REJECTED');
      ack('MAPPING_SAVE', 'SAVED');
      return void uploadMap(d.map_name, d.category || 'NEVO', d.category_type || 'ROOM');
    case 'MAP_DATA':
      if (!Number.isInteger(d.map_id) || d.format !== 'zip' || d.encoding !== 'base64' || !d.payload) {
        return out('ERROR', { error_code: 'MAP_FORMAT_ERROR', error_message: 'MAP_DATA tidak valid', severity: 'MEDIUM' });
      }
      maps.add(d.map_id);
      console.log(`[robot] MAP_DATA map_id=${d.map_id} zip ${Buffer.from(d.payload, 'base64').length} byte`);
      return ack('MAP_DATA', 'RECEIVED');
    case 'MAP_SELECTED':
      if (!maps.has(d.map_id)) return ack('MAP_SELECTED', 'PENDING_MAP_DATA');
      ack('MAP_SELECTED', 'LOADING');
      setTimeout(() => ack('MAP_SELECTED', 'SUCCESS'), 1500);
      return;
    default: return;
  }
});
setInterval(() => { if (ws.readyState === WebSocket.OPEN) out('POSITION', { ...pose, mode }); }, 2000);
ws.on('close', () => { console.log('[robot] koneksi ditutup'); process.exit(0); });
ws.on('error', (e) => { console.error('[robot] error:', e.message); process.exit(1); });
