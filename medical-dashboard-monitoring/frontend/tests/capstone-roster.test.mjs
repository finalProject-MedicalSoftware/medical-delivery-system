import assert from 'node:assert/strict';
import { test } from 'node:test';
import { rosterFreshness } from '../app/lib/robot-roster.ts';

const now = Date.parse('2026-12-22T00:00:00Z');
const timestamp = seconds => new Date(now + seconds * 1000).toISOString();
const ttl = 45_000;

test('presence keeps an idle connection alive without refreshing battery or pose', () => {
  assert.deepEqual(rosterFreshness({
    lastSeen: now - 1000, online: true, batteryAt: timestamp(-46),
    position: { gatewayReceivedAt: timestamp(-2) },
  }, now, ttl), { session: true, battery: false, position: true });
});

test('offline and expired presence never expose live telemetry', () => {
  const telemetry = { batteryAt: timestamp(-1), position: { gatewayReceivedAt: timestamp(-1) } };
  for (const connection of [{ lastSeen: now, online: false }, { lastSeen: now - ttl, online: true }]) {
    assert.deepEqual(rosterFreshness({ ...telemetry, ...connection }, now, ttl),
      { session: false, battery: false, position: false });
  }
});

test('missing and future timestamps do not become live after reconnect', () => {
  assert.deepEqual(rosterFreshness({
    lastSeen: now, online: true, position: { gatewayReceivedAt: timestamp(60) },
  }, now, ttl), { session: true, battery: false, position: false });
});
