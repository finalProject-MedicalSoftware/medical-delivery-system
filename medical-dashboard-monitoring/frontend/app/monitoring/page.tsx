'use client';

import React, { useState, useEffect, useCallback } from 'react';
import Link from 'next/link';
import { PageHeading, StatCard } from '../components/NevoUI';
import { useApp } from '../components/AppShell';
import { useLanguage } from '../components/LanguageProvider';
import { statusPillClass, missionStatusLabel } from '../lib/mission-status';
import VoiceCallPanel from '../components/VoiceCallPanel';
import {
  History, Search, Filter, ChevronRight, RefreshCw, Plus, ClipboardList, Play, CheckCircle2, XCircle,
} from 'lucide-react';

const STATUS_FILTERS = ['ALL', 'QUEUED', 'EXECUTING', 'SUCCEEDED', 'CANCELLED', 'FAILED'];

const KPI_GROUPS = [
  { statuses: ['QUEUED', 'CREATED', 'PENDING', 'SUBMITTED', 'BACKEND_ACCEPTED', 'ROBOT_ACKNOWLEDGED'] },
  { statuses: ['EXECUTING'] },
  { statuses: ['SUCCEEDED'] },
  { statuses: ['CANCELLED', 'FAILED'] },
];

export default function MonitoringPage() {
  const { request, user } = useApp();
  const { dict, language } = useLanguage();
  const t = dict.missions;
  const locale = language === 'id' ? 'id-ID' : 'en-US';
  const [missions, setMissions] = useState<any[]>([]);
  const [schedules, setSchedules] = useState<any[]>([]);
  const [statusFilter, setStatusFilter] = useState<string>('ALL');
  const [searchQuery, setSearchQuery] = useState<string>('');
  const [loading, setLoading] = useState(true);

  const loadMissions = useCallback((silent = false) => {
    if (!silent) setLoading(true);
    request('missions?limit=100')
      .then(setMissions)
      .catch(() => {})
      .finally(() => { if (!silent) setLoading(false); });
    request('missions/schedules?limit=100').then(setSchedules).catch(() => setSchedules([]));
  }, [request]);

  useEffect(() => {
    loadMissions();
    // Auto-refresh agar status QUEUED → EXECUTING terlihat tanpa reload manual.
    const timer = window.setInterval(() => loadMissions(true), 5000);
    return () => window.clearInterval(timer);
  }, [loadMissions]);

  // Perjalanan teknis pulang ke homebase tidak dihitung sebagai pengantaran obat.
  const robotMissions = missions.filter((mission) => mission.missionSource !== 'RETURN_HOME');
  const filteredMissions = robotMissions.filter((m) => {
    if (statusFilter !== 'ALL' && m.status !== statusFilter) return false;
    if (searchQuery) {
      const query = searchQuery.toLowerCase();
      return (
        m.patientName?.toLowerCase().includes(query) ||
        m.waypointName?.toLowerCase().includes(query) ||
        m.roomCode?.toLowerCase().includes(query) ||
        m.requestCode?.toLowerCase().includes(query) ||
        m.id.toLowerCase().includes(query)
      );
    }
    return true;
  });

  return (
    <div className="missions-page space-y-6">
      <PageHeading title="Monitoring" description="Pantau status, progres, jadwal, dan riwayat pengantaran obat." actions={<>{user?.role?.toUpperCase() === 'PERAWAT' && <Link href="/missions" className="btn-primary flex items-center gap-2"><Plus size={18} />Buat Misi</Link>}<button onClick={() => loadMissions()} className="btn-secondary flex items-center gap-2"><RefreshCw size={18} />{dict.common.refresh}</button></>} />
      <p className="text-xs txt-sec">{language === 'id'
        ? 'Status misi selesai menunjukkan progres navigasi. Pengambilan obat secara fisik belum dapat dikonfirmasi oleh sistem.'
        : 'A completed mission status reflects navigation progress. Physical medication pickup cannot yet be confirmed by the system.'}</p>
      {user?.role?.toUpperCase() === 'PERAWAT' && <VoiceCallPanel />}
      <section className="glass-panel p-4 space-y-2" aria-label="Misi terjadwal">
        <h2 className="font-semibold">Misi Terjadwal</h2>
        {schedules.length === 0 ? <p className="text-xs txt-sec">Belum ada jadwal.</p> : schedules.map((schedule) =>
          <Link key={schedule.id} href={`/missions/schedules/${schedule.id}`} className="block rounded-lg border border-base p-3 text-sm hover:border-accent">
            <span className="font-medium">{schedule.state}</span> · {schedule.robot_id} · {new Date(schedule.scheduled_at).toLocaleString(locale)}
            {schedule.last_error_code && <span className="block text-xs text-error">{schedule.last_error_code}</span>}
          </Link>)}
      </section>
      {/* KPI strip misi per status (mockup monitoring-missions) */}
      <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
        {KPI_GROUPS.map((g, index) => {
          const count = robotMissions.filter((m) => g.statuses.includes(m.status)).length;
          return (
            <StatCard key={g.statuses[0]} label={missionStatusLabel(g.statuses[0], dict)} value={count} icon={[ClipboardList, Play, CheckCircle2, XCircle][index]} tone={index === 1 || index === 2 ? 'success' : 'brand'} />
          );
        })}
      </div>

      {/* Filter & Search */}
      <div className="glass-panel missions-filters p-4 flex flex-wrap items-center justify-between gap-3 text-xs">
        <div className="flex items-center gap-2 flex-1 max-w-md bg-input border border-base rounded-xl px-3 py-2">
          <Search size={15} className="txt-sec" />
          <input
            type="text" value={searchQuery} onChange={(e) => setSearchQuery(e.target.value)}
            aria-label={t.searchPlaceholder}
            placeholder={t.searchPlaceholder}
            className="bg-transparent border-none txt-main focus:outline-none w-full"
          />
        </div>
        <div className="flex items-center gap-2 flex-wrap">
          <Filter size={15} className="txt-sec" />
          <span className="txt-sec">{t.filterStatus}:</span>
          {STATUS_FILTERS.map((st) => (
            <button
              key={st}
              onClick={() => setStatusFilter(st)}
              aria-pressed={statusFilter === st}
              className={`px-3 py-1.5 rounded-lg font-medium transition-all ${
                statusFilter === st
                  ? 'bg-accent text-white shadow-sm'
                  : 'bg-elevated txt-sec hover:txt-main border border-base'
              }`}
            >
              {st === 'ALL' ? dict.common.all : missionStatusLabel(st, dict)}
            </button>
          ))}
        </div>
      </div>

      {/* Table */}
      <div className="glass-panel missions-table overflow-hidden">
        <div className="overflow-x-auto">
          <table className="w-full text-left text-xs" aria-label={t.title}>
            <thead>
              <tr className="border-b border-base bg-elevated txt-sec">
                <th className="py-3 px-4 font-semibold">ID</th>
                <th className="py-3 px-4 font-semibold">{t.patientName}</th>
                <th className="py-3 px-4 font-semibold">{t.remoteRoom}</th>
                <th className="py-3 px-4 font-semibold">{t.requestCode}</th>
                <th className="py-3 px-4 font-semibold">{dict.common.status}</th>
                <th className="py-3 px-4 font-semibold">{t.progress}</th>
                <th className="py-3 px-4 font-semibold">{t.createdBy}</th>
                <th className="py-3 px-4 font-semibold">{t.createdAt}</th>
                <th className="py-3 px-4 text-right font-semibold">{dict.common.actions}</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-[var(--border-color)]">
              {loading ? (
                <tr>
                  <td colSpan={9} className="text-center py-8 txt-sec">{dict.common.loading}</td>
                </tr>
              ) : filteredMissions.length === 0 ? (
                <tr>
                  <td colSpan={9} className="text-center py-8 txt-sec italic">{t.noMissions}</td>
                </tr>
              ) : (
                filteredMissions.map((m) => (
                  <tr key={m.id} className="hover:bg-elevated/60 transition-colors">
                    <td className="py-3 px-4 font-mono text-[11px] txt-sec">{m.id.slice(0, 8)}…</td>
                    <td className="py-3 px-4">
                      {m.patientName ? (
                        <>
                          <span className="font-semibold txt-main">{m.patientName}</span>
                          {m.patientRoomName && (
                            <span className="block text-[10px] txt-sec">{m.patientRoomName}</span>
                          )}
                        </>
                      ) : (
                        <span className="txt-sec">-</span>
                      )}
                    </td>
                    <td className="py-3 px-4">
                      <span className="font-semibold txt-main">{m.waypointName || dict.maps.waypoints}</span>
                      {m.roomCode && (
                        <span className="text-[10px] font-mono txt-sec ml-2">[{m.roomCode}]</span>
                      )}
                    </td>
                    <td className="py-3 px-4 font-mono txt-accent">{m.requestCode || <span className="txt-sec">-</span>}</td>
                    <td className="py-3 px-4">
                      <span className={`status-pill ${statusPillClass(m.status)}`}>
                        {missionStatusLabel(m.status, dict)}
                      </span>
                      {m.approvalConflict && <span className="block text-[10px] font-semibold text-rose-700 mt-1">
                        Persetujuan obat berubah atau belum dapat diverifikasi. Perlu tinjauan PERAWAT; Stop fisik tidak terkonfirmasi.
                      </span>}
                      {m.handoffStatus && <span className="block text-[10px] txt-sec mt-1">
                        {language === 'id' ? 'Handoff' : 'Handoff'}: {m.handoffStatus}
                      </span>}
                      {m.bedsideStatus === 'PICKUP_UNCONFIRMED' && <span className="block text-[10px] font-semibold text-amber-700 mt-1">
                        Timeout bedside dilaporkan HMI; pengambilan obat belum terkonfirmasi.
                      </span>}
                      <span className="block text-[10px] txt-sec mt-1">
                        {m.physicalDeliveryConfirmed === false
                          ? (language === 'id' ? 'Pengambilan fisik belum terkonfirmasi' : 'Physical pickup unconfirmed')
                          : (language === 'id' ? 'Status pengambilan fisik belum dapat diverifikasi' : 'Physical pickup status cannot be verified')}
                        {m.handoffEvidence === 'SIMRS_DUMMY_MOCK'
                          ? (language === 'id' ? ' · Bukti SIMRS hanya simulasi' : ' · SIMRS evidence is simulated')
                          : ''}
                      </span>
                    </td>
                    <td className="py-3 px-4">
                      <div className="mission-progress" role="group" aria-label={`${t.progress}: ${missionStatusLabel(m.status, dict)}`}>
                        <span className="mission-progress-label">{missionStatusLabel(m.status, dict)}</span>
                        <span className={`mission-progress-track ${m.status === 'EXECUTING' ? 'is-running' : ''} ${m.status === 'SUCCEEDED' ? 'is-complete' : ''} ${m.status === 'FAILED' || m.status === 'CANCELLED' ? 'is-ended' : ''}`} aria-hidden="true"><span /></span>
                      </div>
                    </td>
                    <td className="py-3 px-4 txt-sec">{m.createdBy}</td>
                    <td className="py-3 px-4 txt-sec">{new Date(m.createdAt).toLocaleString(locale)}</td>
                    <td className="py-3 px-4 text-right">
                      <Link
                        href={`/missions/${m.id}`}
                        className="btn-ghost text-xs px-3 py-1.5 rounded-lg flex items-center gap-1 ml-auto"
                      >
                        {t.viewDetail} <ChevronRight size={13} />
                      </Link>
                    </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
      </div>
    </div>
  );
}
