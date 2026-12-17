'use client';

/**
 * /robots — kendali robot via gateway WS (protokol TIFA) melalui BFF:
 * - roster robot dari SSE /api/ws/stream (burst SSE_ROSTER + frame READY/POSITION/BATTERY/ERROR),
 * - teleop hold (tombol + WASD) gaya TIFA: level kecepatan, ramp naik, kirim ulang tiap 150 ms selama ditahan,
 *   ramp turun saat dilepas → POST /api/ws/command {code:'TELEOP',data:{linear,angular}} (fraksi batas gateway),
 * - log ACK/ERROR dari robot. Kontrol mapping berada di halaman Peta & Waypoint.
 * Tanpa useApp().request/telemetry — semua data live dari relay, bukan simulator backend.
 */
import React, { useState, useEffect, useRef } from 'react';
import Link from 'next/link';
import { PageHeading, RobotArtwork } from '../components/NevoUI';
import { useLanguage } from '../components/LanguageProvider';
import { ArrowUp, ArrowDown, ArrowLeft, ArrowRight, ArrowUpLeft, ArrowUpRight, ArrowDownLeft, ArrowDownRight, Square } from 'lucide-react';
import { useApp } from '../components/AppShell';
import { countOnlineRobots, applyBootStatus } from '../lib/robot-roster';
import { csrfHeaders } from '../lib/csrf';
import MappingPanel from './MappingPanel';

type RosterEntry = { robot_id: string; lastCode: string; lastSeen: number; status: string; mode?: string; position: any; battery: number | null; diag?: 'INITIALIZING' | 'READY' | 'FAILED'; initMessage?: string; initSince?: number };
type Vec = { linear: number; angular: number };
type LogItem = { at: number; robot: string; code: string; text: string; bad: boolean };

// Pola TIFA TeleopDpad: ramp naik/turun, kirim ulang selama ditahan (twist_mux robot timeout 0.5 s).
const ACCEL = [0.25, 0.5, 0.75, 1];
const DECEL = [0.75, 0.5, 0.25];
const TICK_MS = 150;
// Fraksi dari batas gateway TELEOP_MAX_LINEAR/ANGULAR. Default pelan untuk uji pertama.
const SPEEDS = { slow: 0.5, normal: 1 } as const;
const LOG_CODES = new Set(['INIT', 'ACK', 'ERROR', 'MAPPING_STATUS', 'MAPPING_DONE', 'GOAL_COMPLETE', 'ROBOT_STUCK', 'EXPRESSION', 'EMERGENCY_STOP', 'ESTOP_RESET']);

function describe(f: any): LogItem {
  const d = f.data || {};
  const text = f.code === 'ACK' ? `${d.command_id ?? '?'} → ${d.status ?? '?'}` :
    f.code === 'ERROR' ? `${d.error_code ?? d.error ?? 'ERROR'}: ${d.error_message ?? d.message ?? ''}` :
    JSON.stringify(Object.fromEntries(Object.entries(d).filter(([k]) => !['robot_id', 'ui_id', 'device_authenticated', 'gatewayReceivedAt', 'gatewayReceiveSequence', 'sessionEpoch', 'freshness', 'sourceTimestamp'].includes(k)))).slice(0, 160);
  const bad = f.code === 'ERROR' || f.code === 'ROBOT_STUCK' || /REJECT|FAIL|MISSING|ERROR/i.test(String(d.status ?? ''));
  return { at: Date.now(), robot: d.robot_id, code: f.code, text, bad };
}

/** Merge frame TIFA uplink ke roster (mirror trackRoster di lib/ws-relay). */
function applyFrame(list: RosterEntry[], f: any): RosterEntry[] {
  const id = f?.data?.robot_id;
  if (typeof id !== 'string' || !id) return list;
  const old = list.find((x) => x.robot_id === id);
  const next: RosterEntry = {
    robot_id: id,
    lastCode: f.code,
    lastSeen: Date.now(),
    status: old?.status || 'UNKNOWN',
    mode: old?.mode,
    position: old?.position ?? null,
    battery: old?.battery ?? null,
    diag: old?.diag,
    initMessage: old?.initMessage,
    initSince: old?.initSince,
  };
  const d = f.data || {};
  if (f.code === 'POSITION') next.position = d;
  if (f.code === 'BATTERY') next.battery = d.battery_percent ?? d.battery ?? null;
  applyBootStatus(next, f.code, d);
  if (next.diag === 'INITIALIZING' && !next.initSince) next.initSince = Date.now();
  if (next.diag !== 'INITIALIZING') next.initSince = undefined;
  if (f.code === 'READY' && next.diag !== 'INITIALIZING' && next.diag !== 'FAILED') next.status = d.status === 'OFFLINE' ? 'OFFLINE' :
    d.device_authenticated === true ? (d.status || 'UNKNOWN') : d.ready === true ? 'READY_UNVERIFIED' : 'UNKNOWN';
  if ((f.code === 'MAPPING_STATUS' || f.code === 'POSITION') && typeof d.mode === 'string') next.mode = d.mode;
  // Kehadiran dari gateway (mirror trackRoster): idle tetap tersambung; putus = OFFLINE.
  if (f.code === 'ROBOT_PRESENCE') {
    if (d.online === false) next.status = 'OFFLINE';
    else if (next.status === 'UNKNOWN' || next.status === 'OFFLINE') next.status = 'CONNECTED';
  }
  // READY hanya dikirim robot saat konek; bila terlewat (mis. dashboard restart), telemetri segar = terhubung.
  if (next.status === 'UNKNOWN' && f.code !== 'READY' && f.code !== 'ERROR') next.status = 'CONNECTED';
  if (f.code === 'READY' && typeof d.mode === 'string') next.mode = d.mode;
  if (f.code === 'MODE' && typeof d.mode === 'string') next.mode = d.mode;
  if (f.code === 'ERROR' && next.diag !== 'FAILED') next.status = d.status === 'OFFLINE' ? 'OFFLINE' : 'ERROR';
  return [...list.filter((x) => x.robot_id !== id), next].sort((a, b) => a.robot_id.localeCompare(b.robot_id));
}

/** Vektor unit per tombol keyboard teleop (W/S maju-mundur, A/D putar, Q/E/Z/C serong). */
const TELEOP_KEYS: Record<string, Vec> = {
  w: { linear: 1, angular: 0 }, s: { linear: -1, angular: 0 },
  a: { linear: 0, angular: 1 }, d: { linear: 0, angular: -1 },
  q: { linear: 1, angular: 1 }, e: { linear: 1, angular: -1 },
  z: { linear: -1, angular: -1 }, c: { linear: -1, angular: 1 },
};

export function RobotControlWorkspace({ mapping = false }: { mapping?: boolean }) {
  const { user, selectedRobotId, selectRobot } = useApp();
  const { dict, language } = useLanguage();
  const t = dict.robots;
  const locale = language === 'id' ? 'id-ID' : 'en-US';

  const [roster, setRoster] = useState<RosterEntry[]>([]);
  const [connected, setConnected] = useState(false);
  const [motionAllowed, setMotionAllowed] = useState(false); // dari server: ALLOW_ROBOT_MOTION (uji robot fisik yang diawasi)
  const relayConnectedRef = useRef(false);
  const [streamError, setStreamError] = useState('');
  const [actionError, setActionError] = useState('');
  const [targetId, setTargetId] = useState('');
  const [sending, setSending] = useState(false);
  const [log, setLog] = useState<LogItem[]>([]);
  // Frame robot diteruskan ke panel mapping saat workspace dipasang di halaman Peta.
  const frameBus = useRef<((f: any) => void) | null>(null);
  const [speed, setSpeed] = useState<keyof typeof SPEEDS>('slow');
  const speedRef = useRef<number>(SPEEDS.slow);
  speedRef.current = SPEEDS[speed];
  // Registry (backend) — robot terdaftar ikut masuk pilihan meski belum online.
  const [registry, setRegistry] = useState<{ robotId: string; name: string }[]>([]);

  useEffect(() => {
    if (selectedRobotId) setTargetId(selectedRobotId);
  }, [selectedRobotId]);

  // SSE roster — gateway dipegang relay BFF; halaman hanya konsumen event.
  useEffect(() => {
    const es = new EventSource('/api/ws/stream?channels=all');
    es.onopen = () => setStreamError('');
    es.onerror = () => { relayConnectedRef.current = false; setConnected(false); setRoster([]); }; // EventSource auto-reconnect sendiri.
    es.onmessage = (ev) => {
      let item: any;
      try { item = JSON.parse(ev.data); } catch { return; }
      if (item?.type === 'SSE_INIT') { relayConnectedRef.current = item.relayConnected === true; setConnected(relayConnectedRef.current); setMotionAllowed(item.motionAllowed === true); if (!relayConnectedRef.current) setRoster([]); setStreamError(''); }
      else if (item?.type === 'SSE_RELAY') { relayConnectedRef.current = item.connected === true; setConnected(relayConnectedRef.current); setRoster(relayConnectedRef.current && Array.isArray(item.robots) ? item.robots : []); }
      else if (item?.type === 'SSE_ROSTER') { if (relayConnectedRef.current) setRoster(Array.isArray(item.robots) ? item.robots : []); }
      else if (item?.code && item.data?.robot_id) {
        if (relayConnectedRef.current) setRoster((cur) => applyFrame(cur, item));
        if (LOG_CODES.has(item.code)) setLog((cur) => [describe(item), ...cur].slice(0, 30));
        frameBus.current?.(item);
      }
      else if (item?.error) setStreamError(item.error);
    };
    return () => es.close();
  }, []);

  // Ambil robot terdaftar sekali saat mount — dropdown target = roster live ∪ registry.
  useEffect(() => {
    fetch('/api/proxy/robots/registry', { credentials: 'include', cache: 'no-store' })
      .then((r) => (r.ok ? r.json() : []))
      .then((data) => setRegistry(Array.isArray(data) ? data : []))
      .catch(() => {}); // registry gagal → fallback roster live saja (ponytail: tanpa retry UI)
  }, []);

  const target = roster.find((r) => r.robot_id === targetId) || null;

  const postCommand = async (code: string, data: Record<string, unknown>, robotId = targetId, quiet = false) => {
    if (!quiet) { setActionError(''); setSending(true); }
    try {
      const payload = { code, data: robotId ? { ...data, robot_id: robotId } : data };
      const res = await fetch('/api/ws/command', {
        method: 'POST',
        headers: { 'content-type': 'application/json', ...csrfHeaders() },
        body: JSON.stringify(payload),
      });
      const body = await res.json().catch(() => ({}));
      if (!res.ok) setActionError(`${t.sendFail}: ${body.error || res.status}`);
      return res.ok;
    } catch {
      if (!quiet) setActionError(`${t.sendFail}: koneksi gateway tidak tersedia`);
      return false;
    } finally {
      if (!quiet) setSending(false);
    }
  };

  // Gerak manual memerlukan relay aktif, robot terpilih, role OPERATOR, dan izin motion dari server.
  // Gateway belum punya kredensial perangkat, jadi gerak hanya dibuka eksplisit lewat ALLOW_ROBOT_MOTION
  // (uji robot fisik yang diawasi). Teleop teknis hanya OPERATOR (baseline peran §8). Robot TIFA menerima
  // TELEOP tanpa syarat mode, jadi bukti status/mode tidak diminta saat dibuka.
  const canMove = motionAllowed && connected && !!target && user?.role?.toUpperCase() === 'OPERATOR';
  // Di halaman Peta teleop hanya ada saat robot dalam mode mapping; di /robots selalu ada.
  const teleopOn = !mapping || /^mapping$/i.test(String(target?.mode ?? ''));
  const canTeleop = canMove && teleopOn;
  const gate = useRef({ canMove: canTeleop, targetId, connected });
  gate.current = { canMove: canTeleop, targetId, connected };

  // ---- teleop: all inputs share one gate and one cancellation path ----
  const held = useRef(new Map<string, Vec>());
  const lastSent = useRef<Vec>({ linear: 0, angular: 0 });
  const activeTarget = useRef<string | null>(null);
  const generation = useRef(0);
  const queue = useRef<Promise<void>>(Promise.resolve());
  const [controlUncertain, setControlUncertain] = useState(false);
  // Tombol arah yang sedang ditekan (klik/sentuh atau WASD) untuk umpan balik visual.
  const [pressed, setPressed] = useState<string[]>([]);
  const syncPressed = () => {
    const next = Array.from(held.current.keys());
    // Hindari render ulang tiap tick ticker bila tidak ada perubahan.
    setPressed((cur) => (cur.length === next.length && cur.every((k, i) => k === next[i]) ? cur : next));
  };
  const sendRef = useRef(postCommand);
  sendRef.current = postCommand;
  const inflight = useRef(0);
  const dir = useRef<Vec>({ linear: 0, angular: 0 }); // arah terakhir yang ditahan (unit)
  const ramp = useRef(0); // indeks ACCEL
  const decel = useRef(-1); // indeks DECEL saat melambat; -1 = tidak melambat
  const enqueue = (vec: Vec, robotId: string, epoch: number) => {
    const moving = vec.linear !== 0 || vec.angular !== 0;
    // Frame gerak dibuang bila antrean menumpuk (jaringan lambat); tick berikutnya mengirim ulang. Nol selalu antre.
    if (moving && inflight.current >= 2) return;
    inflight.current += 1;
    queue.current = queue.current.catch(() => {}).then(async () => {
      if (moving && (epoch !== generation.current || !gate.current.canMove || gate.current.targetId !== robotId || !navigator.onLine)) return;
      if (!moving && (!gate.current.connected || !navigator.onLine)) { setControlUncertain(true); return; }
      const delivered = await sendRef.current('TELEOP', vec, robotId, true);
      if (!moving) setControlUncertain(!delivered);
    }).catch(() => { setControlUncertain(true); }).finally(() => { inflight.current -= 1; });
  };
  const sendMoving = (v: Vec, factor: number) => {
    const vec = { linear: +(v.linear * factor).toFixed(3), angular: +(v.angular * factor).toFixed(3) };
    lastSent.current = vec;
    if (activeTarget.current) enqueue(vec, activeTarget.current, generation.current);
  };
  const stop = (force = false) => {
    const robotId = activeTarget.current;
    const hadMotion = held.current.size > 0 || lastSent.current.linear !== 0 || lastSent.current.angular !== 0;
    held.current.clear();
    syncPressed();
    lastSent.current = { linear: 0, angular: 0 };
    dir.current = { linear: 0, angular: 0 };
    ramp.current = 0;
    decel.current = -1;
    activeTarget.current = null;
    generation.current += 1;
    if (robotId && (hadMotion || force)) enqueue({ linear: 0, angular: 0 }, robotId, generation.current);
    else if (force && gate.current.connected && gate.current.targetId && navigator.onLine) {
      enqueue({ linear: 0, angular: 0 }, gate.current.targetId, generation.current);
    }
  };
  const stopRef = useRef(stop);
  stopRef.current = stop;
  const addVec = (id: string, v: Vec) => {
    if (!gate.current.canMove || !gate.current.targetId || !navigator.onLine || document.hidden) return;
    if (!activeTarget.current) activeTarget.current = gate.current.targetId;
    held.current.set(id, v);
    syncPressed();
  };
  const removeVec = (id: string) => {
    if (!held.current.has(id)) return;
    held.current.delete(id);
    syncPressed();
    if (held.current.size > 0) return;
    // Lepas semua tombol: ramp turun di ticker lalu nol (pola TIFA). Stop/E-stop/blur tetap langsung nol.
    if (lastSent.current.linear !== 0 || lastSent.current.angular !== 0) decel.current = 0;
    else stopRef.current();
  };

  useEffect(() => {
    if (activeTarget.current && (!canTeleop || activeTarget.current !== targetId)) stopRef.current();
  }, [canTeleop, targetId]);

  useEffect(() => {
    // QWE/ASD/ZC: serong = maju/mundur sambil belok (robot diferensial, tanpa geser samping).
    // Mundur-kiri (Z) = angular negatif agar badan bergerak ke kiri-belakang (konvensi teleop_twist_keyboard).
    const VECS = TELEOP_KEYS;
    const KEYS = Object.keys(VECS);
    const typing = (e: KeyboardEvent) => {
      const el = e.target as HTMLElement | null;
      return !!el && (el.tagName === 'INPUT' || el.tagName === 'SELECT' || el.tagName === 'TEXTAREA' || el.isContentEditable);
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.repeat || typing(e)) return;
      const k = e.key.toLowerCase();
      if (KEYS.includes(k)) addVec(k, VECS[k]);
    };
    const onUp = (e: KeyboardEvent) => {
      const k = e.key.toLowerCase();
      if (KEYS.includes(k)) removeVec(k);
    };
    window.addEventListener('keydown', onKey);
    window.addEventListener('keyup', onUp);
    const onBlur = () => stopRef.current();
    const onVisibility = () => { if (document.hidden) stopRef.current(); };
    window.addEventListener('blur', onBlur);
    document.addEventListener('visibilitychange', onVisibility);
    // Ticker 150 ms: selama ditahan kirim ulang vektor ber-ramp (robot berhenti sendiri bila frame berhenti datang);
    // setelah dilepas kirim ramp turun lalu nol.
    const timer = setInterval(() => {
      if (!gate.current.canMove || !navigator.onLine || document.hidden) { stopRef.current(); return; }
      if (!activeTarget.current) return;
      const cur: Vec = { linear: 0, angular: 0 };
      for (const v of held.current.values()) { cur.linear += v.linear; cur.angular += v.angular; }
      cur.linear = Math.max(-1, Math.min(1, cur.linear));
      cur.angular = Math.max(-1, Math.min(1, cur.angular));
      const level = speedRef.current;
      if (cur.linear !== 0 || cur.angular !== 0) {
        decel.current = -1;
        if (cur.linear !== dir.current.linear || cur.angular !== dir.current.angular) { dir.current = cur; ramp.current = 0; }
        else ramp.current = Math.min(ramp.current + 1, ACCEL.length - 1);
        sendMoving(cur, level * ACCEL[ramp.current]);
        return;
      }
      if (decel.current >= 0) {
        const steps = DECEL.filter((s) => s < ACCEL[ramp.current]);
        if (decel.current < steps.length) { sendMoving(dir.current, level * steps[decel.current]); decel.current += 1; return; }
        stopRef.current();
      }
    }, TICK_MS);
    return () => {
      window.removeEventListener('keydown', onKey);
      window.removeEventListener('keyup', onUp);
      window.removeEventListener('blur', onBlur);
      document.removeEventListener('visibilitychange', onVisibility);
      clearInterval(timer);
      stopRef.current();
    };
  }, []);

  const statusClass = (s: string) =>
    s === 'READY' || s === 'IDLE' || s === 'CHARGING'
      ? 'status-success'
      : s === 'ERROR' || s === 'OFFLINE' || s === 'BOOT_FAILED'
        ? 'status-danger'
        : 'status-warning';

  const avgBattery = roster.reduce((sum, r) => sum + Number(r.battery ?? 0), 0) / Math.max(roster.length, 1);
  const onlineCount = countOnlineRobots(connected, roster);
  const pos = target?.position && Number.isFinite(Number(target.position?.x)) ? target.position : null;
  const visibleLog = targetId ? log.filter((l) => l.robot === targetId) : log;

  // Tombol hold: pointerdown mulai, lepas/batal/keluar area = stop (via removeVec).
  const KEY_OF: Record<string, string> = {
    forward: 'w', reverse: 's', left: 'a', right: 'd',
    'forward-left': 'q', 'forward-right': 'e', 'reverse-left': 'z', 'reverse-right': 'c',
  };
  const holdBtn = (id: string, Icon: React.ElementType, v: Vec) => (
    <button
      key={id}
      type="button"
      aria-pressed={pressed.includes(id) || pressed.includes(KEY_OF[id])}
      className={`btn-secondary inline-flex items-center gap-1 text-xs ${pressed.includes(id) || pressed.includes(KEY_OF[id]) ? 'is-pressed' : ''}`}
      disabled={!canMove}
      style={{ touchAction: 'none' }}
      onPointerDown={(e) => { e.currentTarget.setPointerCapture(e.pointerId); addVec(id, v); }}
      onPointerUp={() => removeVec(id)}
      onPointerLeave={() => removeVec(id)}
      onPointerCancel={() => removeVec(id)}
      onLostPointerCapture={() => removeVec(id)}
      aria-label={id}
    >
      {React.createElement(Icon, { size: 14 })} {KEY_OF[id]?.toUpperCase() ?? id}
    </button>
  );

  return (
    <div className={mapping ? 'robot-mapping-workspace space-y-4' : 'robots-page space-y-5'}>
      {!mapping && <PageHeading title={t.title} description={t.subtitle} actions={<span className={`status-pill ${statusClass(target?.status || '')}`}>{target?.mode ? `${target.mode} · ` : ''}{target?.status || dict.common.unknown}</span>} />}
      {!mapping && <nav aria-label="Halaman teknis robot" className="flex flex-wrap gap-3 text-sm">
        <Link href="/robots/registry" className="text-accent hover:underline">Registri Robot</Link>
        <Link href="/tracking" className="text-accent hover:underline">Status teknis robot</Link>
      </nav>}
      <section className={`glass-panel robots-workspace p-4 md:p-5 ${mapping ? 'is-mapping' : ''}`}>
        {mapping && <h2 className="section-title">Mapping robot dan penandaan titik</h2>}
        <div className="flex items-center justify-between gap-3 flex-wrap">
          <div className="flex items-center gap-2 min-w-0">
            <label className="text-xs txt-sec shrink-0" htmlFor="robot-target">{t.targetRobot}</label>
            <select
              id="robot-target"
              className="bg-input border border-border-base rounded-xl px-3 py-2 text-sm txt-main"
              value={targetId}
              onChange={(e) => { setTargetId(e.target.value); if (e.target.value) selectRobot(e.target.value); }}
            >
              <option value="">— {t.none}</option>
              {roster.map((r) => (
                <option key={r.robot_id} value={r.robot_id}>{r.robot_id}</option>
              ))}
              {registry
                .filter((x) => !roster.some((r) => r.robot_id === x.robotId))
                .map((x) => (
                  <option key={x.robotId} value={x.robotId}>{x.robotId} — {dict.common.offline}</option>
                ))}
            </select>
          </div>
          <span className="text-xs txt-sec">{targetId || t.none}</span>
        </div>

        {target?.status === 'INITIALIZING' && (
          <p role="status" className="rounded-xl bg-warning/10 text-warning p-3 text-xs">
            Robot sedang persiapan (boot ROS + cek sensor){target.initSince ? ` · ${Math.max(0, Math.round((Date.now() - target.initSince) / 1000))} dtk` : ''}
            {target.initMessage ? ` — ${target.initMessage}` : ''}. Tunggu status READY sebelum mengendalikan robot.
          </p>
        )}
        {target?.status === 'BOOT_FAILED' && (
          <p role="alert" className="rounded-xl bg-error/10 text-error p-3 text-xs">
            Robot gagal siap{target.initMessage ? `: ${target.initMessage}` : ''}. Periksa sensor/servis robot lalu nyalakan ulang.
          </p>
        )}
        <dl className="grid grid-cols-2 md:grid-cols-4 gap-3 text-sm">
          <div className="bg-elevated rounded-xl p-3 border border-border-base">
            <dt className="txt-sec text-xs">{t.fleetAvgBattery}</dt>
            <dd className="font-mono txt-main mt-1">{target?.battery != null ? `${target.battery}%` : '—'}</dd>
            {target?.battery != null && (
              <dd className="mt-2">
                <div className="battery-track" role="meter" aria-valuenow={Math.round(target.battery)} aria-valuemin={0} aria-valuemax={100} aria-label={t.fleetAvgBattery}>
                  <div
                    className={`battery-fill ${target.battery <= 20 ? 'low' : target.battery <= 40 ? 'mid' : ''}`}
                    style={{ width: `${Math.min(100, Math.max(0, target.battery))}%` }}
                  />
                </div>
              </dd>
            )}
          </div>
          <div className="bg-elevated rounded-xl p-3 border border-border-base">
            <dt className="txt-sec text-xs">{dict.header.pose}</dt>
            <dd className="font-mono text-xs txt-main mt-1">{pos ? `(${Number(pos.x).toFixed(2)}, ${Number(pos.y).toFixed(2)})` : '—'}</dd>
          </div>
          <div className="bg-elevated rounded-xl p-3 border border-border-base">
            <dt className="txt-sec text-xs">{t.lastSeen}</dt>
            <dd className="font-mono text-xs txt-main mt-1">{target?.lastSeen ? new Date(target.lastSeen).toLocaleTimeString(locale) : '—'}</dd>
          </div>
          <div className="bg-elevated rounded-xl p-3 border border-border-base">
            <dt className="txt-sec text-xs">Frame terakhir</dt>
            <dd className="font-mono text-xs txt-main mt-1">{target?.lastCode || '—'}</dd>
          </div>
        </dl>

        <div className="robot-control-grid">{!mapping && <figure className="robot-preview"><RobotArtwork variant="fullbody" /><figcaption>{language === 'id' ? 'Ilustrasi desain robot NEVO · bukan video langsung. Feed kamera belum tersedia.' : 'NEVO design illustration · not a live video. Camera feed unavailable.'}</figcaption></figure>}{/* Teleop: tombol hold + WASD */}
        {teleopOn && <div className="robot-control-panel glass-panel p-5 space-y-3">
          <h2 className="section-title">Teleop (Manual)</h2>
          {!connected && <p role="status" className="rounded-xl bg-warning/10 text-warning p-3 text-xs">{language === 'id' ? 'Koneksi robot belum tersedia. Periksa Pengaturan Sistem sebelum mengendalikan robot.' : 'Robot connection unavailable. Check System Settings before controlling the robot.'}</p>}
          {connected && targetId && !canMove && <p role="status" className="rounded-xl bg-warning/10 text-warning p-3 text-xs">{language === 'id' ? 'Gerak manual diblokir sampai autentikasi perangkat tersedia. Status koneksi bukan bukti READY.' : 'Manual movement is blocked until device authentication is available. Connection is not proof of READY.'}</p>}
          {controlUncertain && <p role="alert" className="rounded-xl bg-error/10 text-error p-3 text-xs">{language === 'id' ? 'Koneksi terputus saat kendali aktif. Gerakan lokal dihentikan, tetapi penghentian robot belum dapat dipastikan. Periksa robot sebelum melanjutkan.' : 'Connection lost during control. Local motion stopped, but robot stop is unconfirmed. Check the robot before continuing.'}</p>}
          {streamError && <p className="text-xs text-error">SSE: {streamError} — periksa Pengaturan Sistem.</p>}
          {actionError && <p className="text-xs text-error">{actionError}</p>}
          <div className="direction-pad">
            {holdBtn('forward-left', ArrowUpLeft, TELEOP_KEYS.q)}
            {holdBtn('forward', ArrowUp, TELEOP_KEYS.w)}
            {holdBtn('forward-right', ArrowUpRight, TELEOP_KEYS.e)}
            {holdBtn('left', ArrowLeft, TELEOP_KEYS.a)}
            <button type="button" aria-label="Stop" className="btn-secondary" disabled={!connected || !targetId} onClick={() => stopRef.current(true)}><Square size={24} fill="currentColor" />Stop</button>
            {holdBtn('right', ArrowRight, TELEOP_KEYS.d)}
            {holdBtn('reverse-left', ArrowDownLeft, TELEOP_KEYS.z)}
            {holdBtn('reverse', ArrowDown, TELEOP_KEYS.s)}
            {holdBtn('reverse-right', ArrowDownRight, TELEOP_KEYS.c)}
          </div>
          <div className="flex items-center gap-2 flex-wrap" role="group" aria-label="Kecepatan teleop">
            <span className="text-xs txt-sec">Kecepatan</span>
            {(['slow', 'normal'] as const).map((k) => (
              <button key={k} type="button" aria-pressed={speed === k} className={`text-xs ${speed === k ? 'btn-primary' : 'btn-secondary'}`} onClick={() => setSpeed(k)}>
                {k === 'slow' ? 'Pelan (50%)' : 'Normal (100%)'}
              </button>
            ))}
          </div>
          <p className="text-[11px] txt-sec">{t.wasdHint} · 100% = batas gateway TELEOP_MAX_LINEAR/ANGULAR.</p>
        </div>}

        </div>
        {mapping && (
          <MappingPanel targetId={targetId} targetMode={target?.mode} targetStatus={target?.status} canMove={canMove} sending={sending}
            send={(code, data) => postCommand(code, data)} frameBus={frameBus} />
        )}
        <div className="robot-replies space-y-3">
          <div>
            <p className="text-xs font-semibold txt-main mb-1">Balasan robot {targetId ? `(${targetId})` : ''}</p>
            <ul className="text-[11px] font-mono max-h-48 overflow-y-auto bg-elevated border border-border-base rounded-xl p-2 space-y-0.5" aria-live="polite">
              {visibleLog.length === 0 ? <li className="txt-sec">Belum ada balasan robot.</li> : visibleLog.map((l, i) => (
                <li key={`${l.at}-${i}`} className={l.bad ? 'text-error' : 'txt-main'}>
                  <span className="txt-sec">{new Date(l.at).toLocaleTimeString(locale)}</span> {l.code} {l.text}
                </li>
              ))}
            </ul>
          </div>
        </div>
      </section>

      {!mapping && <div className="grid grid-cols-2 md:grid-cols-3 gap-3" role="group" aria-label={t.fleetTotal}>
        {[
          { label: t.fleetTotal, value: String(roster.length), cls: 'txt-main' },
          { label: t.fleetOnline, value: String(onlineCount), cls: 'text-success' },
          { label: t.fleetAvgBattery, value: `${avgBattery.toFixed(0)}%`, cls: roster.some((r) => (r.battery ?? 100) <= 20) ? 'text-error' : 'txt-main' },
        ].map((kpi) => (
          <div key={kpi.label} className="glass-panel p-3">
            <p className="text-xs txt-sec">{kpi.label}</p>
            <p className={`text-xl font-bold tabular-nums mt-1 ${kpi.cls}`}>{kpi.value}</p>
          </div>
        ))}
      </div>}

      {!mapping && <section className="glass-panel divide-y divide-border-base">
        {roster.length === 0 ? (
          <div className="px-4 py-3 text-sm txt-sec">{t.none}</div>
        ) : roster.map((r) => (
          <div key={r.robot_id} className="px-4 py-3 flex items-center justify-between gap-3">
            <div className="flex items-center gap-2 min-w-0">
              <span className="font-mono text-sm txt-main shrink-0">{r.robot_id}</span>
              <span className="text-xs txt-sec shrink-0">{r.lastCode}</span>
            </div>
            <div className="flex items-center gap-2 shrink-0">
              <span className="font-mono text-xs txt-sec">{r.battery != null ? `${r.battery}%` : '—'}</span>
              <span className={`status-pill ${statusClass(r.status)}`}>{r.status}</span>
            </div>
          </div>
        ))}
      </section>}
    </div>
  );
}

