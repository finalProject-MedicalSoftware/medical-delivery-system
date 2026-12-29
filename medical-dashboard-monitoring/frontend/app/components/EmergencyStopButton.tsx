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

type StopOutcome = 'SENT_UNCONFIRMED' | 'QUEUED_UNCONFIRMED' | 'NOT_SENT' | 'UNKNOWN';
type StopResult = { robotId: string; outcome: StopOutcome };

export default function EmergencyStopButton({ robotId }: { robotId: string }) {
  const [busy, setBusy] = useState(false);
  const { language } = useLanguage();
  const isId = language === 'id';
  const [results, setResults] = useState<StopResult[] | null>(null);
  const labels: Record<StopOutcome, string> = {
    SENT_UNCONFIRMED: isId ? 'diteruskan gateway' : 'forwarded by gateway',
    QUEUED_UNCONFIRMED: isId ? 'diterima relay, penerusan belum diketahui' : 'accepted by relay, forwarding unknown',
    NOT_SENT: isId ? 'tidak dikirim' : 'not sent',
    UNKNOWN: isId ? 'hasil pengiriman tidak diketahui' : 'delivery outcome unknown',
  };
  const note = results?.length
    ? `${results.map(result => `${result.robotId}: ${labels[result.outcome]}`).join(' · ')}. ${isId
      ? 'Robot belum terkonfirmasi berhenti. Periksa langsung dan gunakan penghenti fisik bila perlu.'
      : 'Physical stop unconfirmed. Check on site and use the physical stop if needed.'}`
    : results && (isId ? 'Tidak ada target Stop' : 'No Stop target');

  const send = async (id: string): Promise<StopResult> => {
    try {
      const res = await fetch('/api/ws/command', {
        method: 'POST',
        headers: { 'content-type': 'application/json', ...csrfHeaders() },
        body: JSON.stringify({ code: 'EMERGENCY_STOP', data: { robot_id: id } }),
        signal: AbortSignal.timeout(4500),
      });
      const data = await res.json();
      const outcome = data.robotId === id && Object.hasOwn(labels, data.outcome) ? data.outcome as StopOutcome : 'UNKNOWN';
      return { robotId: id, outcome };
    } catch {
      return { robotId: id, outcome: 'UNKNOWN' };
    }
  };

  const onClick = async () => {
    setBusy(true);
    setResults(null);
    try {
      // Semua robot online di gateway; robot terpilih hanya dipakai bila roster tidak terbaca (bisa jadi ID simulasi).
      const roster = await fetch('/api/ws/command', { cache: 'no-store', signal: AbortSignal.timeout(1200) }).then((r) => (r.ok ? r.json() : { robots: [] })).catch(() => ({ robots: [] }));
      const online: string[] = (Array.isArray(roster.robots) ? roster.robots : []).filter((r: { online?: boolean }) => r.online === true).map((r: { robot_id?: string }) => r.robot_id).filter(Boolean);
      const targets = online.length ? Array.from(new Set(online)) : (robotId ? [robotId] : []);
      setResults(await Promise.all(targets.map(send)));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="flex items-center gap-2 min-w-0">
      {note && <span role="status" className="fixed bottom-4 left-4 right-4 z-50 rounded-xl border border-base bg-white p-3 text-xs font-semibold text-error shadow-sm sm:left-auto sm:max-w-sm">{note}</span>}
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
