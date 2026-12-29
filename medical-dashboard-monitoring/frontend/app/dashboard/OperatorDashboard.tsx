'use client';

import { useEffect, useState, type ReactNode } from 'react';
import Link from 'next/link';
import { Activity, AlertTriangle, BarChart3, Bot, Play } from 'lucide-react';
import { useApp } from '../components/AppShell';
import { RobotArtwork } from '../components/NevoUI';
import { useLanguage } from '../components/LanguageProvider';
import { missionStatusLabel } from '../lib/mission-status';
import { formatBatteryVoltage, reportedRobotMode } from '../lib/robot-roster';

type Mission = {
  id: string;
  robotId: string;
  status: string;
  createdAt: string;
  updatedAt?: string;
  waypointName?: string;
  roomCode?: string;
  missionSource?: string;
  approvalConflict?: boolean;
};

const LIMIT = 100;
const WAITING = new Set(['CREATED', 'PENDING', 'SUBMITTED', 'QUEUED', 'BACKEND_ACCEPTED']);
const ACTIVE = new Set([...WAITING, 'ROBOT_ACKNOWLEDGED', 'EXECUTING']);

function UsageChart({ missions }: { missions: Mission[] }) {
  const { language } = useLanguage();
  const locale = language === 'id' ? 'id-ID' : 'en-US';
  const end = new Date();
  end.setHours(0, 0, 0, 0);
  const buckets = Array.from({ length: 7 }, (_, index) => {
    const day = new Date(end);
    day.setDate(end.getDate() - 6 + index);
    const next = new Date(day);
    next.setDate(day.getDate() + 1);
    const count = missions.filter(({ createdAt }) => {
      const time = new Date(createdAt).getTime();
      return time >= day.getTime() && time < next.getTime();
    }).length;
    return { day, count };
  });
  const max = Math.max(2, Math.ceil(Math.max(...buckets.map(({ count }) => count)) / 2) * 2);
  const x = (index: number) => 64 + index * 61;
  const y = (count: number) => 106 - count / max * 84;
  const weekday = new Intl.DateTimeFormat(locale, { weekday: 'short' });
  const date = new Intl.DateTimeFormat(locale, { dateStyle: 'long' });

  return <svg className="operator-chart" viewBox="0 0 470 135" role="img" aria-label={buckets.map(({ day, count }) => `${date.format(day)}: ${count} ${language === 'id' ? 'misi' : count === 1 ? 'mission' : 'missions'}`).join(', ')}>
    {[0, max / 2, max].map(tick => <g key={tick}>
      <line x1="33" x2="460" y1={y(tick)} y2={y(tick)} className="operator-chart-grid" />
      <text x="26" y={y(tick) + 4} textAnchor="end">{tick}</text>
    </g>)}
    {buckets.map(({ day, count }, index) => <g key={day.toISOString()}>
      <rect x={x(index) - 13} y={y(count)} width="26" height={106 - y(count)} rx="3" className="operator-chart-bar">
        <title>{date.format(day)} · {count} {language === 'id' ? 'misi' : count === 1 ? 'mission' : 'missions'}</title>
      </rect>
      <text x={x(index)} y="126" textAnchor="middle">{weekday.format(day)}</text>
    </g>)}
    <polyline points={buckets.map(({ count }, index) => `${x(index)},${y(count)}`).join(' ')} className="operator-chart-line" />
    {buckets.map(({ day, count }, index) => <circle key={day.toISOString()} cx={x(index)} cy={y(count)} r="3" className="operator-chart-dot" />)}
  </svg>;
}

export default function OperatorDashboard({ picker }: { picker: ReactNode }) {
  const { robots, robotFrames, selectedRobotId, backendConnected, request } = useApp();
  const { dict, language } = useLanguage();
  const locale = language === 'id' ? 'id-ID' : 'en-US';
  const t = (id: string, en: string) => language === 'id' ? id : en;
  const [missions, setMissions] = useState<Mission[] | null>(null);
  const [loadError, setLoadError] = useState(false);

  useEffect(() => {
    let mounted = true;
    let loading = false;
    async function refresh() {
      if (loading) return;
      loading = true;
      try {
        const rows = await request(`missions?limit=${LIMIT}`);
        if (!Array.isArray(rows)) throw new Error('Format daftar misi tidak sesuai');
        if (mounted) { setMissions(rows); setLoadError(false); }
      } catch {
        if (mounted) setLoadError(true);
      } finally {
        loading = false;
      }
    }
    void refresh();
    const timer = window.setInterval(refresh, 15000);
    return () => { mounted = false; window.clearInterval(timer); };
  }, [request]);

  const robot = robots.find(({ robotId }) => robotId === selectedRobotId);
  const frame = robotFrames.find(({ robot_id }) => robot_id === selectedRobotId);
  const connection = frame?.online === true ? 'ONLINE' : frame?.online === false ? 'OFFLINE' : undefined;
  const selectedMissions = (missions ?? []).filter(m => selectedRobotId && m.robotId === selectedRobotId && m.missionSource !== 'RETURN_HOME');
  const active = selectedMissions.find(m => m.status === 'EXECUTING') ?? selectedMissions.find(m => ACTIVE.has(m.status));
  const navigating = active?.status === 'EXECUTING';
  const time = new Intl.DateTimeFormat(locale, { hour: '2-digit', minute: '2-digit' });
  const frameTime = frame?.gatewayReceivedAt ? Date.parse(frame.gatewayReceivedAt) : NaN;
  const events = [...selectedMissions].sort((a, b) => Date.parse(b.updatedAt ?? b.createdAt) - Date.parse(a.updatedAt ?? a.createdAt)).slice(0, 3);
  const alerts = [
    ...(connection === 'OFFLINE' ? [t('Robot terputus dari gateway', 'Robot disconnected from the gateway')] : []),
    ...(connection === 'ONLINE' && (frame?.status === 'ERROR' || frame?.status === 'FAILED') ? [t('Robot melaporkan gangguan', 'Robot reported a fault')] : []),
    ...(selectedMissions.some(m => m.status === 'UNKNOWN') ? [t('Misi perlu rekonsiliasi', 'Mission needs reconciliation')] : []),
    ...(active?.status === 'BACKEND_ACCEPTED' ? [t('Perintah misi menunggu konfirmasi robot', 'Mission command awaiting robot acknowledgement')] : []),
    ...(selectedMissions.some(m => m.approvalConflict && ACTIVE.has(m.status)) ? [t('Persetujuan obat perlu ditinjau Perawat', 'Medication approval needs nurse review')] : []),
  ];
  const dataMessage = loadError ? t('Data misi belum dapat diperbarui.', 'Mission data could not be refreshed.') : !missions ? t('Memuat data misi…', 'Loading missions…') : !selectedRobotId ? t('Pilih robot untuk melihat data misi.', 'Select a robot to view its missions.') : '';
  const mode = connection === 'ONLINE' ? reportedRobotMode(frame?.mode) :
    robot?.simulated && backendConnected ? reportedRobotMode(robot.mode) : undefined;

  return <div className="operator-dashboard">
    <header className="operator-title">
      <h1>{t('Dashboard Operator', 'Operator Dashboard')}</h1>
      <p>{t('Pantau kondisi robot dan progres misi.', 'Monitor robot status and mission progress.')}</p>
    </header>
    <div className="operator-grid">
      <section className="operator-section">
        <h2><Bot />{t('Kondisi robot', 'Robot status')}</h2>
        <div className="operator-robot">
          <div>
            {picker}
            <dl>
              <div><dt>{t('Koneksi gateway', 'Gateway connection')}</dt><dd className={connection === 'ONLINE' ? 'operator-online' : undefined}>{robot?.simulated ? t('Simulasi', 'Simulation') : connection === 'ONLINE' ? t('Terhubung', 'Connected') : connection === 'OFFLINE' ? t('Terputus', 'Disconnected') : t('Belum diketahui', 'Unknown')}</dd></div>
              <div><dt>{t('Voltase baterai', 'Battery voltage')}</dt><dd>{formatBatteryVoltage(connection === 'ONLINE' && !robot?.simulated ? frame?.batteryVoltage : null, locale)}</dd></div>
              <div><dt>Mode</dt><dd>{mode || t('Belum diketahui', 'Unknown')}</dd></div>
              <div><dt>{t('Frame terakhir', 'Last frame')}</dt><dd>{Number.isFinite(frameTime) ? <time dateTime={frame?.gatewayReceivedAt}>{time.format(frameTime)}</time> : '—'}</dd></div>
            </dl>
          </div>
          <RobotArtwork variant="fullbody" className="operator-robot-art" />
        </div>
      </section>
      <section className="operator-section">
        <h2><AlertTriangle />{t('Perlu perhatian', 'Needs attention')}</h2>
        {alerts.length ? <ul className="operator-alerts">{alerts.map(alert => <li key={alert}>{alert}</li>)}</ul>
          : <p>{!selectedRobotId ? t('Pilih robot untuk melihat kondisi.', 'Select a robot to view its status.') : connection == null ? t('Status gateway belum tersedia.', 'Gateway status is unavailable.') : t('Tidak ada peringatan dari data yang tersedia.', 'No alerts in the available data.')}</p>}
        {loadError && <p role="status">{dataMessage}</p>}
      </section>
      <section className="operator-section">
        <h2><Play />{t('Misi aktif', 'Active mission')}</h2>
        {!active ? <p>{dataMessage || t('Belum ada misi aktif untuk robot ini.', 'No active mission for this robot.')}</p> : <>
          <p>{t('Tujuan', 'Destination')} · <Link className="text-accent font-semibold" href={`/missions/${active.id}`}>{active.waypointName || active.roomCode || t('Lihat detail misi', 'View mission details')}</Link></p>
          <ol className="operator-steps" aria-label={missionStatusLabel(active.status, dict)}>
            <li className={navigating ? 'is-done' : 'is-current'} aria-current={navigating ? undefined : 'step'}>{t('Penugasan', 'Assignment')}</li>
            <li className={navigating ? 'is-current' : undefined} aria-current={navigating ? 'step' : undefined}>{t('Navigasi', 'Navigation')}</li>
            <li>{t('Tiba', 'Arrival')}</li>
          </ol>
          <p className="operator-metadata">{missionStatusLabel(active.status, dict)}</p>
        </>}
      </section>
      <section className="operator-section">
        <h2><BarChart3 />{t('Intensitas pemakaian robot', 'Robot usage')}</h2>
        <p>{t('Jumlah misi dibuat per hari · 7 hari terakhir', 'Missions created per day · Last 7 days')}</p>
        {dataMessage ? <p className="operator-metadata">{dataMessage}</p> : <>
          <UsageChart missions={selectedMissions} />
          {(missions?.length ?? 0) >= LIMIT && <p className="operator-metadata">{t('Dihitung dari 100 misi terbaru. Jumlah pada hari yang lebih lama dapat kurang lengkap.', 'Based on the 100 most recent missions. Earlier days may be incomplete.')}</p>}
        </>}
      </section>
      <section className="operator-section operator-events">
        <h2><Activity />{t('Kejadian terbaru', 'Recent events')}</h2>
        {events.length ? <ul>{events.map(m => {
          const stamp = Date.parse(m.updatedAt ?? m.createdAt);
          return <li key={m.id}>
            {Number.isFinite(stamp) && <time dateTime={new Date(stamp).toISOString()}>{new Date(stamp).toLocaleString(locale, { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })}</time>}
            <Link href={`/missions/${m.id}`}>{missionStatusLabel(m.status, dict)}</Link>
            <p>{m.waypointName || m.roomCode || t('Detail misi', 'Mission details')}</p>
          </li>;
        })}</ul> : <p>{dataMessage || t('Belum ada pembaruan misi untuk robot ini.', 'No mission updates for this robot.')}</p>}
      </section>
    </div>
  </div>;
}
