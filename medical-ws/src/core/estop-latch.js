/**
 * Kunci henti darurat per robot (kontrak docs/api-contracts/robot-ws-tifa.md §5c).
 *
 * Robot belum punya handler EMERGENCY_STOP, jadi gateway yang mengingat bahwa robot sedang dihentikan dan menolak
 * semua perintah gerak sampai ESTOP_RESET. Disimpan ke berkas agar restart gateway tidak melepas kunci.
 * Batas: hanya berlaku untuk perintah lewat gateway, bukan pengganti E-stop fisik.
 */
const fs = require('fs');
const path = require('path');
const logger = require('../utils/logger');

const ROBOT_ID_RE = /^[A-Za-z0-9._-]{1,64}$/;

class EstopLatch {
  constructor(file) {
    this.file = file;
    this.latched = new Map(); // robotId -> { reason, by, at }
    this.unreadable = false; // berkas rusak: anggap semua robot terkunci (fail-closed) sampai dilepas satu per satu
    this.released = new Set();
    try {
      const raw = JSON.parse(fs.readFileSync(file, 'utf8'));
      this.latched = new Map(Object.entries((raw && raw.latched) || {}));
    } catch (err) {
      if (err.code !== 'ENOENT') {
        this.unreadable = true;
        logger.error('[EstopLatch] berkas tidak terbaca, semua robot dianggap terkunci:', err.message);
      }
    }
  }

  has(robotId) {
    return this.latched.has(robotId) || (this.unreadable && !this.released.has(robotId));
  }

  /** Daftar robot yang terkunci (yang tercatat). */
  entries() { return Array.from(this.latched.entries()); }

  set(robotId, info) {
    if (!ROBOT_ID_RE.test(robotId)) return false;
    this.released.delete(robotId);
    this.latched.set(robotId, info);
    this.save();
    return true;
  }

  release(robotId) {
    const was = this.has(robotId);
    this.latched.delete(robotId);
    if (this.unreadable) this.released.add(robotId);
    this.save();
    return was;
  }

  /** Gagal menulis tidak boleh menggagalkan henti darurat: kunci di memori tetap berlaku. */
  save() {
    if (this.unreadable) return; // jangan menimpa berkas rusak: restart harus tetap fail-closed
    try {
      fs.mkdirSync(path.dirname(this.file), { recursive: true });
      const tmp = `${this.file}.${process.pid}.tmp`;
      fs.writeFileSync(tmp, JSON.stringify({ version: 1, latched: Object.fromEntries(this.latched) }, null, 1), { mode: 0o600 });
      fs.renameSync(tmp, this.file);
    } catch (err) {
      logger.error('[EstopLatch] gagal menyimpan (kunci di memori tetap aktif):', err.message);
    }
  }
}

module.exports = { EstopLatch };
