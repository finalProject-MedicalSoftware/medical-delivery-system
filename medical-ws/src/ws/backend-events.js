const config = require('../config/env');
const logger = require('../utils/logger');
const { BACKEND_EVENT_CODES } = require('../core/robot-frames');

/**
 * Teruskan uplink robot yang relevan untuk status misi (GOAL_COMPLETE, ACK, ERROR, ...)
 * ke backend (POST /internal/robot-events). Best-effort: gagal hanya dicatat,
 * tidak pernah memblokir relay ke UI/Kafka.
 */
function forward(frame) {
  if (frame && BACKEND_EVENT_CODES.has(frame.code)) send(frame);
}

function send(frame) {
  if (!config.BACKEND_EVENTS_URL || !config.INTERNAL_PUBLISH_SECRET) return;
  fetch(config.BACKEND_EVENTS_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-Internal-Secret': config.INTERNAL_PUBLISH_SECRET },
    body: JSON.stringify(frame),
    signal: AbortSignal.timeout(3000),
  }).then((res) => {
    if (!res.ok) logger.warn('[BackendEvents] ditolak backend:', res.status, frame.code);
  }).catch((err) => logger.warn('[BackendEvents] gagal kirim:', frame.code, err.message));
}

/**
 * Simpan laporan HMI dan tunggu jawabannya. `null` = belum pasti tersimpan (tablet mengirim ulang);
 * objek = jawaban backend {stored, reason}, termasuk penolakan tetap yang tidak perlu diulang.
 */
async function store(frame) {
  if (!config.BACKEND_EVENTS_URL || !config.INTERNAL_PUBLISH_SECRET) return null;
  try {
    const res = await fetch(config.BACKEND_EVENTS_URL, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Internal-Secret': config.INTERNAL_PUBLISH_SECRET },
      body: JSON.stringify(frame),
      signal: AbortSignal.timeout(5000),
    });
    if (!res.ok) { logger.warn('[BackendEvents] laporan HMI belum tersimpan:', res.status); return null; }
    const body = await res.json();
    return typeof body.stored === 'boolean' ? body : null; // backend lama: belum mengenal HMI_REPORT
  } catch (err) {
    logger.warn('[BackendEvents] laporan HMI belum tersimpan:', err.message);
    return null;
  }
}

/** Sinyal panggilan suara dari tablet; true = diterima backend. Isi SDP tidak pernah dicatat di log. */
async function call(frame) {
  if (!config.BACKEND_EVENTS_URL || !config.INTERNAL_PUBLISH_SECRET) return false;
  try {
    const res = await fetch(config.BACKEND_EVENTS_URL, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Internal-Secret': config.INTERNAL_PUBLISH_SECRET },
      body: JSON.stringify(frame),
      signal: AbortSignal.timeout(3000),
    });
    if (!res.ok) logger.warn('[BackendEvents] panggilan suara ditolak backend:', res.status, frame.code);
    return res.ok;
  } catch (err) {
    logger.warn('[BackendEvents] panggilan suara gagal:', frame.code, err.message);
    return false;
  }
}

function stopRequested(robotId, commandId, requestedAt) {
  send({ code: 'GATEWAY_STOP_REQUESTED', data: { robotId, commandId, requestedAt } });
}

module.exports = { forward, store, call, stopRequested };
