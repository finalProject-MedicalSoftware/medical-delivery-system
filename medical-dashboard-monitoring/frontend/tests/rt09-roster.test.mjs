import assert from 'node:assert/strict';
import test from 'node:test';
import { countOnlineRobots } from '../app/lib/robot-roster.ts';

test('disconnected roster never contributes to online count', () => {
  assert.equal(countOnlineRobots(false, [{ status: 'ONLINE' }, { status: 'READY' }]), 0);
});

test('UNKNOWN and OFFLINE are not counted as online', () => {
  assert.equal(countOnlineRobots(true, [{ status: 'UNKNOWN' }, { status: 'OFFLINE' }, { status: 'ERROR' }]), 0);
});

test('fresh explicitly online status is counted only with a trusted relay', () => {
  assert.equal(countOnlineRobots(true, [{ status: 'ONLINE' }, { status: 'IDLE' }]), 2);
  assert.equal(countOnlineRobots(false, [{ status: 'ONLINE' }, { status: 'IDLE' }]), 0);
});
