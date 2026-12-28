/**
 * Keadaan pelayanan di samping pasien per robot, supaya tablet yang mati atau termuat ulang bisa melanjutkan.
 * BRIEF dan ROUTE hanya dikirim sekali oleh backend; tanpa catatan ini tablet yang baru menyala kosong
 * sementara robot tetap menunggu di bed. Hanya di memori: hilang saat gateway dimulai ulang.
 *
 * Aturan aman: robot melepas antrean pada PICKUP_CONFIRM apa pun selama PAUSED, jadi fase yang salah bisa
 * membuat robot pergi saat obat sedang diambil. Fase yang tidak pasti dikirim sebagai `held`: tablet menampilkan
 * "Menunggu perawat" tanpa data obat dan robot hanya dilepas oleh perawat.
 */
const HELD_AFTER_MS = 30 * 60_000;
const FORGET_AFTER_MS = 6 * 60 * 60_000;

class BedsideTracker {
  constructor(now = Date.now) {
    this.now = now;
    this.stops = new Map(); // robotId -> { missionId, sequence, rotateSequence, phase, skipped, brief, at }
    this.goals = new Map(); // robotId -> nomor goal yang terakhir selesai dan belum dilepas
    this.routes = new Map(); // robotId -> { stops, last, moving, at }
  }

  /** BRIEF baru dari backend. BRIEF misi yang sama tidak memundurkan fase. */
  brief(robotId, data) {
    const missionId = typeof data.missionId === 'string' ? data.missionId : null;
    const prev = this.stops.get(robotId);
    if (prev && missionId && prev.missionId === missionId) { prev.brief = data; return; }
    const rotate = Number.isInteger(data.rotateSequence) ? data.rotateSequence : null;
    const expected = rotate === null ? data.sequence : rotate - 1;
    this.stops.set(robotId, {
      missionId, sequence: data.sequence, rotateSequence: rotate, brief: data, skipped: false,
      phase: this.goals.get(robotId) === expected ? 'ARRIVED' : 'UNKNOWN', at: this.now()
    });
    const route = this.routes.get(robotId);
    if (route) { route.last = data.sequence; route.moving = false; }
  }

  route(robotId, stops) {
    const prev = this.routes.get(robotId);
    this.routes.set(robotId, { stops, last: prev ? prev.last : 0, moving: prev ? prev.moving : true, at: this.now() });
  }

  /** Uplink robot. Mengembalikan true bila robot masih di bed yang sama (mis. baru selesai berputar). */
  uplink(robotId, code, d) {
    if (!d || typeof d !== 'object') return false;
    if (code === 'GOAL_COMPLETE' && Number.isInteger(d.sequence)) {
      const s = this.stops.get(robotId);
      if (s && s.rotateSequence !== null && d.sequence === s.rotateSequence) {
        this.goals.set(robotId, d.sequence);
        s.phase = 'WAITING_PICKUP'; s.at = this.now();
        return true;
      }
      this.stops.delete(robotId);
      const route = this.routes.get(robotId);
      if (route) route.moving = false;
      if (d.sequence >= 1) this.goals.set(robotId, d.sequence);
      else this.clear(robotId); // sampai di homebase
      return false;
    }
    // Antrean robot diganti, dipulangkan, atau robot menyala ulang: catatan lama tidak berlaku lagi.
    const reset = (code === 'ACK' && ((d.command_id === 'OP' && d.status === 'ENQUEUED') ||
        (d.command_id === 'INTERRUPT_CONFIRM' && d.status === 'RETURNING_HOME'))) ||
      (code === 'INIT' && d.status === 'INITIALIZING');
    if (reset) this.clear(robotId);
    return false;
  }

  /** PICKUP_CONFIRM yang benar-benar terkirim ke robot. true = robot hanya berputar di bed yang sama. */
  confirmed(robotId, d) {
    const s = this.stops.get(robotId);
    this.goals.delete(robotId);
    if (!s) return false;
    if (s.rotateSequence !== null && d && d.sequence === s.rotateSequence - 1) {
      s.phase = 'ROTATING'; s.at = this.now();
      if (d.method === 'SKIP_ADVANCE') this.skipped(robotId, s.missionId);
      return true;
    }
    this.stops.delete(robotId);
    const route = this.routes.get(robotId);
    if (route) { route.moving = true; route.at = this.now(); }
    return false;
  }

  /** Penjelasan selesai pada robot yang tidak berputar: obat langsung siap diambil. */
  presentDone(robotId) {
    const s = this.stops.get(robotId);
    if (s && s.rotateSequence === null && s.phase === 'ARRIVED') { s.phase = 'WAITING_PICKUP'; s.at = this.now(); }
  }

  /** Pasien dilewati: sesudah tablet menyala ulang, letak obatnya tidak boleh ditampilkan lagi. */
  skipped(robotId, missionId) {
    const s = this.stops.get(robotId);
    if (s && s.missionId === missionId) { s.skipped = true; s.brief = null; }
  }

  /** Robot terbukti berhenti di bed (bukan berputar, berjalan, atau keadaan tidak pasti). */
  atBed(robotId) {
    const s = this.stops.get(robotId);
    return !!s && (s.phase === 'ARRIVED' || s.phase === 'WAITING_PICKUP') && this.now() - s.at <= HELD_AFTER_MS;
  }

  clear(robotId) { this.stops.delete(robotId); this.goals.delete(robotId); this.routes.delete(robotId); }

  /** Data obat tidak disimpan lebih lama dari yang diperlukan. Dipanggil berkala. */
  sweep() {
    const now = this.now();
    for (const [id, s] of this.stops) {
      if (now - s.at > FORGET_AFTER_MS) this.stops.delete(id);
      else if (now - s.at > HELD_AFTER_MS) s.brief = null;
    }
    for (const [id, r] of this.routes) if (now - r.at > FORGET_AFTER_MS) this.routes.delete(id);
  }

  /** Frame untuk tablet terpasang yang baru tersambung. */
  frames() {
    this.sweep();
    const out = [];
    for (const [robotId, s] of this.stops) {
      const held = !s.brief || s.skipped || s.phase === 'UNKNOWN';
      out.push({ code: 'HMI_RESUME', data: {
        robot_id: robotId, missionId: s.missionId, sequence: s.sequence, rotateSequence: s.rotateSequence,
        phase: s.phase, held, skipped: s.skipped, brief: held ? null : s.brief
      } });
    }
    for (const [robotId, r] of this.routes) {
      const left = r.moving && !this.stops.has(robotId) && this.now() - r.at <= HELD_AFTER_MS && r.stops.some((x) => x.sequence > r.last);
      if (left) out.push({ code: 'HMI_RESUME', data: { robot_id: robotId, phase: 'MOVING', sequence: r.last } });
      out.push({ code: 'ROUTE', data: { robot_id: robotId, stops: r.stops } });
    }
    return out;
  }
}

module.exports = { BedsideTracker, HELD_AFTER_MS };
