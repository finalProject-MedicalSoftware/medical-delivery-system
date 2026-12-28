'use client';

import Link from 'next/link';
import { useEffect, useState } from 'react';
import { useApp } from '../components/AppShell';
import { robotLabel } from '../lib/robot-roster';
import { useLanguage } from '../components/LanguageProvider';
import { PageHeading } from '../components/NevoUI';
import Pagination, { boundedPage, PAGE_SIZE } from '../components/Pagination';
import { hmiReportCsv, seconds, wib, type HmiReport } from '../lib/hmi-report';
import { missionRecapCsv, summarize, type MissionRecap } from '../lib/mission-recap';
import { missionStatusLabel } from '../lib/mission-status';
import { toast } from '../components/Feedback';

type Activity = { id: number; missionId: string; robotId: string; status: string; happenedAt: string;
  message: string | null; roomCode: string | null; tripNo: number };
type Call = { call_id: string; robot_id: string; caller_username: string; state: string; created_at: string; duration_seconds: number | null };

type Tab = 'activity' | 'calls' | 'interactions';
const PATHS: Record<Tab, string> = { activity: 'missions/activity', calls: 'voice/logs?limit=100', interactions: 'hmi-reports?limit=200' };

export default function NotificationsPage() {
  const { request, robots } = useApp();
  const { dict, language } = useLanguage();
  const [tab, setTab] = useState<Tab>('activity');
  const [page, setPage] = useState(1);
  const [search, setSearch] = useState('');
  const [status, setStatus] = useState('');
  const [events, setEvents] = useState<Activity[] | null>(null);
  const [calls, setCalls] = useState<Call[] | null>(null);
  const [reports, setReports] = useState<HmiReport[] | null>(null);
  const [recap, setRecap] = useState<MissionRecap[] | null>(null);
  const [exporting, setExporting] = useState(false);
  const [error, setError] = useState(false);
  const t = (id: string, en: string) => language === 'id' ? id : en;
  const locale = language === 'id' ? 'id-ID' : 'en-US';
  const activityLabel = t('Log Aktivitas', 'Activity Log');
  const callLabel = t('Log Panggilan', 'Call Log');
  const reportLabel = t('Interaksi Pasien', 'Patient Interactions');
  const tabs: [Tab, string][] = [['activity', activityLabel], ['calls', callLabel], ['interactions', reportLabel]];
  const tabLabel = tabs.find(([id]) => id === tab)![1];

  useEffect(() => {
    let mounted = true;
    let pending = false;
    const refresh = async () => {
      if (pending) return;
      pending = true;
      try {
        const rows = await request(PATHS[tab]);
        if (!Array.isArray(rows)) throw new Error('Unexpected log response');
        if (!mounted) return;
        if (tab === 'activity') setEvents(rows);
        else if (tab === 'calls') setCalls(rows);
        else setReports(rows);
        setError(false);
      } catch {
        if (mounted) setError(true);
      } finally {
        pending = false;
      }
    };
    void refresh();
    const timer = window.setInterval(refresh, 10000);
    return () => { mounted = false; window.clearInterval(timer); };
  }, [request, tab]);

  useEffect(() => {
    if (tab !== 'activity') return;
    let mounted = true;
    // Ringkasan hanya pelengkap: bila gagal dimuat, daftar log tetap tampil.
    request('missions/recap').then(rows => { if (mounted && Array.isArray(rows)) setRecap(rows); }).catch(() => undefined);
    return () => { mounted = false; };
  }, [request, tab]);

  const summary = recap && summarize(recap);
  const query = search.trim().toLocaleLowerCase(locale);
  const eventLabel = (value: string) => value === 'SUCCEEDED'
    ? t('Navigasi selesai', 'Navigation completed') : missionStatusLabel(value, dict);
  const availableStatuses = Array.from(new Set((events ?? []).map(event => event.status)));
  const filteredEvents = events?.filter(event => (!status || event.status === status) &&
    `${event.missionId} ${event.robotId} ${event.roomCode ?? ''} ${event.message ?? ''} ${eventLabel(event.status)}`.toLocaleLowerCase(locale).includes(query));
  const list = tab === 'activity' ? filteredEvents : tab === 'calls' ? calls : reports;
  const total = list?.length ?? 0;
  const current = boundedPage(page, total);
  const start = (current - 1) * PAGE_SIZE;
  const states: Record<string, string> = {
    REQUESTED: t('Menunggu jawaban', 'Awaiting answer'), CONNECTING: t('Menyambungkan', 'Connecting'),
    CONNECTED: t('Terhubung', 'Connected'),
    DECLINED: t('Ditolak', 'Declined'), ENDED: t('Berakhir', 'Ended'),
    TIMED_OUT: t('Waktu habis', 'Timed out'), FAILED: t('Gagal', 'Failed'),
  };
  const outcomes: Record<string, string> = {
    IN_PROGRESS: t('Belum tuntas', 'Not finished'), IDENTITY_BLOCKED: t('Gelang tidak cocok', 'Wristband mismatch'),
    HANDED_OVER: t('Dikonfirmasi diambil', 'Pickup confirmed'), NOT_COLLECTED: t('Obat tidak diserahkan', 'Not handed over'),
    ABORTED: t('Berakhir tanpa konfirmasi di tablet', 'Ended without tablet confirmation'),
  };
  const duration = (s: number | null) => s == null ? '—' : `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`;
  const reportDetail = (r: HmiReport) => [
    r.identityRequired ? (r.identityVerified ? (r.identityMethod === 'nurse_override' ? t('identitas dicek perawat', 'identity checked by nurse') : t('gelang cocok', 'wristband matched')) : t('gelang belum cocok', 'wristband not matched')) : null,
    r.identityMismatches ? t(`salah pindai ${r.identityMismatches}×`, `${r.identityMismatches} mismatches`) : null,
    r.replays ? t(`diulang ${r.replays}×`, `replayed ${r.replays}×`) : null,
    r.nurseCalled ? t('memanggil perawat', 'nurse called') : null,
    r.teachbackAsked ? (r.teachbackCorrect ? t('cek pemahaman benar', 'teach-back correct') : t('cek pemahaman salah', 'teach-back incorrect')) : null,
  ].filter(Boolean).join(' · ');
  const exportCsv = async (path: string, name: string, toText: (rows: any[]) => string) => {
    setExporting(true);
    try {
      const rows = await request(path);
      if (!Array.isArray(rows)) throw new Error('Unexpected report response');
      const url = URL.createObjectURL(new Blob([toText(rows)], { type: 'text/csv;charset=utf-8' }));
      const a = document.createElement('a');
      a.href = url; a.download = `${name}-${wib(new Date().toISOString())!.slice(0, 10)}.csv`; a.click();
      URL.revokeObjectURL(url);
    } catch {
      toast(t('CSV gagal dibuat. Coba lagi.', 'Could not create the CSV. Try again.'), 'error');
    } finally {
      setExporting(false);
    }
  };
  return <div className="activity-page space-y-6">
    <PageHeading title={dict.notifications.title} description={t('Lihat perubahan status misi, riwayat panggilan, dan hasil interaksi pasien di tablet.', 'Review mission updates, call history, and patient interactions on the tablet.')} />
    <div className="activity-switch" role="group" aria-label={t('Jenis log', 'Log type')}>
      {tabs.map(([id, label]) => <button key={id} type="button" aria-pressed={tab === id} onClick={() => { setTab(id); setPage(1); setError(false); }}>{label}</button>)}
    </div>
    <section className="glass-panel p-4 sm:p-6" aria-label={tabLabel}>
      {tab === 'activity' && <div className="mb-3 flex flex-wrap gap-2">
        <input type="search" className="input-field max-w-sm" aria-label={dict.common.search}
          placeholder={dict.common.search} value={search} onChange={event => { setSearch(event.target.value); setPage(1); }} />
        <select className="input-field sm:w-auto" aria-label={dict.common.status} value={status} onChange={event => { setStatus(event.target.value); setPage(1); }}>
          <option value="">{t('Semua status', 'All statuses')}</option>
          {status && !availableStatuses.includes(status) && <option value={status}>{eventLabel(status)}</option>}
          {availableStatuses.map(value => <option key={value} value={value}>{eventLabel(value)}</option>)}
        </select>
        <button type="button" className="btn-secondary px-4 text-sm font-semibold" disabled={exporting || !recap?.length} onClick={() => void exportCsv('missions/recap', 'rekap-pengiriman', missionRecapCsv)}>{t('Unduh rekap CSV', 'Download recap CSV')}</button>
      </div>}
      {tab === 'activity' && summary && summary.total > 0 && <p className="mb-3 text-sm">
        {t(`${summary.total} pengiriman robot: ${summary.arrived} tiba, ${summary.cancelled} dibatalkan, ${summary.failed} gagal.`,
          `${summary.total} robot deliveries: ${summary.arrived} arrived, ${summary.cancelled} cancelled, ${summary.failed} failed.`)}
        {summary.averageSeconds != null && ` ${t('Rata-rata waktu ke tujuan pertama', 'Average time to the first stop')} ${duration(summary.averageSeconds)}.`}
      </p>}
      {tab === 'interactions' && <div className="mb-3 flex flex-wrap items-center justify-between gap-2">
        <p className="text-sm">{t('Tanpa nama dan nomor rekam medis. Konfirmasi di tablet bukan bukti obat sudah diminum.', 'No names or medical record numbers. Tablet confirmation is not proof that the medication was taken.')}</p>
        <button type="button" className="btn-secondary px-4 text-sm font-semibold" disabled={exporting || !reports?.length} onClick={() => void exportCsv('hmi-reports?limit=1000', 'interaksi-pasien', hmiReportCsv)}>{t('Unduh CSV', 'Download CSV')}</button>
      </div>}
      {error && <p role="alert" className="text-error">{t('Log tidak dapat diperbarui.', 'The log could not be refreshed.')}</p>}
      {!list && !error && <p role="status">{dict.common.loading}</p>}
      {list?.length === 0 && !error && <p>{t('Belum ada riwayat.', 'No history yet.')}</p>}
      {tab === 'activity' ? <ul className="plain-history">
        {(filteredEvents ?? []).slice(start, start + PAGE_SIZE).map(event => <li key={event.id}>
          <div><strong>{eventLabel(event.status)}</strong>
            <p>{[event.roomCode, `Robot ${robotLabel(robots, event.robotId)}`, event.tripNo > 1 && t(`pengiriman ke-${event.tripNo}`, `delivery #${event.tripNo}`)].filter(Boolean).join(' · ')}</p>
            {event.message && <p>{event.message}</p>}</div>
          <time dateTime={event.happenedAt}>{new Date(event.happenedAt).toLocaleString(locale)}</time>
          <Link className="text-accent font-semibold" href={`/missions/${event.missionId}`}>{dict.missions.viewDetail}</Link>
        </li>)}
      </ul> : tab === 'calls' ? <ul className="plain-history">
        {(calls ?? []).slice(start, start + PAGE_SIZE).map(call => <li key={call.call_id}>
          <div><strong>{states[call.state] ?? t('Status tidak diketahui', 'Unknown status')}</strong><p>Robot {robotLabel(robots, call.robot_id)} · {call.caller_username}</p></div>
          <time dateTime={call.created_at}>{new Date(call.created_at).toLocaleString(locale)}</time>
          <span>{call.duration_seconds == null ? '—' : `${call.duration_seconds} ${t('dtk', 'sec')}`}</span>
        </li>)}
      </ul> : <ul className="plain-history">
        {(reports ?? []).slice(start, start + PAGE_SIZE).map(r => <li key={r.missionId}>
          <div><strong>{outcomes[r.outcome] ?? t('Hasil tidak diketahui', 'Unknown outcome')}{r.simulated ? ` (${t('simulasi', 'simulated')})` : ''}</strong>
            <p>{r.roomCode} · Robot {robotLabel(robots, r.robotId)} · {t('penjelasan', 'explanation')} {duration(seconds(r.arrivedAt, r.presentDoneAt))}</p>
            {reportDetail(r) && <p>{reportDetail(r)}</p>}</div>
          <time dateTime={r.arrivedAt ?? r.createdAt}>{new Date(r.arrivedAt ?? r.createdAt).toLocaleString(locale)}</time>
          <Link className="text-accent font-semibold" href={`/missions/${r.missionId}`}>{dict.missions.viewDetail}</Link>
        </li>)}
      </ul>}
      <Pagination page={current} total={total} onPageChange={setPage} label={tabLabel} />
    </section>
  </div>;
}
