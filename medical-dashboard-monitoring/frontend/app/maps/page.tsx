'use client';

import React, { useState, useEffect, useCallback } from 'react';
import {
  Map as MapIcon,
  RefreshCw,
  CheckCircle2,
  Trash2,
  Power,
  Check,
  ExternalLink,
  X,
} from 'lucide-react';
import { PageHeading, RobotArtwork } from '../components/NevoUI';
import RobotMapDeploy from './RobotMapDeploy';
import { robotLabel } from '../lib/robot-roster';
import { RobotControlWorkspace } from '../robots/RobotControlWorkspace';
import { confirmDialog } from '../components/Feedback';
import MapViewer, { MapMetadata, WaypointItem } from './MapViewer';
import { useApp } from '../components/AppShell';
import { useLanguage } from '../components/LanguageProvider';

type ImportRecord = {
  id: string;
  kind: 'ROS' | 'SIMRS';
  file_name: string;
  summary: any;
  active: boolean;
  created_by: string;
  created_at: string;
};

type RoomItem = {
  roomCode: string;
  name: string;
  wardCode: string;
  wardName: string;
  floor: number;
  source?: string;
  availableInSimrs?: boolean;
  waypointStatus?: string;
  beds?: { id?: string; number?: string; bedNumber?: string; occupied?: boolean }[];
};

export default function MapsPage() {
  const { user, request, selectedRobotId, robots } = useApp();
  const { dict, language } = useLanguage();
  const t = dict.maps;
  const locale = language === 'id' ? 'id-ID' : 'en-US';
  const isOperator = (user?.role || '').toUpperCase() === 'OPERATOR';

  // Data states
  const [records, setRecords] = useState<ImportRecord[]>([]);
  const [selectedMapId, setSelectedMapId] = useState<string>('');
  const [selectedMapMeta, setSelectedMapMeta] = useState<MapMetadata | null>(null);
  const [waypoints, setWaypoints] = useState<WaypointItem[]>([]);
  const [rooms, setRooms] = useState<RoomItem[]>([]);

  // Selected waypoint for map highlight
  const [selectedWpId, setSelectedWpId] = useState<string | null>(null);

  // Notification message (local toast)
  const [message, setMessage] = useState<{ type: 'success' | 'error' | 'info'; text: string } | null>(null);

  const notify = (type: 'success' | 'error' | 'info', text: string) => {
    setMessage({ type, text });
    setTimeout(() => {
      setMessage((prev) => (prev?.text === text ? null : prev));
    }, 6000);
  };

  // Load records and rooms
  const loadInitialData = useCallback(async () => {
    try {
      const mappings: ImportRecord[] = await request('mappings');
      setRecords(mappings);

      // Also load rooms from active/latest SIMRS
      try {
        const roomList: RoomItem[] = await request('rooms');
        setRooms(roomList);
      } catch {
        // Ignored if no SIMRS uploaded yet
      }

      // Auto-select active ROS map or the first ROS map
      const rosMaps = mappings.filter((m) => m.kind === 'ROS');
      const activeMap = rosMaps.find((m) => m.active) || rosMaps[0];
      setSelectedMapId((current) => rosMaps.some((m) => m.id === current) ? current : activeMap?.id ?? '');
    } catch (err: any) {
      notify('error', `${t.loadFail}: ${err.message}`);
    }
  }, [request, t.loadFail]);

  useEffect(() => {
    loadInitialData();
  }, [loadInitialData]);

  useEffect(() => {
    const timer = window.setInterval(loadInitialData, 30000);
    return () => window.clearInterval(timer);
  }, [loadInitialData]);

  // When selected map changes, fetch its metadata and waypoints
  useEffect(() => {
    if (!selectedMapId) {
      setSelectedMapMeta(null);
      setWaypoints([]);
      return;
    }

    let active = true;
    Promise.all([
      request(`maps/${selectedMapId}/metadata`),
      request(`maps/${selectedMapId}/waypoints`),
    ])
      .then(([meta, wps]) => {
        if (!active) return;
        setSelectedMapMeta(meta);
        setWaypoints(wps);
      })
      .catch((err) => {
        if (!active) return;
        notify('error', `${t.loadDetailFail}: ${err.message}`);
      });

    return () => {
      active = false;
    };
  }, [selectedMapId, request, t.loadDetailFail]);

  // Web map activation is restricted to OPERATOR.
  const handleActivateMap = async (id: string) => {
    if (!isOperator) {
      notify('error', t.operatorOnly);
      return;
    }
    if (!(await confirmDialog({ title: t.activateConfirm, message: t.activateNote, confirmText: 'Aktifkan' }))) {
      return;
    }

    try {
      await request(`maps/${id}/activate`, { method: 'POST' });
      notify('success', t.activateSuccess);
      await loadInitialData();
    } catch (err: any) {
      notify('error', `${t.activate}: ${err.message}`);
    }
  };

  // Toggle Waypoint Active state
  const handleToggleWaypoint = async (wpId: string) => {
    try {
      const res = await request(`maps/${selectedMapId}/waypoints/${wpId}/toggle`, {
        method: 'PATCH',
      });
      notify('info', t.toggleInfo.replace('{state}', res.enabled ? t.enable : t.disable));
      const updatedWps = await request(`maps/${selectedMapId}/waypoints`);
      setWaypoints(updatedWps);
    } catch (err: any) {
      notify('error', err.message);
    }
  };

  // Delete Waypoint
  const handleDeleteWaypoint = async (wpId: string, name: string) => {
    if (!(await confirmDialog({ title: t.waypointDeleteConfirm.replace('{name}', name), danger: true, confirmText: 'Hapus' }))) return;
    try {
      await request(`maps/${selectedMapId}/waypoints/${wpId}`, { method: 'DELETE' });
      notify('success', t.waypointDeleted.replace('{name}', name));
      const updatedWps = await request(`maps/${selectedMapId}/waypoints`);
      setWaypoints(updatedWps);
      if (selectedWpId === wpId) setSelectedWpId(null);
    } catch (err: any) {
      notify('error', err.message);
    }
  };

  const rosMaps = records.filter((r) => r.kind === 'ROS');

  return (
    <div className="maps-page space-y-5">
      <PageHeading title={t.title} description={t.subtitle} actions={<div className="maps-heading-actions"><button onClick={loadInitialData} title={dict.common.refresh} className="btn-secondary flex gap-2 items-center"><RefreshCw size={16} />{dict.common.refresh}</button><RobotArtwork variant="head" className="maps-header-art" /></div>} />
      {isOperator && <RobotControlWorkspace mapping />}

      {/* Local toast */}
      {message && (
        <div
          className={`p-3.5 rounded-xl border flex items-center justify-between text-xs ${
            message.type === 'success'
              ? 'bg-card border-success/40 text-success'
              : message.type === 'error'
              ? 'bg-card border-error/40 text-error'
              : 'bg-card border-accent/40 text-accent'
          }`}
        >
          <span className="font-medium">{message.text}</span>
          <button
            onClick={() => setMessage(null)}
            className="txt-sec hover:txt-main ml-4"
          >
            <X size={14} />
          </button>
        </div>
      )}

      <div className="space-y-6">
          <h2 className="section-title">{t.tabViewer}</h2>
          {/* Map Selector & Activation Bar */}
          <div className="glass-panel maps-overview p-4">
            <div className="maps-metadata">
              <div><span>{language === 'id' ? 'File Peta' : 'Map file'}</span><strong>{selectedMapMeta?.fileName || '—'}</strong></div>
              <div><span>{language === 'id' ? 'Ukuran' : 'Size'}</span><strong>{selectedMapMeta?.width && selectedMapMeta?.height ? `${selectedMapMeta.width} × ${selectedMapMeta.height} px` : '—'}</strong></div>
              <div><span>{language === 'id' ? 'Resolusi' : 'Resolution'}</span><strong>{selectedMapMeta?.resolution ? `${selectedMapMeta.resolution} m/px` : '—'}</strong></div>
              <div><span>{language === 'id' ? 'Diunggah' : 'Uploaded'}</span><strong>{selectedMapMeta?.createdAt ? new Date(selectedMapMeta.createdAt).toLocaleString(locale) : '—'}</strong></div>
            </div>
            <div className="maps-selector">
              <label className="text-xs txt-sec font-medium" htmlFor="maps-selected-ros">{t.selectRosMap}:</label>
              <select
                id="maps-selected-ros"
                value={selectedMapId}
                onChange={(e) => setSelectedMapId(e.target.value)}
                className="bg-input border border-base text-sm txt-main rounded-xl px-3 py-2 focus:outline-none focus:border-accent font-mono min-w-0 w-full"
              >
                {rosMaps.length === 0 ? (
                  <option value="">{t.emptyRosMap}</option>
                ) : (
                  rosMaps.map((m) => (
                    <option key={m.id} value={m.id}>
                      {m.file_name} · {m.id.slice(0, 8)} {m.active ? `★ (${t.activeOnWeb})` : ''}
                    </option>
                  ))
                )}
              </select>
            </div>

            {selectedMapMeta && (
              <div className="maps-actions flex flex-wrap items-center gap-3">
                {selectedMapMeta.active ? (
                  <span className="status-pill status-success flex items-center gap-1.5">
                    <CheckCircle2 size={15} /> {t.activeOnWeb}
                  </span>
                ) : (
                  <button
                    disabled={!isOperator}
                    onClick={() => handleActivateMap(selectedMapId)}
                    title={isOperator ? t.activate : t.operatorOnly}
                    className={isOperator ? 'btn-primary text-xs flex items-center gap-1.5' : 'btn-secondary text-xs flex items-center gap-1.5 cursor-not-allowed opacity-60'}
                  >
                    <Power size={14} /> {t.activate}
                  </button>
                )}
                {isOperator && (
                  <RobotMapDeploy
                    key={selectedMapId}
                    mapId={selectedMapId}
                    defaultRobotId={selectedRobotId}
                    nameOf={(id) => robotLabel(robots, id)}
                    enabled={isOperator}
                    onRobotActive={async () => {
                      // Robot sudah memakai peta ini (ACK MAP_SELECTED SUCCESS) → web harus menunjuk peta yang sama untuk waypoint misi.
                      if (!selectedMapMeta.active) await request(`maps/${selectedMapId}/activate`, { method: 'POST' });
                      await loadInitialData();
                    }}
                  />
                )}
                <a
                  href={`/api/proxy/maps/${selectedMapId}/preview`}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="btn-ghost text-xs flex items-center gap-1.5"
                >
                  <ExternalLink size={14} /> {t.previewPng}
                </a>
              </div>
            )}
          </div>

          {/* Grid: Interactive Map Canvas + Management Panel */}
          {selectedMapMeta ? (
            <div className="grid grid-cols-1 lg:grid-cols-12 gap-6">
              {/* Map Viewer Column (7 cols) */}
              <div className="lg:col-span-7 space-y-3">
                <MapViewer
                  meta={selectedMapMeta}
                  waypoints={waypoints}
                  selectedWaypointId={selectedWpId}
                  onSelectWaypoint={(wp) => setSelectedWpId(wp ? wp.id : null)}
                  onPickCoordinate={() => undefined}
                />
              </div>

              {/* Waypoints & Rooms Sidebar (5 cols) */}
              <div className="lg:col-span-5 space-y-5">
                {/* Waypoint List & Room Directory */}
                <div className="glass-panel p-5 flex flex-col h-[320px]">
                  <div className="flex items-center justify-between pb-3 border-b border-base">
                    <span className="font-semibold text-xs txt-main">
                      {t.waypoints} ({waypoints.length}) · {t.roomsTitle} ({rooms.length})
                    </span>
                  </div>

                  <div className="flex-1 overflow-y-auto pr-1 mt-2 text-xs">
                    {/* Waypoints section */}
                    <div className="mb-3">
                      <p className="text-[11px] font-bold text-accent uppercase tracking-wider mb-2">
                        {t.waypointList}
                      </p>
                      {waypoints.length === 0 ? (
                        <p className="txt-sec italic py-2">{t.waypointEmpty}</p>
                      ) : (
                        waypoints.map((wp) => (
                          <div
                            key={wp.id}
                            className={`p-2.5 rounded-xl my-1 transition-all flex items-center justify-between gap-3 border ${
                              selectedWpId === wp.id
                                ? 'bg-accent-muted border-accent txt-main'
                                : 'bg-card border-base hover:bg-elevated txt-main'
                            }`}
                          >
                            <div
                              className="flex-1 cursor-pointer"
                              onClick={() => setSelectedWpId(wp.id)}
                            >
                              <div className="font-medium flex items-center gap-1.5">
                                <span className={wp.enabled ? 'txt-accent' : 'txt-sec line-through'}>
                                  {wp.name}
                                </span>
                                {wp.room_code && (
                                  <span className="text-[10px] bg-elevated txt-sec px-1.5 py-0.5 rounded">
                                    {wp.room_code}
                                  </span>
                                )}
                                {wp.bed_id && (
                                  <span className="text-[10px] bg-accent/10 text-accent px-1.5 py-0.5 rounded">
                                    Bed {rooms.flatMap((room) => room.beds ?? []).find((bed) => bed.id === wp.bed_id)?.number ?? wp.bed_id}
                                  </span>
                                )}
                              </div>
                              <p className="text-[11px] font-mono txt-sec">
                                ({wp.x.toFixed(2)}m, {wp.y.toFixed(2)}m) · yaw: {wp.yaw.toFixed(2)}
                              </p>
                            </div>

                            <div className="flex items-center gap-1">
                              <button
                                onClick={() => handleToggleWaypoint(wp.id)}
                                title={wp.enabled ? t.disable : t.enable}
                                className={`p-1.5 rounded-lg border transition-colors ${
                                  wp.enabled
                                    ? 'bg-success/10 text-success border-success/40 hover:bg-success/20'
                                    : 'bg-elevated txt-sec border-base hover:txt-main'
                                }`}
                              >
                                <Power size={13} />
                              </button>
                              <button
                                onClick={() => handleDeleteWaypoint(wp.id, wp.name)}
                                title={t.waypointDeleted.replace('{name}', wp.name)}
                                className="p-1.5 rounded-lg border border-error/40 bg-error/10 text-error hover:bg-error/20 transition-colors"
                              >
                                <Trash2 size={13} />
                              </button>
                            </div>
                          </div>
                        ))
                      )}
                    </div>

                    {/* Rooms Directory sync */}
                    <div className="pt-3">
                      <p className="text-[11px] font-bold txt-sec uppercase tracking-wider mb-2">
                        {t.roomsTitle}
                      </p>
                      {rooms.length === 0 ? (
                        <p className="txt-sec italic py-2">{t.roomsEmpty}</p>
                      ) : (
                        rooms.map((room) => {
                          const matchedWp = waypoints.find((w) => w.room_code === room.roomCode);
                          return (
                            <div
                              key={room.roomCode}
                              className="p-2 rounded-xl my-1 bg-card border border-base flex items-center justify-between text-xs"
                            >
                              <div>
                                <span className="font-medium txt-main">{room.name}</span>
                                <span className="text-[10px] txt-sec ml-2">
                                  [{room.roomCode}] · {room.wardName}
                                </span>
                              </div>
                              {room.availableInSimrs === false ? (
                                <span className="status-pill status-danger text-[10px]">
                                  {t.needReconcile}
                                </span>
                              ) : matchedWp ? (
                                <button
                                  onClick={() => setSelectedWpId(matchedWp.id)}
                                  className="status-pill status-success text-[10px] flex items-center gap-1"
                                >
                                  <Check size={12} /> {t.mapped}
                                </button>
                              ) : (
                                <span className="status-pill status-warning text-[10px]">{language === 'id' ? 'Belum ada titik' : 'No point yet'}</span>
                              )}
                            </div>
                          );
                        })
                      )}
                    </div>
                  </div>
                </div>
              </div>
            </div>
          ) : (
            <div className="glass-panel p-12 text-center txt-sec">
              <MapIcon size={48} className="mx-auto txt-sec mb-3" />
              <p className="text-base font-semibold txt-main">{t.noMapTitle}</p>
              <p className="text-xs max-w-md mx-auto mt-1 mb-4">{t.noMapHint}</p>
            </div>
          )}
      </div>
    </div>
  );
}
