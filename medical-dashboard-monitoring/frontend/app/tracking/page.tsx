'use client';

import React, { useState, useEffect } from 'react';
import { PageHeading, RobotArtwork } from '../components/NevoUI';
import { useApp } from '../components/AppShell';
import { useLanguage } from '../components/LanguageProvider';
import { formatBatteryVoltage } from '../lib/robot-roster';
import MapViewer, { MapMetadata, WaypointItem } from '../maps/MapViewer';
import {
  Activity, Radio, AlertTriangle, Terminal, Wifi, Navigation,
} from 'lucide-react';

export default function TrackingPage() {
  const { telemetry, request, wsConnected, missionEvents, selectedRobotConnected, selectedRobotHasTelemetry, selectedRobotId, robotFrames } = useApp();
  const { dict, language } = useLanguage();
  const t = dict.tracking;
  const voltage = robotFrames.find(entry => entry.robot_id === selectedRobotId)?.batteryVoltage;

  const [activeMap, setActiveMap] = useState<MapMetadata | null>(null);
  const [waypoints, setWaypoints] = useState<WaypointItem[]>([]);
  const [eventLogs, setEventLogs] = useState<string[]>([]);
  const seenEvents = React.useRef(new Set<string>());
  const isStale = selectedRobotConnected && !selectedRobotHasTelemetry;
  const frame = robotFrames.find(entry => entry.robot_id === selectedRobotId);
  const position = frame?.position;
  const pose = !selectedRobotHasTelemetry ? null : telemetry.simulated ? telemetry.pose
    : position && typeof position.x === 'number' && typeof position.y === 'number' && typeof position.yaw === 'number'
      && [position.x, position.y, position.yaw].every(Number.isFinite)
      ? { x: position.x, y: position.y, yaw: position.yaw } : null;
  const robotPose = telemetry.simulated || (position?.map_id != null &&
    (position.map_id === activeMap?.id || position.map_id === activeMap?.robotMapId)) ? pose : null;
  const mode = telemetry.simulated ? telemetry.mode : frame?.mode || dict.common.unknown;
  const status = telemetry.simulated ? telemetry.status : frame?.status || dict.common.unknown;


  useEffect(() => {
    request('mappings')
      .then(async (mappings: any[]) => {
        const ros = mappings.find((m) => m.kind === 'ROS' && m.active);
        if (ros) {
          const meta = await request(`maps/${ros.id}/metadata`);
          setActiveMap(meta);
          const wps = await request(`maps/${ros.id}/waypoints`);
          setWaypoints(wps);
        }
      })
      .catch(() => {});
  }, [request]);

  useEffect(() => {
    for (const event of missionEvents) {
      const key = event.eventId || `${event.missionId || ''}:${event.status}:${event.timestamp || ''}`;
      if (seenEvents.current.has(key)) continue;
      seenEvents.current.add(key);
      const time = event.timestamp ? new Date(event.timestamp).toLocaleTimeString() : new Date().toLocaleTimeString();
      const line = `[${time}] [${event.status}] ${event.message || ''} (${event.progress || 0}%)`;
      setEventLogs((prev) => [line, ...prev.slice(0, 40)]);
    }
  }, [missionEvents]);

  return (
    <div className="space-y-6">
      <PageHeading title={t.title} description={t.subtitle} actions={<div className="flex gap-2">{telemetry.simulated && <span className="status-pill status-warning">{dict.common.simulated}</span>}{isStale && <span role="status" className="status-pill status-danger">{t.stale}</span>}{!wsConnected && <span role="status" className="status-pill status-warning">{dict.common.disconnected}</span>}</div>} />

      {/* Canvas & HUD */}
      <div className="tracking-layout grid grid-cols-1 lg:grid-cols-12 gap-6">
        <div className="tracking-map lg:col-span-8 space-y-4">
          {activeMap ? (
            <MapViewer
              meta={activeMap}
              waypoints={waypoints}
              selectedWaypointId={null}
              onSelectWaypoint={() => {}}
              onPickCoordinate={() => {}}
              robotPose={robotPose}
            />
          ) : (
            <div className="map-empty">
              <Navigation className="txt-sec mx-auto mb-3" size={32} />
              <p className="font-semibold txt-main">{t.noMap}</p>
              <p className="text-xs txt-sec mt-1">{dict.maps.noActiveMap}</p>
            </div>
          )}
        </div>

        <div className="lg:col-span-4 min-w-0">
          {/* Pose card */}
          <section className="glass-panel tracking-panel p-5 space-y-3">
            <div className="tracking-identity"><RobotArtwork variant="head" /><div><strong>{telemetry.name || telemetry.robotId || 'NEVO'}</strong><span className="status-pill status-info">{selectedRobotConnected ? mode : dict.common.noData}</span></div></div>
            {pose ? <>
            <div className="grid grid-cols-2 gap-3 text-xs">
              <div className="bg-elevated p-3 rounded-xl border border-base">
                <span className="text-[10px] txt-sec block mb-0.5">X</span>
                <span className="font-mono text-base font-bold txt-main">{pose.x.toFixed(3)}</span>
              </div>
              <div className="bg-elevated p-3 rounded-xl border border-base">
                <span className="text-[10px] txt-sec block mb-0.5">Y</span>
                <span className="font-mono text-base font-bold txt-main">{pose.y.toFixed(3)}</span>
              </div>
              <div className="bg-elevated p-3 rounded-xl border border-base">
                <span className="text-[10px] txt-sec block mb-0.5">Yaw</span>
                <span className="font-mono text-base font-bold txt-accent">
                  {pose.yaw.toFixed(2)} rad
                </span>
                <span className="text-[10px] txt-sec block">
                  ({Math.round((pose.yaw * 180) / Math.PI)}°)
                </span>
              </div>
              <div className="bg-elevated p-3 rounded-xl border border-base">
                <span className="text-[10px] txt-sec block mb-0.5">{t.speed}</span>
                <span className="font-mono text-base font-bold txt-main">{telemetry.simulated ? `${telemetry.speed.toFixed(2)} m/s` : '—'}</span>
              </div>
            </div>
            <div className="p-3 bg-elevated/50 rounded-xl border border-base space-y-1.5 text-xs">
              <div className="flex justify-between">
                <span className="txt-sec">{t.status}:</span>
                <strong className={`font-mono ${status === 'NAVIGATING' ? 'text-info animate-pulse' : 'text-success'}`}>
                  {status}
                </strong>
              </div>
              <div className="flex justify-between">
                <span className="txt-sec">{dict.common.mode}:</span>
                <strong className="txt-main">{mode}</strong>
              </div>
            </div>
            </> : <p className="p-6 txt-sec text-sm text-center">{dict.common.noData}</p>}
          <div className="flex justify-between gap-2 py-2">
            <span className="txt-sec">{language === 'id' ? 'Voltase baterai' : 'Battery voltage'}</span>
            <strong className="font-mono txt-main">{formatBatteryVoltage(telemetry.simulated ? null : voltage, language === 'id' ? 'id-ID' : 'en-US')}</strong>
          </div>
          {/* Event console */}
          <div className="tracking-events pt-5 space-y-3 flex flex-col min-h-[220px]">
            <div className="flex items-center justify-between pb-2 border-b border-base">
              <h3 className="font-bold text-xs txt-main flex items-center gap-2">
                <Terminal size={14} className="text-accent" />
                {t.eventLog}
              </h3>
            </div>
            <div className="flex-1 overflow-y-auto font-mono text-[11px] space-y-1.5 pr-1">
              {eventLogs.length === 0 ? (
                <p className="txt-sec italic py-6 text-center">{t.noEvents}</p>
              ) : (
                eventLogs.map((logLine, idx) => (
                  <div key={idx} className="p-1.5 bg-elevated/60 rounded border border-base leading-tight txt-main">
                    {logLine}
                  </div>
                ))
              )}
            </div>
          </div>
          </section>
        </div>
      </div>
    </div>
  );
}
