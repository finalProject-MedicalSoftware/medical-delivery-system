'use client';

import React, { useState, useEffect, useCallback } from 'react';
import Link from 'next/link';
import { PageHeading } from '../components/NevoUI';
import { useApp } from '../components/AppShell';
import { useLanguage } from '../components/LanguageProvider';
import { statusPillClass, missionStatusLabel } from '../lib/mission-status';
import { cancelMission } from '../lib/cancel-mission';
import { toast } from '../components/Feedback';

import Pagination, { boundedPage, PAGE_SIZE } from '../components/Pagination';
import {
  Search, ChevronRight, RefreshCw, Ban,
} from 'lucide-react';

export default function MonitoringPage() {
  const { request, user } = useApp();
  const { dict, language } = useLanguage();
  const t = dict.missions;
  const translate = (id: string, en: string) => language === 'id' ? id : en;
  const locale = language === 'id' ? 'id-ID' : 'en-US';
  const [missions, setMissions] = useState<any[]>([]);
  const [searchQuery, setSearchQuery] = useState<string>('');
  const [missionPage, setMissionPage] = useState(1);
  const [loadError, setLoadError] = useState(false);
  const [loading, setLoading] = useState(true);
  const [cancelling, setCancelling] = useState<string | null>(null);
  const canCancel = user?.role?.toUpperCase() === 'PERAWAT'; // OPERATOR hanya memantau (AGENTS 8.1); backend juga menolak

  const loadMissions = useCallback((silent = false) => {
    if (!silent) setLoading(true);
    request('missions?limit=100&activeOnly=true')
      .then((rows) => { setMissions(Array.isArray(rows) ? rows : []); setLoadError(false); })
      .catch(() => { setMissions([]); setLoadError(true); })
      .finally(() => { if (!silent) setLoading(false); });
  }, [request]);

  useEffect(() => {
    loadMissions();
    // Auto-refresh agar status QUEUED → EXECUTING terlihat tanpa reload manual.
    const timer = window.setInterval(() => loadMissions(true), 5000);
    return () => window.clearInterval(timer);
  }, [loadMissions]);

  const cancel = async (id: string) => {
    setCancelling(id);
    try {
      if (await cancelMission(request, id, language)) loadMissions(true);
    } catch (err) {
      toast(err instanceof Error ? err.message : String(err), 'error');
    } finally {
      setCancelling(null);
    }
  };

  // Perjalanan teknis pulang ke homebase tidak dihitung sebagai pengantaran obat.
  const robotMissions = missions.filter((mission) => mission.missionSource !== 'RETURN_HOME');
  const filteredMissions = robotMissions.filter((m) => {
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
  const currentMissionPage = boundedPage(missionPage, filteredMissions.length);
  const pageMissions = filteredMissions.slice((currentMissionPage - 1) * PAGE_SIZE, currentMissionPage * PAGE_SIZE);

  return (
    <div className="missions-page space-y-6">
      <PageHeading title={dict.sidebar.monitoring} description={translate("Pantau pengantaran obat yang berjalan atau menunggu robot.", "Track medication deliveries in progress or waiting for the robot.")} actions={<><button onClick={() => loadMissions()} className="btn-secondary flex items-center gap-2"><RefreshCw size={18} />{dict.common.refresh}</button></>} />
      <p className="text-xs txt-sec">{language === 'id'
        ? 'Status misi selesai menunjukkan progres navigasi. Pengambilan obat secara fisik belum dapat dikonfirmasi oleh sistem.'
        : 'A completed mission status reflects navigation progress. Physical medication pickup cannot yet be confirmed by the system.'}</p>
      {/* Filter & Search */}
      <div className="glass-panel missions-filters p-4 flex flex-wrap items-center justify-between gap-3 text-xs">
        <div className="flex items-center gap-2 flex-1 max-w-md bg-input border border-base rounded-xl px-3 py-2">
          <Search size={15} className="txt-sec" />
          <input
            type="text" value={searchQuery} onChange={(e) => { setSearchQuery(e.target.value); setMissionPage(1); }}
            aria-label={t.searchPlaceholder}
            placeholder={t.searchPlaceholder}
            className="bg-transparent border-none txt-main focus:outline-none w-full"
          />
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
                  <td colSpan={9} className="text-center py-8 txt-sec italic">{loadError ? translate("Misi tidak dapat dimuat.", "Could not load missions.") : translate("Tidak ada misi yang sedang berjalan.", "No missions in progress.")}</td>
                </tr>
              ) : (
                pageMissions.map((m) => (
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
                        {translate('Persetujuan obat berubah atau belum dapat diverifikasi. Perlu tinjauan PERAWAT; Stop fisik tidak terkonfirmasi.', 'Medication approval changed or could not be verified. Nurse review is required. A physical stop has not been confirmed.')}
                      </span>}
                      {m.handoffStatus && <span className="block text-[10px] txt-sec mt-1">
                        {language === 'id' ? 'Handoff' : 'Handoff'}: {m.handoffStatus}
                      </span>}
                      {m.status === 'UNKNOWN' && !m.simulated && <p className="text-xs text-amber-700">{translate('Perlu rekonsiliasi. Outcome controller belum terverifikasi.', 'Reconciliation required. Controller outcome is unverified.')}</p>}
                      {m.bedsideStatus === 'PICKUP_UNCONFIRMED' && <span className="block text-[10px] font-semibold text-amber-700 mt-1">
                        {translate('Perlu Tindak Lanjut. HMI melaporkan waktu pengambilan obat habis.', 'Follow-up required. The HMI reported a medication pickup timeout.')}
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
                      {canCancel && (
                        <button type="button" onClick={() => void cancel(m.id)} disabled={cancelling !== null}
                          className="btn-danger text-xs mt-2 ml-auto flex items-center gap-1.5">
                          <Ban size={13} /> {t.cancelMission}
                        </button>
                      )}
                    </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
        {!loading && <Pagination page={currentMissionPage} total={filteredMissions.length}
          onPageChange={setMissionPage} label={translate("misi berjalan", "missions in progress")} />}
        {!loading && missions.length >= 100 && <p className="px-4 pb-3 text-xs txt-sec">{translate('Daftar ini memuat hingga 100 misi berjalan.', 'This list contains up to 100 missions in progress.')}</p>}
      </div>
    </div>
  );
}
