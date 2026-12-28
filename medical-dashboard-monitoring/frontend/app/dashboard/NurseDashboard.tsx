'use client';

import { useEffect, useState, type ReactNode } from 'react';
import Link from 'next/link';
import { ArrowRight, Bot, ClipboardList, Clock, Play, Plus } from 'lucide-react';
import { useApp } from '../components/AppShell';
import { useLanguage } from '../components/LanguageProvider';
import { RobotArtwork } from '../components/NevoUI';
import VoiceCallPanel from '../components/VoiceCallPanel';
import { missionStatusLabel } from '../lib/mission-status';
import { robotLabel } from '../lib/robot-roster';

type Delivery = { requestCode: string; status: string; roomName?: string; roomCode?: string; requestedAt?: string; patient?: { mrn?: string; roomCode?: string; bedNumber?: string } };
type Mission = { id: string; status: string; waypointName?: string; roomCode?: string };
type Schedule = { id: string; state: string; robot_id: string; scheduled_at: string };

function useDashboardList<T>(path: string) {
  const { request } = useApp();
  const [rows, setRows] = useState<T[] | null>(null);
  const [error, setError] = useState(false);
  useEffect(() => {
    let mounted = true;
    let pending = false;
    async function load() {
      if (pending) return;
      pending = true;
      try {
        const data = await request(path);
        if (!Array.isArray(data)) throw new Error('Unexpected dashboard response');
        if (mounted) { setRows(data); setError(false); }
      } catch {
        if (mounted) setError(true);
      } finally {
        pending = false;
      }
    }
    void load();
    const timer = window.setInterval(load, 15000);
    return () => { mounted = false; window.clearInterval(timer); };
  }, [path, request]);
  return { rows, error };
}

export default function NurseDashboard({ picker }: { picker: ReactNode }) {
  const { selectedRobotId, robots, backendConnected } = useApp();
  const { dict, language } = useLanguage();
  const t = (id: string, en: string) => language === 'id' ? id : en;
  const locale = language === 'id' ? 'id-ID' : 'en-US';
  const clock = new Intl.DateTimeFormat(locale, { hour: '2-digit', minute: '2-digit' });
  const queue = useDashboardList<Delivery>('integrations/simrs/deliveries');
  const schedules = useDashboardList<Schedule>('missions/schedules?limit=100');
  const missions = useDashboardList<Mission & { robotId: string }>('missions?limit=100&executingOnly=true');
  const deliveries = (queue.rows ?? []).filter(row => row.status === 'DELIVERY_REQUESTED')
    .sort((a, b) => (Date.parse(b.requestedAt ?? '') || 0) - (Date.parse(a.requestedAt ?? '') || 0));
  const upcoming = (schedules.rows ?? []).filter(row => ['SCHEDULED', 'ACTIVATION_PENDING', 'VALIDATION_HOLD'].includes(row.state))
    .sort((a, b) => Date.parse(a.scheduled_at) - Date.parse(b.scheduled_at)).slice(0, 3);
  const active = selectedRobotId ? missions.rows?.find(row => row.robotId === selectedRobotId) : undefined;
  const robot = robots.find(row => row.robotId === selectedRobotId);
  const connection = !backendConnected ? undefined : robot?.connectionStatus;

  return <div className="nurse-dashboard">
    <header className="operator-title"><h1>{t('Dashboard Perawat', 'Nurse Dashboard')}</h1><p>{t('Kelola pengantaran obat dan tanggapi permintaan pasien.', 'Manage medication deliveries and respond to patient requests.')}</p></header>
    <div className="nurse-grid">
      <div className="nurse-column">
        <section className="nurse-section">
          <div className="nurse-heading"><h2><ClipboardList />{t('Antrean pengantaran', 'Delivery queue')}</h2><Link href="/missions" className="btn-primary inline-flex items-center gap-1"><Plus size={16} />{t('Buat misi', 'Create mission')}</Link></div>
          {queue.error && <p role="alert">{t('Antrean SIMRS tidak dapat diperbarui.', 'The SIMRS queue could not be refreshed.')}</p>}
          {!queue.rows && !queue.error && <p role="status">{dict.common.loading}</p>}
          {queue.rows && deliveries.length === 0 && !queue.error && <p>{t('Belum ada permintaan pengantaran baru.', 'No new delivery requests.')}</p>}
          {deliveries.length > 0 && <>
            <p className="nurse-secondary">{deliveries.length} {t('permintaan SIMRS', 'SIMRS requests')}</p>
            <div className="nurse-queue" role="list" aria-label={t('Permintaan pengantaran SIMRS', 'SIMRS delivery requests')}>
              <div className="nurse-queue-columns" aria-hidden="true"><span>{t('Tujuan', 'Destination')}</span><span>{t('Jam permintaan', 'Request time')}</span><span>{t('Tray', 'Tray')}</span><span /></div>
              {deliveries.slice(0, 5).map(row => {
                const date = Date.parse(row.requestedAt ?? '');
                const room = row.roomName || row.roomCode || t('Tujuan belum tersedia', 'Destination unavailable');
                const sameRoom = row.roomCode && row.roomCode === row.patient?.roomCode;
                return <div className="nurse-queue-row" role="listitem" key={row.requestCode}>
                  <div><strong>{room}</strong>{sameRoom && row.patient?.bedNumber && <small>{t('Kasur', 'Bed')} {row.patient.bedNumber}</small>}</div>
                  <span>{Number.isFinite(date) ? <time dateTime={row.requestedAt}>{clock.format(date)}</time> : '—'}</span>
                  <span className="nurse-secondary">{t('Belum diatur', 'Unassigned')}</span>
                  <Link href={row.patient?.mrn ? `/missions?mrn=${encodeURIComponent(row.patient.mrn)}` : '/missions'} className="nurse-arrow" aria-label={`${t('Buka misi untuk', 'Open mission for')} ${room}`}><ArrowRight size={17} /></Link>
                </div>;
              })}
            </div>
            {deliveries.length > 5 && <Link href="/missions" className="text-accent font-semibold">{t('Lihat antrean di halaman Misi', 'Open the queue on the Missions page')}</Link>}
          </>}
        </section>
        <section className="nurse-section">
          <div className="nurse-heading"><h2><Clock />{t('Jadwal berikutnya', 'Upcoming schedules')}</h2></div>
          {schedules.error && <p role="alert">{t('Jadwal tidak dapat diperbarui.', 'Schedules could not be refreshed.')}</p>}
          {!schedules.rows && !schedules.error && <p role="status">{dict.common.loading}</p>}
          {schedules.rows && !upcoming.length && !schedules.error && <p>{t('Belum ada jadwal.', 'No upcoming schedules.')}</p>}
          <ul className="nurse-schedules">{upcoming.map(row => <li key={row.id}>
            <time dateTime={row.scheduled_at}>{new Date(row.scheduled_at).toLocaleString(locale, { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })}</time>
            <Link href={`/missions/schedules/${row.id}`}>Robot {robotLabel(robots, row.robot_id)}</Link>
            <small>{row.state === 'VALIDATION_HOLD' ? t('Perlu ditinjau', 'Needs review') : row.state === 'ACTIVATION_PENDING' ? t('Menunggu aktivasi', 'Awaiting activation') : t('Terjadwal', 'Scheduled')}</small>
          </li>)}</ul>
        </section>
      </div>
      <div className="nurse-column">
        <section className="nurse-section nurse-robot">
          <div><div className="nurse-heading"><h2><Bot />{t('Robot terpilih', 'Selected robot')}</h2></div>{picker}
            <p className="nurse-secondary">{robot?.simulated ? t('Simulasi', 'Simulation') : connection === 'ONLINE' ? t('Terhubung', 'Connected') : connection === 'OFFLINE' ? t('Terputus', 'Disconnected') : t('Koneksi belum diketahui', 'Connection unknown')}</p>
          </div><RobotArtwork variant="fullbody" />
        </section>
        <div className="nurse-section"><VoiceCallPanel compact /></div>
        <section className="nurse-section">
          <div className="nurse-heading"><h2><Play />{t('Misi aktif', 'Active mission')}</h2></div>
          {missions.error ? <p role="alert">{t('Status misi tidak dapat diperbarui.', 'Mission status could not be refreshed.')}</p>
            : !selectedRobotId ? <p>{t('Pilih robot untuk melihat misi.', 'Select a robot to view its mission.')}</p>
            : !missions.rows ? <p role="status">{dict.common.loading}</p>
            : !active ? <p>{t('Belum ada misi berjalan untuk robot ini.', 'No mission is in progress for this robot.')}</p>
            : <>
              <Link href={`/missions/${active.id}`} className="font-semibold text-accent">{active.waypointName || active.roomCode || dict.missions.viewDetail}</Link>
              <ol className="operator-steps" aria-label={missionStatusLabel(active.status, dict)}>
                <li className="is-done">{t('Diterima', 'Accepted')}</li><li className="is-current" aria-current="step">{t('Dalam perjalanan', 'In transit')}</li><li>{t('Tiba di tujuan', 'At destination')}</li>
              </ol>
              <p className="nurse-secondary">{t('Pengambilan obat belum terkonfirmasi.', 'Medication pickup is unconfirmed.')}</p>
            </>}
        </section>
      </div>
    </div>
  </div>;
}
