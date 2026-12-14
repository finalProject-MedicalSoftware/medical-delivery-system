import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';
import ts from 'typescript';

test('relay clears stale roster on close/error and requires a fresh SI ACK', () => {
  let now = 1000;
  class FakeDate extends Date { static now() { return now; } }
  const sockets = [];
  const reconnects = new Map();
  let nextTimer = 1;
  class FakeWebSocket extends EventEmitter {
    static OPEN = 1;
    readyState = 0;
    sent = [];
    constructor() {
      super();
      sockets.push(this);
    }
    send(frame) { this.sent.push(JSON.parse(frame)); }
    close() { this.readyState = 3; this.emit('close', 1006); }
  }

  const source = readFileSync(new URL('../app/lib/ws-relay.ts', import.meta.url), 'utf8');
  const rosterSource = readFileSync(new URL('../app/lib/robot-roster.ts', import.meta.url), 'utf8');
  const rosterModule = { exports: {} };
  const rosterCompiled = ts.transpileModule(rosterSource, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  vm.runInNewContext(`(function(module, exports) { ${rosterCompiled}\n})`)(rosterModule, rosterModule.exports);
  const compiled = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022, esModuleInterop: true },
  }).outputText;
  const module = { exports: {} };
  const session = { identity: { uiId: 'test-ui' }, conn: { on: true } };
  const fakeRequire = (name) => {
    if (name === 'crypto') return { randomBytes: () => Buffer.from('a1b2c3', 'hex') };
    if (name === 'ws') return FakeWebSocket;
    if (name === './ws-config.server') return { wsBackendUrl: () => 'ws://unused.invalid', wsAuthToken: () => 'test-only' };
    if (name === './ws-session') return { getSession: () => session };
    if (name === './robot-roster') return rosterModule.exports;
    throw new Error(`Unexpected module: ${name}`);
  };
  const evaluate = vm.runInNewContext(`(function(require, module, exports, Buffer, setTimeout, clearTimeout, globalThis, console, process, Date) { ${compiled}\n})`);
  evaluate(fakeRequire, module, module.exports, Buffer,
    (fn) => { const id = nextTimer++; reconnects.set(id, fn); return id; },
    (id) => reconnects.delete(id), {}, { log() {}, warn() {}, error() {} },
    { env: { WS_TELEMETRY_TTL_MS: '10' } }, FakeDate);
  const relay = module.exports;
  const events = [];
  relay.addSubscriber('test', [{ kind: 'all' }], (frame) => events.push(JSON.parse(frame)));
  const first = sockets[0];
  first.readyState = FakeWebSocket.OPEN;
  first.emit('open');
  const ack = { code: 'ACK_SOFT', data: { ui_id: 'test-ui' } };
  const ready = { code: 'READY', data: { robot_id: 'NEVO-TEST', device_authenticated: true,
    status: 'ONLINE', sessionEpoch: 1, gatewayReceiveSequence: 1, gatewayReceivedAt: '2026-01-01T00:00:00Z' } };
  first.emit('message', Buffer.from(JSON.stringify(ready)));
  assert.equal(relay.rosterSnapshot().length, 0, 'pre-ACK frame must be ignored');
  first.emit('message', Buffer.from(JSON.stringify(ack)));
  first.emit('message', Buffer.from(JSON.stringify(ready)));
  assert.equal(relay.rosterSnapshot().length, 1);
  assert.equal(relay.rosterSnapshot()[0].status, 'ONLINE');
  assert.equal(relay.rosterSnapshot()[0].sourceTimestamp, null);
  const duplicate = { code: 'READY', data: { ...ready.data, status: 'OFFLINE' } };
  first.emit('message', Buffer.from(JSON.stringify(duplicate)));
  assert.equal(relay.rosterSnapshot()[0].status, 'ONLINE', 'duplicate sequence is ignored');
  const robotEvents = [];
  relay.addSubscriber('robot-filter', [{ kind: 'robot', code: 'NEVO-TEST' }], (frame) => robotEvents.push(JSON.parse(frame)));
  first.emit('message', Buffer.from(JSON.stringify({ type: 'ROBOT_COMMAND_RESULT', data: { robotId: 'NEVO-TEST' } })));
  first.emit('message', Buffer.from(JSON.stringify({ type: 'ROBOT_COMMAND_RESULT', data: { robot_id: 'NEVO-TEST' } })));
  assert.equal(robotEvents.length, 2, 'RT08 accepts both robotId spellings');
  now = 1010;
  assert.equal(relay.rosterSnapshot()[0].freshness, 'STALE');
  assert.equal(relay.rosterSnapshot()[0].status, 'UNKNOWN');
  first.emit('message', Buffer.from(JSON.stringify({ code: 'ERROR', data: { ...ready.data,
    gatewayReceiveSequence: 2, status: 'ONLINE' } })));
  assert.equal(relay.rosterSnapshot()[0].status, 'ERROR', 'robot ERROR cannot claim ONLINE');
  first.close();
  assert.equal(relay.rosterSnapshot().length, 0);
  assert.equal(relay.relayRegistered(), false);
  assert.equal(relay.sendDownlink({ code: 'TELEOP', data: { robot_id: 'NEVO-TEST', linear: 0, angular: 0 } }), false);
  assert.deepEqual(events.at(-1), { type: 'SSE_RELAY', connected: false, robots: [] });

  const reconnect = [...reconnects.values()][0];
  reconnects.clear();
  reconnect();
  const second = sockets[1];
  second.readyState = FakeWebSocket.OPEN;
  second.emit('open');
  assert.equal(relay.rosterSnapshot().length, 0, 'reconnect must not replay old roster');
  second.emit('message', Buffer.from(JSON.stringify(ack)));
  assert.equal(relay.rosterSnapshot().length, 0, 'ACK alone is not fresh telemetry');
  second.emit('message', Buffer.from(JSON.stringify({ ...ready, data: { ...ready.data, sessionEpoch: 2 } })));
  assert.equal(relay.rosterSnapshot().length, 1, 'fresh frame repopulates roster');
  second.emit('message', Buffer.from(JSON.stringify(ready)));
  assert.equal(relay.rosterSnapshot()[0].sessionEpoch, 2, 'old epoch is ignored');
  second.emit('error', new Error('synthetic disconnect'));
  assert.equal(relay.rosterSnapshot().length, 0);
  assert.equal(relay.relayRegistered(), false);
  assert.deepEqual(events.at(-1), { type: 'SSE_RELAY', connected: false, robots: [] });
  relay.resetRelay();
});
