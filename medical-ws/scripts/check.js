/**
 * Self-check (run: node scripts/check.js) — tanpa Kafka/WS/socket.
 * Menguji logika murni: validasi channel, pencocokan envelope, dedupe.
 */
const assert = require('assert');
const {
  parseChannel, channelKey, parseChannels,
  envelopeMatchesChannel, envelopeMatchesAny, isValidEnvelope
} = require('../src/core/channels');
const Dedupe = require('../src/core/dedupe');

// -- parseChannel ---------------------------------------------------------
assert.deepStrictEqual(parseChannel('all'), { kind: 'all' });
assert.deepStrictEqual(parseChannel('ward:A'), { kind: 'ward', code: 'A' });
assert.deepStrictEqual(parseChannel('delivery:DELIV-20261018-0001'), { kind: 'delivery', code: 'DELIV-20261018-0001' });
assert.strictEqual(parseChannel('ward:'), null);
assert.strictEqual(parseChannel('rooms:A'), null);
assert.strictEqual(parseChannel(['all']), null);

// -- parseChannels (dedupe key + buang yang invalid) ----------------------
assert.deepStrictEqual(parseChannels(
  ['all', 'ward:A', 'ward:B', 'all', 'bogus', 'delivery:D1', 'ward:A']
), ['all', 'ward:A', 'ward:B', 'delivery:D1']);
assert.deepStrictEqual(parseChannels([]), []);
assert.deepStrictEqual(parseChannels(null), []);

// -- envelopeMatchesChannel ----------------------------------------------
const env = {
  v: 1, eventId: 'e1', idempotencyKey: 'ik1',
  type: 'DELIVERY_STATUS_CHANGED', occurredAt: '2026-10-22T00:00:00.000Z',
  requestCode: 'DELIV-0001', wardCode: 'A',
  data: { from: 'PENDING_INTEGRATION', to: 'IN_TRANSIT', statusLabel: '[MOCK] Transit' }
};
assert.ok(envelopeMatchesChannel(env, 'all'));
assert.ok(envelopeMatchesChannel(env, 'ward:A'));
assert.ok(!envelopeMatchesChannel(env, 'ward:B'));
assert.ok(envelopeMatchesChannel(env, 'delivery:DELIV-0001'));
assert.ok(!envelopeMatchesChannel(env, 'delivery:DELIV-0002'));
assert.ok(envelopeMatchesAny(env, parseChannels(['ward:A'])));
assert.ok(!envelopeMatchesAny(env, parseChannels(['ward:B'])));

// -- kanal robot (downlink, kontrak robot-command.md) ---------------------
const cmd = {
  v: 1, eventId: 'e2', type: 'ROBOT_COMMAND', occurredAt: '2026-10-27T00:00:00.000Z',
  requestCode: '', wardCode: 'A',
  data: { commandId: 'c1', robotId: 'NEVO-01', command: 'CMD_CANCEL_MISSION', issuedBy: 'budi', params: {} }
};
assert.deepStrictEqual(parseChannel('robot:NEVO-01'), { kind: 'robot', code: 'NEVO-01' });
assert.strictEqual(parseChannel('robot:'), null);
assert.ok(envelopeMatchesChannel(cmd, 'robot:NEVO-01'));
assert.ok(!envelopeMatchesChannel({ ...cmd, data: { ...cmd.data, robotId: 'NEVO-02' } }, 'robot:NEVO-01'));
assert.ok(!envelopeMatchesChannel({ ...cmd, type: 'MISSION_EVENT' }, 'robot:NEVO-01'));
assert.ok(isValidEnvelope(cmd)); // tipe downlink boleh requestCode/wardCode kosong
assert.ok(!isValidEnvelope({ ...cmd, requestCode: 5 })); // kode wajib string, bukan hanya ada
assert.ok(!isValidEnvelope({ ...env, requestCode: '' })); // tipe misi wajib non-blank
assert.deepStrictEqual(parseChannels(['robot:NEVO-01']), ['robot:NEVO-01']);

// -- isValidEnvelope ------------------------------------------------------
assert.ok(isValidEnvelope(env));
assert.ok(!isValidEnvelope({ ...env, v: 2 }));
assert.ok(!isValidEnvelope({ ...env, eventId: '' }));
assert.ok(!isValidEnvelope({ ...env, data: undefined }));
assert.ok(!isValidEnvelope(null));

// -- Dedupe ---------------------------------------------------------------
let now = 1_000_000;
const d = new Dedupe(15 * 60 * 1000);
assert.strictEqual(d.seen('a', now), false); // pertama
assert.strictEqual(d.seen('a', now + 1000), true); // duplikat
assert.strictEqual(d.seen('a', now + 14 * 60 * 1000), true); // masih di TTL
now = now + 16 * 60 * 1000;
assert.strictEqual(d.seen('a', now), false); // sudah > TTL, boleh lagi
assert.strictEqual(d.seen('b', now), false);

console.log('✅ scripts/check.js — semua check lolos (channel, envelope, dedupe)');

// -- HMI_REPORT (tablet -> gateway, tidak ke robot) ----------------------
{
  const { normalizeHmiReport } = require('../src/core/hmi-report');
  const good = {
    sequence: 1, arrivedAt: '2026-11-23T03:00:00.000Z', presentDoneAt: '2026-11-23T03:02:10.000Z',
    identity: { required: true, verified: true, method: 'camera', mismatches: 1 },
    allergyShown: true, replays: 2, notUnderstood: 0, doctorCalled: false,
    teachBack: { asked: true, correct: true }, scheduleQrShown: true,
    patientName: 'BOCOR'
  };
  const r = normalizeHmiReport(good);
  assert.ok(r.ok);
  assert.strictEqual(r.report.patientName, undefined, 'field di luar whitelist dibuang');
  assert.strictEqual(r.report.identity.method, 'camera');
  assert.ok(!normalizeHmiReport({ ...good, replays: -1 }).ok);
  assert.ok(!normalizeHmiReport({ ...good, identity: { ...good.identity, method: 'face' } }).ok);
  assert.ok(!normalizeHmiReport(null).ok);
  // field aditif: tablet lama tanpa missionId tetap diterima, nilai di luar daftar ditolak
  assert.strictEqual(r.report.missionId, null);
  assert.strictEqual(r.report.outcome, 'IN_PROGRESS');
  assert.ok(!normalizeHmiReport({ ...good, missionId: 'MRN-1' }).ok);
  assert.ok(!normalizeHmiReport({ ...good, outcome: 'RECEIVED' }).ok);
}

// -- pemulihan sesi tablet (BedsideTracker) -------------------------------
{
  const { BedsideTracker, HELD_AFTER_MS } = require('../src/core/bedside');
  let now = 0;
  const b = new BedsideTracker(() => now);
  const brief = { missionId: 'm1', sequence: 1, rotateSequence: 2, items: [{ name: 'Obat contoh' }] };
  const resume = () => b.frames().find((f) => f.code === 'HMI_RESUME')?.data;
  b.uplink('R', 'GOAL_COMPLETE', { sequence: 1 });
  b.brief('R', brief);
  assert.strictEqual(resume().phase, 'ARRIVED');
  assert.strictEqual(b.confirmed('R', { sequence: 1, method: 'ROTATE_ADVANCE' }), true, 'masih di bed yang sama');
  b.brief('R', brief);
  assert.strictEqual(resume().phase, 'ROTATING', 'BRIEF ulang tidak memundurkan fase');
  assert.strictEqual(b.atBed('R'), false, 'panggilan suara tidak dimulai saat robot berputar');
  assert.strictEqual(b.uplink('R', 'GOAL_COMPLETE', { sequence: 2 }), true);
  assert.strictEqual(resume().phase, 'WAITING_PICKUP');
  assert.strictEqual(b.atBed('R'), true);
  b.skipped('R', 'm1');
  assert.deepStrictEqual([resume().held, resume().brief], [true, null], 'pasien dilewati: obat tidak dikirim lagi');
  assert.strictEqual(b.confirmed('R', { sequence: 2 }), false);
  assert.strictEqual(resume(), undefined);
  b.brief('R', { ...brief, missionId: 'm2' }); // tanpa GOAL_COMPLETE yang cocok
  assert.strictEqual(resume().held, true, 'fase tidak pasti tidak boleh melepas robot sendiri');
  b.uplink('R', 'GOAL_COMPLETE', { sequence: 1 }); b.brief('R', { ...brief, missionId: 'm3' });
  now += HELD_AFTER_MS + 1;
  assert.strictEqual(resume().brief, null, 'data obat dibuang setelah batas waktu');
  b.uplink('R', 'ACK', { command_id: 'OP', status: 'ENQUEUED' });
  assert.strictEqual(b.frames().length, 0);
}
