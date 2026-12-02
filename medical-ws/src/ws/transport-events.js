const config = require('../config/env');

// Internal authentication proves the gateway caller, never the physical robot.
async function recordSent(envelope, delivery) {
  const data = envelope?.data;
  if (!delivery?.accepted || !data?.commandId || !data?.robotId ||
      !config.REGISTRY_BACKEND_URL || !config.INTERNAL_PUBLISH_SECRET) return false;
  const base = new URL(config.REGISTRY_BACKEND_URL);
  if (!['http:', 'https:'].includes(base.protocol)) return false;
  const url = new URL('/internal/robot-command-events', base);
  const event = {
    eventId: envelope.eventId,
    commandId: data.commandId,
    robotId: data.robotId,
    eventType: 'GATEWAY_SENT_UNCONFIRMED',
    status: 'SENT_UNCONFIRMED',
    provenance: 'GATEWAY',
    sessionEpoch: delivery.sessionEpoch ?? null,
    occurredAt: new Date().toISOString()
  };
  const response = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-Internal-Secret': config.INTERNAL_PUBLISH_SECRET },
    body: JSON.stringify(event),
    signal: AbortSignal.timeout(2000)
  });
  return response.ok;
}

module.exports = { recordSent };
