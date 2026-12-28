'use client';

import { useCallback, useEffect, useState } from 'react';
import { useParams } from 'next/navigation';
import Link from 'next/link';
import { useApp } from '../../../components/AppShell';
import { PageHeading } from '../../../components/NevoUI';
import { robotLabel } from '../../../lib/robot-roster';

type Schedule = { id: string; robot_id: string; created_by: string; state: string; scheduled_at: string;
  timezone: string; version: number; manifest_id?: string | null; last_error_code?: string | null;
  activation_attempts: number; last_attempt_at?: string | null };

export default function ScheduledMissionDetailPage() {
  const { id } = useParams<{ id: string }>();
  const { request, user, robots } = useApp();
  const [item, setItem] = useState<Schedule | null>(null);
  const [localTime, setLocalTime] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const load = useCallback(async () => {
    try { setItem(await request(`missions/schedules/${id}`)); }
    catch (problem) { setError(problem instanceof Error ? problem.message : 'Jadwal tidak tersedia.'); }
  }, [id, request]);
  useEffect(() => { void load(); }, [load]);
  const editable = user?.role?.toUpperCase() === 'PERAWAT' &&
    ['SCHEDULED', 'VALIDATION_HOLD'].includes(item?.state || '');
  const change = async (kind: 'RESCHEDULE' | 'CANCEL') => {
    if (!item) return;
    setBusy(true); setError('');
    try {
      if (kind === 'CANCEL') await request(`missions/schedules/${id}/cancel`, { method: 'POST' });
      else {
        if (!localTime || new Date(localTime).getTime() <= Date.now()) throw new Error('Pilih waktu mendatang.');
        await request(`missions/schedules/${id}`, { method: 'PUT', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ scheduledAt: new Date(localTime).toISOString(),
            timezone: Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC', version: item.version }) });
      }
      await load();
    } catch (problem) { setError(problem instanceof Error ? problem.message : 'Perubahan ditolak.'); }
    finally { setBusy(false); }
  };
  return <div className="space-y-5">
    <PageHeading title="Detail Misi Terjadwal" description="Jadwal adalah waktu paling awal untuk mencoba aktivasi; bukan bukti robot telah berangkat." />
    <Link href="/monitoring" className="btn-secondary inline-flex">Kembali ke Monitoring</Link>
    {error && <p role="alert" className="text-error">{error}</p>}
    {item && <section className="glass-panel p-5 space-y-3 text-sm">
      <p>Status: <strong>{item.state}</strong></p><p>Robot: {robotLabel(robots, item.robot_id)}</p>
      <p>Waktu: {new Date(item.scheduled_at).toLocaleString()} ({item.timezone})</p>
      <p>Upaya aktivasi: {item.activation_attempts}</p>
      {item.last_error_code && <p className="text-error">Alasan tahan: {item.last_error_code}</p>}
      {item.manifest_id && <p>Manifest: {item.manifest_id}</p>}
      {editable && <div className="space-y-2 border-t border-base pt-3">
        <label className="block">Ubah tanggal/jam <input type="datetime-local" className="input-field mt-1" value={localTime} onChange={(e) => setLocalTime(e.target.value)} /></label>
        <div className="flex gap-2"><button type="button" className="btn-primary" disabled={busy || !localTime} onClick={() => void change('RESCHEDULE')}>Simpan Jadwal</button>
          <button type="button" className="btn-secondary" disabled={busy} onClick={() => void change('CANCEL')}>Batalkan Jadwal</button></div>
      </div>}
    </section>}
  </div>;
}
