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
import { useLanguage } from './LanguageProvider';

type StopResult = { kind: 'empty' } | { kind: 'sent'; robots: string[] } | { kind: 'failed'; count: number };

export default function EmergencyStopButton({ robotId }: { robotId: string }) {
  const [busy, setBusy] = useState(false);
  const { language } = useLanguage();
  const isId = language === 'id';
  const [result, setResult] = useState<StopResult | null>(null);
  let note = '';
  if (result?.kind === 'empty') note = isId ? 'Tidak ada robot online' : 'No robots online';
  if (result?.kind === 'sent') note = isId
    ? `STOP terkirim ke ${result.robots.join(', ')} · pastikan robot benar-benar diam`
    : `STOP sent to ${result.robots.join(', ')} · verify that the robots have stopped`;
  if (result?.kind === 'failed') note = isId
    ? `STOP gagal ke ${result.count} robot · hentikan manual!`
    : `STOP failed for ${result.count} robot(s) · stop them manually!`;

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
    setResult(null);
    try {
      // Semua robot online di gateway; robot terpilih hanya dipakai bila roster tidak terbaca (bisa jadi ID simulasi).
      const roster = await fetch('/api/ws/command', { cache: 'no-store' }).then((r) => (r.ok ? r.json() : { robots: [] })).catch(() => ({ robots: [] }));
      const online: string[] = (Array.isArray(roster.robots) ? roster.robots : []).map((r: { robot_id?: string }) => r.robot_id).filter(Boolean);
      const targets = online.length ? Array.from(new Set(online)) : (robotId ? [robotId] : []);
      if (!targets.length) { setResult({ kind: 'empty' }); return; }
      const results = await Promise.all(targets.map(send));
      const ok = results.filter(Boolean).length;
      setResult(ok === targets.length ? { kind: 'sent', robots: targets } : { kind: 'failed', count: targets.length - ok });
    } finally {
      setBusy(false);
      setTimeout(() => setResult(null), 8000);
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
        aria-label={isId ? 'Hentikan darurat semua robot online' : 'Emergency stop for all online robots'}
        title={isId ? 'Hentikan semua robot online' : 'Stop all online robots'}
      >
        <OctagonX size={16} /> STOP
      </button>
    </div>
  );
}
