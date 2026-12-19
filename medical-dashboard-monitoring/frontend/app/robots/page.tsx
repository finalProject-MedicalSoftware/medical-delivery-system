'use client';

import Link from 'next/link';
import { useApp } from '../components/AppShell';
import { PageHeading, RobotArtwork } from '../components/NevoUI';
import { useLanguage } from '../components/LanguageProvider';

export default function RobotsPage() {
  const { robots, robotFrames, selectedRobotId, selectRobot, backendConnected } = useApp();
  const { language } = useLanguage();
  const t = (id: string, en: string) => language === 'id' ? id : en;
  const locale = language === 'id' ? 'id-ID' : 'en-US';
  const robot = robots.find(row => row.robotId === selectedRobotId);
  const frame = robotFrames.find(row => row.robot_id === selectedRobotId);
  const position = robot?.simulated && robot.telemetryAvailable ? robot.pose : frame?.position;
  const connection = backendConnected ? robot?.connectionStatus : undefined;
  const date = frame?.gatewayReceivedAt ?? (robot?.simulated && robot.telemetryAvailable ? robot.lastSeen : '');
  const point = (value: number | undefined) => typeof value === 'number' && Number.isFinite(value)
    ? value.toLocaleString(locale, { maximumFractionDigits: 2 }) : '—';
  const time = (value: string | undefined) => value && Number.isFinite(Date.parse(value)) ? new Date(value).toLocaleString(locale) : '—';
  const modeLabels: Record<string, string> = {
    MAPPING: t('Pemetaan', 'Mapping'), AUTONOMOUS: t('Otonom', 'Autonomous'),
    NAVIGATION: t('Navigasi', 'Navigation'), NAVIGATING: t('Navigasi', 'Navigating'),
    IDLE: t('Siaga', 'Idle'), MANUAL: t('Manual', 'Manual'),
  };
  const mode = frame?.mode ?? (robot?.simulated ? robot.mode : undefined);

  return <div className="space-y-6">
    <PageHeading title={t('Informasi Robot', 'Robot Information')} description={t('Lihat koneksi, baterai, dan posisi terakhir yang dilaporkan robot.', 'View the robot connection, battery, and last reported position.')} actions={
      <Link href="/robots/registry" className="btn-secondary">{t('Daftar Robot', 'Robot Registry')}</Link>
    } />
    <section className="robot-information">
      <div>
        <label className="grid gap-2 max-w-sm">
          <span>{t('Robot terpilih', 'Selected robot')}</span>
          <select className="input-field" disabled={!robots.length} value={selectedRobotId} onChange={event => selectRobot(event.target.value)}>
            {!robots.length && <option value="">{t('Robot belum tersedia', 'No robots available')}</option>}
            {robots.map(row => <option key={row.robotId} value={row.robotId}>{row.name || row.robotId}</option>)}
          </select>
        </label>
        <dl>
          <div><dt>{t('Koneksi gateway', 'Gateway connection')}</dt><dd>{robot?.simulated ? t('Simulasi', 'Simulation') : connection === 'ONLINE' ? t('Terhubung', 'Connected') : connection === 'OFFLINE' ? t('Terputus', 'Disconnected') : t('Belum diketahui', 'Unknown')}</dd></div>
          <div><dt>{t('Baterai terakhir', 'Last reported battery')}</dt><dd>{robot && (robot.batteryKnown || robot.telemetryAvailable) && Number.isFinite(robot.battery) ? `${point(robot.battery)}%` : '—'}</dd></div>
          <div><dt>{t('Mode terakhir', 'Last reported mode')}</dt><dd>{mode ? modeLabels[mode.toUpperCase()] ?? t('Belum diketahui', 'Unknown') : '—'}</dd></div>
          <div><dt>{t('Data terakhir diterima', 'Last data received')}</dt><dd>{time(date)}</dd></div>
          <div><dt>{t('Posisi terakhir', 'Last reported position')}</dt><dd>{position ? `X ${point(position.x)} · Y ${point(position.y)}` : '—'}</dd></div>
          <div><dt>{t('Waktu laporan posisi', 'Position report time')}</dt><dd>{time(robot?.simulated ? robot.lastSeen : frame?.position?.gatewayReceivedAt)}</dd></div>
        </dl>
      </div>
      <RobotArtwork variant="fullbody" />
    </section>
  </div>;
}
