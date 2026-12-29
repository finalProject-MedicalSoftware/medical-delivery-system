// Run against the real router with in-memory transport fixtures; no registry or robot authentication is forged.
const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const { mkdtempSync, rmSync, rmdirSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const testDirectory = mkdtempSync(join(tmpdir(), 'nevo-capstone-stop-'));
process.env.DEVICES_FILE = join(testDirectory, 'devices.json');
process.env.ALLOW_ROBOT_MOTION = 'false';
process.env.KAFKA_ENABLED = 'false';
process.env.WS_AUTH_TOKEN = 'capstone-transport-test';
process.env.BACKEND_EVENTS_URL = 'http://127.0.0.1:1/not-used';
process.env.INTERNAL_PUBLISH_SECRET = '';
const sessionManager = require('../src/ws/session-manager');
const { handleIncoming } = require('../src/ws/router');

function socket() {
  const frames = [];
  return {
    OPEN: 1, readyState: 1, bufferedAmount: 0, frames,
    send(payload) { frames.push(JSON.parse(payload)); },
    terminate() { this.readyState = 3; },
  };
}

const receive = (socket, code, data) => handleIncoming(socket, JSON.stringify({ code, data }));
const outcome = (socket, commandId) => socket.frames.find(frame =>
  frame.code === 'STOP_DELIVERY' && frame.data.command_id === commandId)?.data;

(async () => {
  const ui = socket();
  const anonymous = socket();
  const robot = socket();
  for (const peer of [ui, anonymous, robot]) sessionManager.attach(peer);
  await receive(ui, 'SI', { type: 'UI', ui_id: 'dashboard-capstone', token: process.env.WS_AUTH_TOKEN });
  assert.ok(ui.frames.some(frame => frame.code === 'ACK_SOFT'));

  const robotId = 'CAPSTONE-SOCKET';
  const offline = randomUUID();
  await receive(anonymous, 'EMERGENCY_STOP', { robot_id: robotId, command_id: offline });
  assert.equal(anonymous.frames.at(-1).data.error, 'NO_SESSION');
  await receive(ui, 'EMERGENCY_STOP', { robot_id: robotId, command_id: offline });
  assert.equal(outcome(ui, offline).outcome, 'NOT_SENT');

  // Attach a socket directly to exercise bounded sending. Its identity remains unauthenticated.
  assert.equal(sessionManager.attachRobot(robot, robotId).success, true);
  assert.equal(sessionManager.get(robot).identity.authenticated, false);
  await receive(ui, 'TELEOP', { robot_id: robotId, linear: 0.5, angular: 0 });
  assert.equal(ui.frames.at(-1).data.error, 'DEVICE_AUTH_UNAVAILABLE');
  assert.equal(robot.frames.length, 0);

  const stop = randomUUID();
  await receive(ui, 'EMERGENCY_STOP', { robot_id: robotId, command_id: stop });
  assert.equal(outcome(ui, stop).outcome, 'SENT_UNCONFIRMED');
  assert.deepEqual(robot.frames.map(frame => frame.code), ['EMERGENCY_STOP', 'TELEOP', 'INTERRUPT']);
  assert.ok(robot.frames.every(frame => frame.data.command_id === stop));
  assert.deepEqual(robot.frames[1].data.linear, { x: 0, y: 0, z: 0 });
  assert.deepEqual(robot.frames[1].data.angular, { x: 0, y: 0, z: 0 });

  robot.send = () => { throw new Error('disconnected during transport'); };
  const failed = randomUUID();
  await receive(ui, 'EMERGENCY_STOP', { robot_id: robotId, command_id: failed });
  assert.equal(outcome(ui, failed).outcome, 'UNKNOWN');
  console.log('capstone-stop-check: auth, disabled motion, offline, targeted zero fallback, send failure, unconfirmed Stop PASS');
})().catch(error => {
  console.error(error);
  process.exitCode = 1;
}).finally(() => {
  rmSync(join(testDirectory, 'estop.json'), { force: true });
  rmSync(join(testDirectory, `estop.json.${process.pid}.tmp`), { force: true });
  rmdirSync(testDirectory);
});
