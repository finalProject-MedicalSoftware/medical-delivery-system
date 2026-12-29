const config = require('../config/env');

const limits = {
  handshake: [config.WS_RATE_HANDSHAKE_PER_MIN, 60000],
  telemetry: [config.WS_RATE_TELEMETRY_PER_SEC, 1000],
  command: [config.WS_RATE_COMMAND_PER_SEC, 1000],
  stop: [config.WS_RATE_STOP_PER_SEC, 1000],
  invalid: [config.WS_RATE_INVALID_PER_SEC, 1000]
};

function allowFrame(session, category, now = Date.now()) {
  if (!session || !limits[category]) return false;
  const [limit, period] = limits[category];
  if (!Number.isSafeInteger(limit) || limit < 1) return false;
  session.rateBuckets ||= Object.create(null);
  let bucket = session.rateBuckets[category];
  if (!bucket || now - bucket.started >= period) {
    bucket = { started: now, count: 0 };
    session.rateBuckets[category] = bucket;
  }
  if (bucket.count >= limit) return false;
  bucket.count += 1;
  return true;
}

// A slow socket is closed so its peer must resync; no claimed SENT command is queued here.
function sendBounded(socket, payload) {
  if (!socket || socket.readyState !== socket.OPEN) return false;
  const limit = config.WS_MAX_BUFFERED_BYTES;
  if (!Number.isSafeInteger(limit) || limit < 1 || socket.bufferedAmount > limit) {
    socket.terminate();
    return false;
  }
  const raw = JSON.stringify(payload);
  if (Buffer.byteLength(raw) > limit - socket.bufferedAmount) {
    socket.terminate();
    return false;
  }
  try {
    socket.send(raw);
    return true;
  } catch {
    return false;
  }
}

module.exports = { allowFrame, sendBounded };
