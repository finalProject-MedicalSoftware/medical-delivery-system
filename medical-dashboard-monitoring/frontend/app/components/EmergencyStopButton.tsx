'use client';

/**
 * Tombol EMERGENCY STOP global (header, semua halaman). Pola TIFA: satu klik, tanpa konfirmasi.
 * Target: semua robot online di roster relay (fallback: robot terpilih).
 * Gateway mengirim EMERGENCY_STOP + TELEOP nol + INTERRUPT. Pengiriman ≠ bukti robot berhenti:
 * orang di lokasi tetap wajib mengawasi.
 */
import { useState } from 'react';
import { OctagonX } from 'lucide-react';
import { csrfHeaders } from '../lib/csrf';

export default function EmergencyStopButton({ robotId }: { robotId: string }) {
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState('');

  const send = async (id: string) => {
    const res = await fetch('/api/ws/command', {
      method: 'POST',
      headers: { 'content-type': 'application/json', ...csrfHeaders() },
      body: JSON.stringify({ code: 'EMERGENCY_STOP', data: { robot_id: id } }),
    }).catch(() => null);
    return !!res && res.ok;
  };

  const onClick = async () => {
    setBusy(true);
    setNote('');
    try {
      // Semua robot online di gateway; robot terpilih hanya dipakai bila roster tidak terbaca (bisa jadi ID simulasi).
      const roster = await fetch('/api/ws/command', { cache: 'no-store' }).then((r) => (r.ok ? r.json() : { robots: [] })).catch(() => ({ robots: [] }));
      const online: string[] = (Array.isArray(roster.robots) ? roster.robots : []).map((r: { robot_id?: string }) => r.robot_id).filter(Boolean);
      const targets = online.length ? Array.from(new Set(online)) : (robotId ? [robotId] : []);
      if (!targets.length) { setNote('Tidak ada robot online'); return; }
      const results = await Promise.all(targets.map(send));
      const ok = results.filter(Boolean).length;
      setNote(ok === targets.length ? `STOP terkirim ke ${targets.join(', ')} · pastikan robot benar-benar diam` : `STOP gagal ke ${targets.length - ok} robot · hentikan manual!`);
    } finally {
      setBusy(false);
      setTimeout(() => setNote(''), 8000);
    }
  };

  return (
    <div className="flex items-center gap-2 min-w-0">
      {note && <span role="status" className="hidden md:block text-xs font-semibold text-error truncate max-w-[22rem]">{note}</span>}
      <button
        type="button"
        onClick={onClick}
        disabled={busy}
        className="btn-danger inline-flex items-center gap-1.5 text-xs font-bold px-3 min-h-10 rounded-xl"
        aria-label="Emergency stop semua robot online"
        title="Hentikan semua robot online"
      >
        <OctagonX size={16} /> STOP
      </button>
    </div>
  );
}
