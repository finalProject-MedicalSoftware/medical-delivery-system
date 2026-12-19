'use client';

import Link from 'next/link';
import { useEffect, useState } from 'react';
import { useApp } from '../components/AppShell';
import { useLanguage } from '../components/LanguageProvider';
import { PageHeading } from '../components/NevoUI';
import Pagination, { boundedPage, PAGE_SIZE } from '../components/Pagination';
import { missionStatusLabel } from '../lib/mission-status';

type Activity = { id: number; missionId: string; robotId: string; status: string; happenedAt: string };
type Call = { call_id: string; robot_id: string; caller_username: string; state: string; created_at: string; duration_seconds: number | null };

export default function NotificationsPage() {
  const { request } = useApp();
  const { dict, language } = useLanguage();
  const [tab, setTab] = useState<'activity' | 'calls'>('activity');
  const [page, setPage] = useState(1);
  const [search, setSearch] = useState('');
  const [status, setStatus] = useState('');
  const [events, setEvents] = useState<Activity[] | null>(null);
  const [calls, setCalls] = useState<Call[] | null>(null);
  const [error, setError] = useState(false);
  const t = (id: string, en: string) => language === 'id' ? id : en;
  const locale = language === 'id' ? 'id-ID' : 'en-US';
  const activityLabel = t('Log Aktivitas', 'Activity Log');
  const callLabel = t('Log Panggilan', 'Call Log');

  useEffect(() => {
    let mounted = true;
    let pending = false;
    const refresh = async () => {
      if (pending) return;
      pending = true;
      try {
        const rows = await request(tab === 'activity' ? 'missions/activity' : 'voice/logs?limit=100');
        if (!Array.isArray(rows)) throw new Error('Unexpected log response');
        if (!mounted) return;
        if (tab === 'activity') setEvents(rows);
        else setCalls(rows);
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

  const query = search.trim().toLocaleLowerCase(locale);
  const eventLabel = (value: string) => value === 'SUCCEEDED'
    ? t('Navigasi selesai', 'Navigation completed') : missionStatusLabel(value, dict);
  const availableStatuses = Array.from(new Set((events ?? []).map(event => event.status)));
  const filteredEvents = events?.filter(event => (!status || event.status === status) &&
    `${event.missionId} ${event.robotId} ${eventLabel(event.status)}`.toLocaleLowerCase(locale).includes(query));
  const list = tab === 'activity' ? filteredEvents : calls;
  const total = list?.length ?? 0;
  const current = boundedPage(page, total);
  const start = (current - 1) * PAGE_SIZE;
  const states: Record<string, string> = {
    REQUESTED: t('Menunggu jawaban', 'Awaiting answer'), CONNECTING: t('Menyambungkan', 'Connecting'),
    CONNECTED: t('Terhubung', 'Connected'),
    DECLINED: t('Ditolak', 'Declined'), ENDED: t('Berakhir', 'Ended'),
    TIMED_OUT: t('Waktu habis', 'Timed out'), FAILED: t('Gagal', 'Failed'),
  };
  return <div className="activity-page space-y-6">
    <PageHeading title={dict.notifications.title} description={t('Lihat perubahan status misi dan riwayat panggilan.', 'Review mission updates and call history.')} />
    <div className="activity-switch" role="group" aria-label={t('Jenis log', 'Log type')}>
      <button type="button" aria-pressed={tab === 'activity'} onClick={() => { setTab('activity'); setPage(1); setError(false); }}>{activityLabel}</button>
      <button type="button" aria-pressed={tab === 'calls'} onClick={() => { setTab('calls'); setPage(1); setError(false); }}>{callLabel}</button>
    </div>
    <section className="glass-panel p-4 sm:p-6" aria-label={tab === 'activity' ? activityLabel : callLabel}>
      {tab === 'activity' && <div className="mb-3 flex flex-wrap gap-2">
        <input type="search" className="input-field max-w-sm" aria-label={dict.common.search}
          placeholder={dict.common.search} value={search} onChange={event => { setSearch(event.target.value); setPage(1); }} />
        <select className="input-field sm:w-auto" aria-label={dict.common.status} value={status} onChange={event => { setStatus(event.target.value); setPage(1); }}>
          <option value="">{t('Semua status', 'All statuses')}</option>
          {status && !availableStatuses.includes(status) && <option value={status}>{eventLabel(status)}</option>}
          {availableStatuses.map(value => <option key={value} value={value}>{eventLabel(value)}</option>)}
        </select>
      </div>}
      {error && <p role="alert" className="text-error">{t('Log tidak dapat diperbarui.', 'The log could not be refreshed.')}</p>}
      {!list && !error && <p role="status">{dict.common.loading}</p>}
      {list?.length === 0 && !error && <p>{t('Belum ada riwayat.', 'No history yet.')}</p>}
      {tab === 'activity' ? <ul className="plain-history">
        {(filteredEvents ?? []).slice(start, start + PAGE_SIZE).map(event => <li key={event.id}>
          <div><strong>{eventLabel(event.status)}</strong><p>Robot {event.robotId}</p></div>
          <time dateTime={event.happenedAt}>{new Date(event.happenedAt).toLocaleString(locale)}</time>
          <Link className="text-accent font-semibold" href={`/missions/${event.missionId}`}>{dict.missions.viewDetail}</Link>
        </li>)}
      </ul> : <ul className="plain-history">
        {(calls ?? []).slice(start, start + PAGE_SIZE).map(call => <li key={call.call_id}>
          <div><strong>{states[call.state] ?? t('Status tidak diketahui', 'Unknown status')}</strong><p>Robot {call.robot_id} · {call.caller_username}</p></div>
          <time dateTime={call.created_at}>{new Date(call.created_at).toLocaleString(locale)}</time>
          <span>{call.duration_seconds == null ? '—' : `${call.duration_seconds} ${t('dtk', 'sec')}`}</span>
        </li>)}
      </ul>}
      <Pagination page={current} total={total} onPageChange={setPage} label={tab === 'activity' ? activityLabel : callLabel} />
    </section>
  </div>;
}
