'use client';

/**
 * /robots — kendali robot via gateway WS (protokol TIFA) melalui BFF:
 * - roster robot dari SSE /api/ws/stream (burst SSE_ROSTER + frame READY/POSITION/BATTERY/ERROR),
 * - teleop hold (tombol + WASD) gaya TIFA: level kecepatan, ramp naik, kirim ulang tiap 150 ms selama ditahan,
 *   ramp turun saat dilepas → POST /api/ws/command {code:'TELEOP',data:{linear,angular}} (fraksi batas gateway),
 * - kontrol mapping dengan payload robot (status/goal_name/map_name) + MAP_SELECTED (map_id integer),
 * - log ACK/ERROR/MAPPING_STATUS dari robot, Reset E-stop (OPERATOR).
 * Tanpa useApp().request/telemetry — semua data live dari relay, bukan simulator backend.
 */
import React, { useState, useEffect, useRef } from 'react';
import Link from 'next/link';
import { PageHeading, RobotArtwork } from '../components/NevoUI';
import { useLanguage } from '../components/LanguageProvider';
import { ArrowUp, ArrowDown, ArrowLeft, ArrowRight, Square } from 'lucide-react';
import { useApp } from '../components/AppShell';
import { countOnlineRobots } from '../lib/robot-roster';
import { csrfHeaders } from '../lib/csrf';

type RosterEntry = { robot_id: string; lastCode: string; lastSeen: number; status: string; mode?: string; position: any; battery: number | null };
type Vec = { linear: number; angular: number };
type LogItem = { at: number; robot: string; code: string; text: string; bad: boolean };
type Room = { roomCode: string; name?: string; beds?: { id?: string; label?: string; name?: string }[] };

// Pola TIFA TeleopDpad: ramp naik/turun, kirim ulang selama ditahan (twist_mux robot timeout 0.5 s).
const ACCEL = [0.25, 0.5, 0.75, 1];
const DECEL = [0.75, 0.5, 0.25];
const TICK_MS = 150;
// Fraksi dari batas gateway TELEOP_MAX_LINEAR/ANGULAR. Default pelan untuk uji pertama.
const SPEEDS = { slow: 0.5, normal: 1 } as const;
const LOG_CODES = new Set(['ACK', 'ERROR', 'MAPPING_STATUS', 'MAPPING_DONE', 'GOAL_COMPLETE', 'ROBOT_STUCK', 'EXPRESSION']);
const NAME_RE = /^[A-Za-z0-9_.-]{1,60}$/;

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
  };
  const d = f.data || {};
  if (f.code === 'POSITION') next.position = d;
  if (f.code === 'BATTERY') next.battery = d.battery_percent ?? d.battery ?? null;
  if (f.code === 'READY') next.status = d.status === 'OFFLINE' ? 'OFFLINE' :
    d.device_authenticated === true ? (d.status || 'UNKNOWN') : d.ready === true ? 'READY_UNVERIFIED' : 'UNKNOWN';
  if (f.code === 'MAPPING_STATUS' && typeof d.mode === 'string') next.mode = d.mode;
  if (f.code === 'READY' && typeof d.mode === 'string') next.mode = d.mode;
  if (f.code === 'MODE' && typeof d.mode === 'string') next.mode = d.mode;
  if (f.code === 'ERROR') next.status = d.status === 'OFFLINE' ? 'OFFLINE' : 'ERROR';
  return [...list.filter((x) => x.robot_id !== id), next].sort((a, b) => a.robot_id.localeCompare(b.robot_id));
}

export default function RobotsPage() {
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
  const [mapId, setMapId] = useState('');
  const [sending, setSending] = useState(false);
  const [log, setLog] = useState<LogItem[]>([]);
  const [rooms, setRooms] = useState<Room[]>([]);
  const [flagRoom, setFlagRoom] = useState('');
  const [flagBed, setFlagBed] = useState('');
  const [flagName, setFlagName] = useState('');
  const [mapName, setMapName] = useState('');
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
    // Ruang/bed SIMRS untuk menamai titik flag saat mapping (label "RUANG:BED" dipetakan backend saat unggah).
    fetch('/api/proxy/rooms', { credentials: 'include', cache: 'no-store' })
      .then((r) => (r.ok ? r.json() : []))
      .then((data) => setRooms(Array.isArray(data) ? data.filter((x: Room) => x?.roomCode) : []))
      .catch(() => {});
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
    } finally {
      if (!quiet) setSending(false);
    }
  };

  // Manual movement needs affirmative relay, target, role and robot mode evidence.
  // An absent/unknown mode is intentionally treated as unsafe.
  // Gateway belum punya kredensial perangkat, jadi gerak hanya dibuka eksplisit lewat ALLOW_ROBOT_MOTION
  // (uji robot fisik yang diawasi). Teleop teknis hanya OPERATOR (baseline peran §8). Robot TIFA menerima
  // TELEOP tanpa syarat mode, jadi bukti status/mode tidak diminta saat dibuka.
  const canMove = motionAllowed && connected && !!target && user?.role?.toUpperCase() === 'OPERATOR';
  const gate = useRef({ canMove, targetId, connected });
  gate.current = { canMove, targetId, connected };

  // ---- teleop: all inputs share one gate and one cancellation path ----
  const held = useRef(new Map<string, Vec>());
  const lastSent = useRef<Vec>({ linear: 0, angular: 0 });
  const activeTarget = useRef<string | null>(null);
  const generation = useRef(0);
  const queue = useRef<Promise<void>>(Promise.resolve());
  const [controlUncertain, setControlUncertain] = useState(false);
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
      if (!moving && !delivered) setControlUncertain(true);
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
  };
  const removeVec = (id: string) => {
    if (!held.current.has(id)) return;
    held.current.delete(id);
    if (held.current.size > 0) return;
    // Lepas semua tombol: ramp turun di ticker lalu nol (pola TIFA). Stop/E-stop/blur tetap langsung nol.
    if (lastSent.current.linear !== 0 || lastSent.current.angular !== 0) decel.current = 0;
    else stopRef.current();
  };

  useEffect(() => {
    if (activeTarget.current && (!canMove || activeTarget.current !== targetId)) stopRef.current();
  }, [canMove, targetId]);

  useEffect(() => {
    const KEYS = ['w', 's', 'a', 'd'];
    const VECS: Record<string, Vec> = {
      w: { linear: 1, angular: 0 }, s: { linear: -1, angular: 0 },
      a: { linear: 0, angular: 1 }, d: { linear: 0, angular: -1 },
    };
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
      : s === 'ERROR' || s === 'OFFLINE'
        ? 'status-danger'
        : 'status-warning';

  const avgBattery = roster.reduce((sum, r) => sum + Number(r.battery ?? 0), 0) / Math.max(roster.length, 1);
  const onlineCount = countOnlineRobots(connected, roster);
  const pos = target?.position && Number.isFinite(Number(target.position?.x)) ? target.position : null;
  const flagGoal = flagRoom ? (flagBed ? `${flagRoom}:${flagBed}` : flagRoom) : (NAME_RE.test(flagName.trim()) ? flagName.trim() : '');
  const visibleLog = targetId ? log.filter((l) => l.robot === targetId) : log;
  const isOperator = user?.role?.toUpperCase() === 'OPERATOR';

  // Tombol hold: pointerdown mulai, lepas/batal/keluar area = stop (via removeVec).
  const holdBtn = (id: string, Icon: React.ElementType, v: Vec) => (
    <button
      key={id}
      type="button"
      className="btn-secondary inline-flex items-center gap-1 text-xs"
      disabled={!canMove}
      style={{ touchAction: 'none' }}
      onPointerDown={(e) => { e.currentTarget.setPointerCapture(e.pointerId); addVec(id, v); }}
      onPointerUp={() => removeVec(id)}
      onPointerLeave={() => removeVec(id)}
      onPointerCancel={() => removeVec(id)}
      onLostPointerCapture={() => removeVec(id)}
      aria-label={id}
    >
      {React.createElement(Icon, { size: 14 })} {id}
    </button>
  );

  return (
    <div className="robots-page space-y-5">
      <PageHeading title={t.title} description={t.subtitle} actions={<span className={`status-pill ${statusClass(target?.status || '')}`}>{target?.mode ? `${target.mode} · ` : ''}{target?.status || dict.common.unknown}</span>} />
      <nav aria-label="Halaman teknis robot" className="flex flex-wrap gap-3 text-sm">
        <Link href="/robots/registry" className="text-accent hover:underline">Registri Robot</Link>
        <Link href="/tracking" className="text-accent hover:underline">Status teknis robot</Link>
      </nav>
      <section className="glass-panel robots-workspace p-4 md:p-5">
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
            <dt className="txt-sec text-xs">Frame</dt>
            <dd className="font-mono text-xs txt-main mt-1">{target?.lastCode || '—'}</dd>
          </div>
        </dl>

        <div className="robot-control-grid"><figure className="robot-preview"><RobotArtwork variant="fullbody" /><figcaption>{language === 'id' ? 'Ilustrasi desain robot NEVO · bukan video langsung. Feed kamera belum tersedia.' : 'NEVO design illustration · not a live video. Camera feed unavailable.'}</figcaption></figure>        {/* Teleop: tombol hold + WASD, kombinasi dikirim 10Hz oleh ticker */}
        <div className="robot-control-panel glass-panel p-5 space-y-3">
          <h2 className="section-title">Teleop (Manual)</h2>
          {!connected && <p role="status" className="rounded-xl bg-warning/10 text-warning p-3 text-xs">{language === 'id' ? 'Koneksi robot belum tersedia. Periksa Pengaturan Sistem sebelum mengendalikan robot.' : 'Robot connection unavailable. Check System Settings before controlling the robot.'}</p>}
          {connected && targetId && !canMove && <p role="status" className="rounded-xl bg-warning/10 text-warning p-3 text-xs">{language === 'id' ? 'Gerak manual diblokir sampai autentikasi perangkat tersedia. Status koneksi bukan bukti READY.' : 'Manual movement is blocked until device authentication is available. Connection is not proof of READY.'}</p>}
          {controlUncertain && <p role="alert" className="rounded-xl bg-error/10 text-error p-3 text-xs">{language === 'id' ? 'Koneksi terputus saat kendali aktif. Gerakan lokal dihentikan, tetapi penghentian robot belum dapat dipastikan. Periksa robot sebelum melanjutkan.' : 'Connection lost during control. Local motion stopped, but robot stop is unconfirmed. Check the robot before continuing.'}</p>}
          {streamError && <p className="text-xs text-error">SSE: {streamError} — periksa Pengaturan Sistem.</p>}
          {actionError && <p className="text-xs text-error">{actionError}</p>}
          <div className="direction-pad">
            {holdBtn('forward', ArrowUp, { linear: 1, angular: 0 })}
            {holdBtn('left', ArrowLeft, { linear: 0, angular: 1 })}
            {holdBtn('right', ArrowRight, { linear: 0, angular: -1 })}
            {holdBtn('reverse', ArrowDown, { linear: -1, angular: 0 })}
            <button type="button" aria-label="Stop" className="btn-secondary" disabled={!connected || !targetId} onClick={() => stopRef.current(true)}><Square size={24} fill="currentColor" />Stop</button>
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
          {isOperator && (
            <div className="flex items-center gap-2 flex-wrap border-t border-border-base pt-3">
              <button type="button" className="btn-secondary text-xs" disabled={!canMove || sending} onClick={() => postCommand('ESTOP_RESET', {})}>Reset E-stop</button>
              <span className="text-[11px] txt-sec">Pastikan area aman. Misi yang dijeda tetap butuh keputusan lanjut/batal.</span>
            </div>
          )}
        </div>

</div>
        {/* Mapping manual (payload robot_api_node): START → teleop + FLAG per ruang/bed → STOP → SAVE (robot unggah ke backend) */}
        <div className="robot-mapping border-t border-border-base pt-4 space-y-3">
          <p className="text-xs font-semibold txt-main">{t.mapping} <span className="txt-sec font-normal">· mode: {target?.mode || '—'}</span></p>
          <ol className="text-[11px] txt-sec list-decimal pl-4 space-y-0.5">
            <li>Mulai mapping, lalu jalankan robot pelan dengan teleop.</li>
            <li>Di setiap bed: pilih ruang/bed SIMRS → Tandai titik (robot simpan pose saat ini).</li>
            <li>Hentikan mapping, isi nama peta, Simpan → robot mengunggah peta + titik ke server.</li>
            <li>Buka Peta: tinjau waypoint, lalu &quot;Kirim ke robot&quot;.</li>
          </ol>
          <div className="flex items-center gap-2 flex-wrap">
            <button type="button" className="btn-primary text-xs" disabled={!canMove || sending} onClick={() => postCommand('MAPPING_START', { status: true })}>{t.mapStart}</button>
            <button type="button" className="btn-secondary text-xs" disabled={!canMove || sending} onClick={() => postCommand('MAPPING_STOP', { status: false })}>{t.mapStop}</button>
          </div>
          <div className="flex items-center gap-2 flex-wrap">
            <select aria-label="Ruang SIMRS" className="input-field text-xs w-40" value={flagRoom} onChange={(e) => { setFlagRoom(e.target.value); setFlagBed(''); }}>
              <option value="">— ruang (opsional)</option>
              {rooms.map((r) => <option key={r.roomCode} value={r.roomCode}>{r.roomCode}{r.name ? ` · ${r.name}` : ''}</option>)}
            </select>
            <select aria-label="Bed SIMRS" className="input-field text-xs w-32" value={flagBed} disabled={!flagRoom} onChange={(e) => setFlagBed(e.target.value)}>
              <option value="">— bed</option>
              {(rooms.find((r) => r.roomCode === flagRoom)?.beds ?? []).filter((b) => b.id).map((b) => <option key={b.id} value={b.id}>{b.id}</option>)}
            </select>
            {!flagRoom && <input aria-label="Nama titik" placeholder="nama titik (mis. DOCK)" value={flagName} onChange={(e) => setFlagName(e.target.value)} className="input-field text-xs w-40" />}
            <button
              type="button"
              className="btn-secondary text-xs"
              disabled={!canMove || sending || !flagGoal}
              onClick={() => postCommand('MAPPING_FLAG', { status: true, is_auto: false, goal_name: flagGoal })}
            >
              {t.mapFlag}{flagGoal ? `: ${flagGoal}` : ''}
            </button>
          </div>
          <div className="flex items-center gap-2 flex-wrap">
            <input aria-label="Nama peta" placeholder="nama peta (mis. lantai2_v1)" value={mapName} onChange={(e) => setMapName(e.target.value)} className="input-field text-xs w-48 font-mono" />
            <button
              type="button"
              className="btn-secondary text-xs"
              disabled={!canMove || sending || !NAME_RE.test(mapName.trim())}
              onClick={() => postCommand('MAPPING_SAVE', { status: true, map_name: mapName.trim(), category: 'NEVO', category_type: 'ROOM' })}
            >
              {t.mapSave}
            </button>
            {mapName && !NAME_RE.test(mapName.trim()) && <span className="text-[11px] text-error">Hanya huruf, angka, _ . -</span>}
          </div>
          <div className="flex items-center gap-2 flex-wrap">
            <input
              type="number"
              aria-label={t.mapId}
              value={mapId}
              onChange={(e) => setMapId(e.target.value)}
              placeholder={t.mapId}
              className="input-field w-24 font-mono text-xs"
            />
            <button
              type="button"
              className="btn-secondary text-xs"
              disabled={!canMove || sending || !/^\d+$/.test(mapId.trim())}
              onClick={() => postCommand('MAP_SELECTED', { map_id: Number(mapId.trim()) })}
            >
              MAP_SELECTED
            </button>
            <span className="text-[11px] txt-sec">Manual; jalur normal lewat halaman Peta → Kirim ke robot.</span>
          </div>
          <div>
            <p className="text-xs font-semibold txt-main mb-1">Balasan robot {targetId ? `(${targetId})` : ''}</p>
            <ul className="text-[11px] font-mono max-h-48 overflow-y-auto bg-elevated border border-border-base rounded-xl p-2 space-y-0.5" aria-live="polite">
              {visibleLog.length === 0 ? <li className="txt-sec">Belum ada ACK/ERROR/status mapping.</li> : visibleLog.map((l, i) => (
                <li key={`${l.at}-${i}`} className={l.bad ? 'text-error' : 'txt-main'}>
                  <span className="txt-sec">{new Date(l.at).toLocaleTimeString(locale)}</span> {l.code} {l.text}
                </li>
              ))}
            </ul>
          </div>
        </div>
      </section>

      <div className="grid grid-cols-2 md:grid-cols-3 gap-3" role="group" aria-label={t.fleetTotal}>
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
      </div>

      <section className="glass-panel divide-y divide-border-base">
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
      </section>
    </div>
  );
}
