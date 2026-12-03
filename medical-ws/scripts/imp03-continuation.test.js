const assert = require('node:assert/strict');
const { test } = require('node:test');
const Module = require('node:module');
const load = Module._load;
// Gateway runtime packages are not installed in this workspace. Offline tests stub only
// dependency constructors; router/session/traffic code below is the actual source.
Module._load = function (name, parent, main) {
  if (name === 'dotenv') return { config() {} };
  if (name === 'uuid') return { v4: () => 'test-message-id' };
  if (name === 'kafkajs') return {
    Kafka: class { producer() { return {}; } },
    Partitioners: { DefaultPartitioner: () => {} }, logLevel: { DEBUG: 1, NOTHING: 0 }
  };
  return load.call(this, name, parent, main);
};
const { allowFrame, sendBounded } = require('../src/ws/traffic-control');
const sessionManager = require('../src/ws/session-manager');
const router = require('../src/ws/router');
const registry = require('../src/ws/registry-client');
const transportEvents = require('../src/ws/transport-events');
Module._load = load;

function socket() {
  return { OPEN: 1, readyState: 1, bufferedAmount: 0, sent: [],
    send(raw) { this.sent.push(JSON.parse(raw)); }, terminate() { this.readyState = 3; } };
}

test('per-session categories are bounded independently and reset by window', () => {
  const s = {};
  assert.equal(allowFrame(s, 'telemetry', 1000), true);
  assert.equal(allowFrame(s, 'command', 1000), true);
  assert.equal(allowFrame(s, 'stop', 1000), true);
  for (let i = 1; i < 200; i++) assert.equal(allowFrame(s, 'telemetry', 1000), true);
  assert.equal(allowFrame(s, 'telemetry', 1000), false);
  assert.equal(allowFrame(s, 'command', 1000), true);
  assert.equal(allowFrame(s, 'stop', 1000), true);
  assert.equal(allowFrame(s, 'telemetry', 2000), true);
  for (let i = 0; i < 12; i++) assert.equal(allowFrame(s, 'handshake', 3000), true);
  assert.equal(allowFrame(s, 'handshake', 3000), false);
  assert.equal(allowFrame(s, 'handshake', 63000), true);
});

test('slow socket is closed before a command could be reported sent', () => {
  const s = socket();
  s.bufferedAmount = 33554433;
  assert.equal(sendBounded(s, { code: 'TELEOP', data: { linear: 0, angular: 0 } }), false);
  assert.equal(s.readyState, 3);
  assert.equal(s.sent.length, 0);
});

test('ordinary command flood cannot consume the separate targeted Stop allowance', async () => {
  const originalLookup = registry.lookup;
  registry.lookup = async () => ({ ok: true });
  const ui = socket();
  const robot = socket();
  sessionManager.attach(ui);
  sessionManager.attach(robot);
  sessionManager.attachUI(ui, 'UI-RATE');
  sessionManager.attachRobot(robot, 'NEVO-RATE');
  try {
    for (let i = 0; i < 31; i++) {
      await router.handleIncoming(ui, Buffer.from(JSON.stringify({
        code: 'MOVE', data: { robot_id: 'NEVO-RATE' }
      })));
    }
    assert.equal(ui.sent.at(-1).code, 'RATE_LIMITED');
    await router.handleIncoming(ui, Buffer.from(JSON.stringify({
      code: 'TELEOP', data: { robot_id: 'NEVO-RATE', linear: 0, angular: 0 }
    })));
    assert.equal(robot.sent.at(-1).code, 'TELEOP');
    assert.equal(ui.sent.at(-1).data.outcome, 'SENT_UNCONFIRMED');
  } finally {
    registry.lookup = originalLookup;
    sessionManager.detach(ui);
    sessionManager.detach(robot);
  }
});

test('gateway epoch and receive sequence are distinct from untrusted source time', async () => {
  const originalLookup = registry.lookup;
  registry.lookup = async () => ({ ok: true });
  const robot = socket();
  const ui = socket();
  sessionManager.attach(robot);
  sessionManager.attach(ui);
  sessionManager.attachRobot(robot, 'NEVO-TEST');
  sessionManager.attachUI(ui, 'UI-TEST');
  try {
    await router.handleIncoming(robot, Buffer.from(JSON.stringify({ code: 'POSITION', data: { timestamp: '2020-01-01T00:00:00Z', x: 1 } })));
    await router.handleIncoming(robot, Buffer.from(JSON.stringify({ code: 'POSITION', data: { x: 2 } })));
    assert.equal(ui.sent.length, 2);
    const first = ui.sent[0].data;
    const second = ui.sent[1].data;
    assert.equal(first.sourceTimestamp, '2020-01-01T00:00:00Z');
    assert.equal(first.timestamp, first.gatewayReceivedAt);
    assert.equal(first.gatewayReceiveSequence, 1);
    assert.equal(second.gatewayReceiveSequence, 2);
    assert.equal(second.sourceTimestamp, null);
    assert.equal(first.sessionEpoch, second.sessionEpoch);
    assert.equal(first.device_authenticated, false);
    robot.readyState = 3;
    router.handleDisconnect(robot);
    assert.equal(ui.sent.at(-1).data.status, 'OFFLINE');
    sessionManager.detach(robot);
    const newer = socket();
    sessionManager.attach(newer);
    sessionManager.attachRobot(newer, 'NEVO-TEST');
    await router.handleIncoming(newer, Buffer.from(JSON.stringify({ code: 'POSITION', data: { x: 3 } })));
    assert.ok(ui.sent.at(-1).data.sessionEpoch > first.sessionEpoch);
    const before = ui.sent.length;
    await router.handleIncoming(robot, Buffer.from(JSON.stringify({ code: 'POSITION', data: { x: 4 } })));
    assert.equal(ui.sent.length, before);
    sessionManager.detach(newer);
  } finally {
    registry.lookup = originalLookup;
    sessionManager.detach(robot);
    sessionManager.detach(ui);
  }
});

test('gateway event sender labels only unconfirmed transport and never retries command', async () => {
  const oldFetch = global.fetch;
  const oldUrl = require('../src/config/env').REGISTRY_BACKEND_URL;
  const oldSecret = require('../src/config/env').INTERNAL_PUBLISH_SECRET;
  const config = require('../src/config/env');
  config.REGISTRY_BACKEND_URL = 'http://127.0.0.1:1';
  config.INTERNAL_PUBLISH_SECRET = 'test-only';
  let calls = 0;
  global.fetch = async (_url, options) => {
    calls++;
    const body = JSON.parse(options.body);
    assert.equal(body.eventType, 'GATEWAY_SENT_UNCONFIRMED');
    assert.equal(body.status, 'SENT_UNCONFIRMED');
    assert.equal(body.provenance, 'GATEWAY');
    assert.equal(body.commandId, 'c1');
    return { ok: true };
  };
  try {
    assert.equal(await transportEvents.recordSent({ eventId: 'e1', data: { commandId: 'c1', robotId: 'NEVO-TEST' } },
      { accepted: true, sessionEpoch: 3 }), true);
    assert.equal(calls, 1);
    assert.equal(await transportEvents.recordSent({ eventId: 'e1', data: { commandId: 'c1', robotId: 'NEVO-TEST' } },
      { accepted: false }), false);
    assert.equal(calls, 1);
  } finally {
    global.fetch = oldFetch;
    config.REGISTRY_BACKEND_URL = oldUrl;
    config.INTERNAL_PUBLISH_SECRET = oldSecret;
  }
});
