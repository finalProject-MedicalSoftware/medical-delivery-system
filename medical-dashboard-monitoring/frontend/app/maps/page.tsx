'use client';

import { useCallback, useEffect, useState } from 'react';
import { Map as MapIcon, RefreshCw } from 'lucide-react';
import { PageHeading, RobotArtwork } from '../components/NevoUI';
import MapViewer, { MapMetadata, WaypointItem } from './MapViewer';
import { useApp } from '../components/AppShell';
import { useLanguage } from '../components/LanguageProvider';

type MapRecord = { id: string; kind: string; active: boolean };
type DisplayMap = { metadata: MapMetadata; waypoints: WaypointItem[] };

export default function MapsPage() {
  const { request, telemetry, selectedRobotHasTelemetry, robotFrames, selectedRobotId } = useApp();
  const { dict, language } = useLanguage();
  const t = dict.maps;
  const [display, setDisplay] = useState<DisplayMap | null>(null);
  const [selectedWpId, setSelectedWpId] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);
  const [reload, setReload] = useState(0);

  const refresh = useCallback(() => setReload(value => value + 1), []);
  useEffect(() => {
    const timer = window.setInterval(refresh, 30000);
    return () => window.clearInterval(timer);
  }, [refresh]);

  useEffect(() => {
    let current = true;
    async function load() {
      try {
        const records: MapRecord[] = await request('mappings');
        const active = records.find(map => map.kind === 'ROS' && map.active);
        let next: DisplayMap | null = null;
        if (active) {
          const [metadata, waypoints]: [MapMetadata, WaypointItem[]] = await Promise.all([
            request(`maps/${active.id}/metadata`),
            request(`maps/${active.id}/waypoints`),
          ]);
          if (metadata.active) next = { metadata, waypoints };
        }
        if (!current) return;
        setDisplay(next);
        setSelectedWpId(id => next?.waypoints.some(point => point.id === id) ? id : null);
        setError(false);
      } catch {
        if (!current) return;
        setDisplay(null);
        setError(true);
      } finally {
        if (current) setLoading(false);
      }
    }
    void load();
    return () => { current = false; };
  }, [request, reload]);

  const framePose = robotFrames.find(frame => frame.robot_id === selectedRobotId)?.position;
  // Only plot a robot pose when the telemetry explicitly names the displayed map.
  const robotPose = !telemetry.simulated && selectedRobotHasTelemetry && display && framePose
    && framePose.map_id != null && (framePose.map_id === display.metadata.id
      || framePose.map_id === display.metadata.robotMapId) && typeof framePose.x === 'number'
    && typeof framePose.y === 'number' && typeof framePose.yaw === 'number'
    && [framePose.x, framePose.y, framePose.yaw].every(Number.isFinite)
    ? { x: framePose.x, y: framePose.y, yaw: framePose.yaw } : null;

  return (
    <div className="maps-page space-y-5">
      <PageHeading title={t.title} description={language === 'id' ? 'Penampil peta ROS aktif dan waypoint' : 'Active ROS map and waypoint viewer'}
        actions={<div className="maps-heading-actions">
          <button onClick={refresh} className="btn-secondary flex items-center gap-2"><RefreshCw size={16} />{dict.common.refresh}</button>
          <RobotArtwork variant="head" className="maps-header-art" />
        </div>} />
      {loading && <p role="status" className="txt-sec text-sm">{dict.common.loading}</p>}
      {error && <p role="alert" className="text-error text-sm">{t.loadFail}</p>}
      {!loading && !error && !display && <div className="map-empty"><MapIcon size={32} /><p>{language === 'id' ? 'Belum ada peta ROS aktif.' : 'No active ROS map.'}</p></div>}
      {display && (
        <>
          <div className="maps-overview glass-panel p-4">
            <div className="maps-metadata">
              <h2 className="font-semibold txt-main">{display.metadata.fileName}</h2>
              <p className="txt-sec text-xs">{display.metadata.frameId} {display.metadata.width && display.metadata.height
                ? ` · ${display.metadata.width} × ${display.metadata.height} px` : ''}</p>
            </div>
          </div>
          <div className="grid grid-cols-1 gap-5 lg:grid-cols-12">
            <div className="min-w-0 lg:col-span-8">
              <MapViewer key={display.metadata.id} meta={display.metadata} waypoints={display.waypoints}
                selectedWaypointId={selectedWpId} onSelectWaypoint={point => setSelectedWpId(point?.id ?? null)}
                robotPose={robotPose} />
              {!robotPose && <p className="txt-sec mt-2 text-xs">{language === 'id'
                ? 'Posisi segar yang terikat ke peta ini belum tersedia.'
                : 'A fresh position linked to this map is unavailable.'}</p>}
            </div>
            <section className="glass-panel min-w-0 p-4 lg:col-span-4">
              <h2 className="mb-3 font-semibold txt-main">{t.waypointList} ({display.waypoints.length})</h2>
              {display.waypoints.length === 0 && <p className="txt-sec text-sm">{t.waypointEmpty}</p>}
              <ul className="space-y-1">
                {display.waypoints.map(point => <li key={point.id}>
                  <button type="button" aria-pressed={selectedWpId === point.id} className="btn-ghost w-full text-left break-words"
                    onClick={() => setSelectedWpId(point.id)}>
                    <span className="block font-semibold">{point.name}</span>
                    <span className="block text-xs txt-sec">{[point.room_code, point.bed_id,
                      !point.enabled && (language === 'id' ? 'Nonaktif' : 'Inactive')].filter(Boolean).join(' · ')}</span>
                  </button>
                </li>)}
              </ul>
            </section>
          </div>
        </>
      )}
    </div>
  );
}
