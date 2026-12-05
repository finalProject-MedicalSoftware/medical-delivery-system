'use client';

/**
 * Mapping manual robot (payload robot_api_node), alur bertahap supaya operator tidak salah langkah:
 *  idle     → hanya panduan + tombol Mulai (field & tombol Hentikan disembunyikan).
 *  starting → modal menunggu: ACK MAPPING_START STARTED → robot restart stack (INIT INITIALIZING…) →
 *             siap (INIT READY setelah restart / READY mode=mapping / MAPPING_STATUS dari slam_supervisor).
 *  active   → tandai titik ruang/bed (ACK FLAGGED), simpan peta (ACK SAVED → robot unggah PGM+YAML ke backend),
 *             hentikan (ACK STOPPED → restart ke navigasi) → idle.
 * ACK/READY hanya bukti robot melapor, bukan bukti peta benar: tinjau peta di halaman Peta sebelum dipakai.
 */
import { MutableRefObject, useEffect, useRef, useState } from 'react';
import { CheckCircle2, Circle, Loader2, MapPin, Play, Save, Square, XCircle } from 'lucide-react';
import { confirmDialog, toast } from '../components/Feedback';

type Room = { roomCode: string; name?: string; beds?: { id?: string; number?: string }[] };
type Phase = 'idle' | 'starting' | 'active' | 'stopping';
type Wait = { kind: 'start' | 'stop'; robot: string; since: number; acked: boolean; restarting: boolean; message: string; error: string; hidden: boolean };

const NAME_RE = /^[A-Za-z0-9_.-]{1,60}$/;
const WAIT_TIMEOUT_MS = 180_000; // restart stack robot (nevo_restart.sh) bisa ±1–2 menit
const isMappingMode = (m?: unknown) => typeof m === 'string' && /^mapping$/i.test(m);

type Props = {
  targetId: string;
  targetMode?: string;
  targetStatus?: string;
  canMove: boolean;
  sending: boolean;
  send: (code: string, data: Record<string, unknown>) => Promise<boolean>;
  frameBus: MutableRefObject<((f: any) => void) | null>;
};

function Step({ ok, active, label, note }: { ok: boolean; active: boolean; label: string; note?: string }) {
  return (
    <li className={`map-step ${ok ? 'is-done' : active ? 'is-active' : ''}`}>
      <span className="map-step-icon">{ok ? <CheckCircle2 size={18} /> : active ? <Loader2 size={18} className="animate-spin" /> : <Circle size={18} />}</span>
      <span className="min-w-0">
        <span className="block text-sm font-semibold txt-main">{label}</span>
        {note && <span className="block text-xs txt-sec break-words">{note}</span>}
      </span>
    </li>
  );
}

export default function MappingPanel({ targetId, targetMode, targetStatus, canMove, sending, send, frameBus }: Props) {
  const [phases, setPhases] = useState<Record<string, Phase>>({});
  const [wait, setWaitState] = useState<Wait | null>(null);
  const [saved, setSaved] = useState<Record<string, boolean>>({});
  const [flags, setFlags] = useState<Record<string, string[]>>({});
  const [startedAt, setStartedAt] = useState<Record<string, number>>({});
  const [rooms, setRooms] = useState<Room[]>([]);
  const [flagRoom, setFlagRoom] = useState('');
  const [flagBed, setFlagBed] = useState('');
  const [flagName, setFlagName] = useState('');
  const [mapName, setMapName] = useState('');
  const [now, setNow] = useState(Date.now());
  const waitRef = useRef<Wait | null>(null);
  const pendingFlag = useRef<Record<string, string>>({});
  const modeRef = useRef<Record<string, string | undefined>>({});
  modeRef.current[targetId] = targetMode;

  const setWait = (w: Wait | null) => { waitRef.current = w; setWaitState(w); };
  const setPhase = (rid: string, p: Phase) => setPhases((cur) => ({ ...cur, [rid]: p }));
  const phase: Phase = phases[targetId] ?? (isMappingMode(targetMode) ? 'active' : 'idle');

  useEffect(() => {
    // Ruang/bed SIMRS untuk menamai titik flag (label "RUANG:BED" dipetakan backend saat unggah).
    fetch('/api/proxy/rooms', { credentials: 'include', cache: 'no-store' })
      .then((r) => (r.ok ? r.json() : []))
      .then((data) => setRooms(Array.isArray(data) ? data.filter((x: Room) => x?.roomCode) : []))
      .catch(() => {});
  }, []);

  const done = (rid: string, kind: Wait['kind']) => {
    setWait(null);
    if (kind === 'start') {
      setPhase(rid, 'active');
      setFlags((c) => ({ ...c, [rid]: [] }));
      setSaved((c) => ({ ...c, [rid]: false }));
      setStartedAt((c) => ({ ...c, [rid]: Date.now() }));
      toast(`Mode mapping ${rid} siap. Jalankan robot pelan dengan teleop.`, 'success');
    } else {
      setPhase(rid, 'idle');
      toast(`Mapping ${rid} dihentikan. Robot kembali ke mode navigasi.`, 'success');
    }
  };
  const fail = (message: string) => {
    const w = waitRef.current;
    if (!w) return;
    setWait({ ...w, error: message, hidden: false });
    setPhase(w.robot, w.kind === 'start' ? 'idle' : 'active');
  };

  // Frame robot dari SSE halaman (satu EventSource; halaman meneruskan lewat frameBus).
  const onFrame = (f: any) => {
    const d = f?.data || {};
    const rid: string | undefined = d.robot_id;
    if (!rid) return;
    const w = waitRef.current;
    const mine = !!w && w.robot === rid && !w.error;
    const st = String(d.status ?? '');

    if (f.code === 'ACK') {
      const cmd = d.command_id;
      if (cmd === 'MAPPING_START' && w && mine && w.kind === 'start') {
        if (st === 'STARTED') {
          if (isMappingMode(modeRef.current[rid])) { done(rid, 'start'); return; } // sudah mapping: robot tidak restart
          setWait({ ...w, acked: true, message: 'Perintah diterima. Robot me-restart ke mode mapping…' });
        } else if (st === 'REJECTED') fail('Robot menolak mulai mapping. Robot harus IDLE: tidak sedang misi, mapping, atau E-stop.');
      } else if (cmd === 'MAPPING_STOP' && w && mine && w.kind === 'stop') {
        if (st === 'STOPPED') setWait({ ...w, acked: true, message: 'Robot berhenti mapping dan me-restart ke mode navigasi…' });
        else if (st === 'REJECTED') fail('Robot menolak berhenti: robot tidak sedang mapping.');
      } else if (cmd === 'MAPPING_FLAG') {
        const label = pendingFlag.current[rid];
        if (st === 'FLAGGED') {
          if (label) setFlags((c) => ({ ...c, [rid]: [...(c[rid] ?? []), label] }));
          toast(`Titik ${label || ''} ditandai di posisi robot sekarang`, 'success');
        } else if (st === 'REJECTED') toast('Robot menolak menandai titik (robot harus dalam mode mapping).', 'error');
        delete pendingFlag.current[rid];
      } else if (cmd === 'MAPPING_SAVE') {
        if (st === 'SAVED') { setSaved((c) => ({ ...c, [rid]: true })); toast('Peta tersimpan. Robot mengunggah PGM + YAML ke server; cek halaman Peta.', 'success'); }
        else if (st === 'REJECTED') toast('Robot menolak menyimpan peta. Periksa nama peta dan mode mapping.', 'error');
      }
      return;
    }
    if (f.code === 'INIT') {
      if (!w || !mine || !w.acked) return;
      if (st === 'INITIALIZING') setWait({ ...w, restarting: true, message: d.init_message || 'Robot memeriksa sensor…' });
      else if (st === 'READY' && w.restarting) done(rid, w.kind);
      else if (st === 'FAILED') fail(`Robot gagal siap: ${d.init_message || 'periksa sensor/servis robot'}`);
      return;
    }
    if (f.code === 'READY' && typeof d.mode === 'string') {
      const m = isMappingMode(d.mode);
      if (w && mine) {
        if (!w.acked) return;
        if (w.kind === 'start' && m) done(rid, 'start');
        else if (w.kind === 'stop' && !m) done(rid, 'stop');
      } else setPhase(rid, m ? 'active' : 'idle'); // mapping dimulai/dihentikan dari tempat lain
      return;
    }
    if (f.code === 'MAPPING_STATUS' && w && mine && w.acked) {
      // slam_supervisor hanya jalan di stack mapping; fake-robot menyertakan mode.
      if (w.kind === 'start' && (d.mode === undefined || isMappingMode(d.mode))) done(rid, 'start');
      else if (w.kind === 'stop' && typeof d.mode === 'string' && !isMappingMode(d.mode)) done(rid, 'stop');
      return;
    }
    if (f.code === 'ERROR') {
      const text = `${d.error_code ?? 'ERROR'}: ${d.error_message ?? d.message ?? ''}`;
      if (w && mine) setWait({ ...w, message: `Robot melapor ${text}` });
      else if (rid === targetId && /SLAM|MAP|UPLOAD/i.test(text)) toast(text, 'error');
    }
  };
  const onFrameRef = useRef(onFrame);
  onFrameRef.current = onFrame;
  useEffect(() => {
    frameBus.current = (f) => onFrameRef.current(f);
    return () => { frameBus.current = null; };
  }, [frameBus]);

  // Jam: durasi tunggu + batas waktu restart.
  const failRef = useRef(fail);
  failRef.current = fail;
  useEffect(() => {
    const t = setInterval(() => {
      setNow(Date.now());
      const w = waitRef.current;
      if (w && !w.error && Date.now() - w.since > WAIT_TIMEOUT_MS) {
        failRef.current(w.kind === 'start'
          ? 'Robot belum melapor siap dalam 3 menit. Cek robot (nevo_restart.log / layanan nevo) lalu coba lagi.'
          : 'Robot belum kembali ke navigasi dalam 3 menit. Cek robot sebelum melanjutkan.');
      }
    }, 1000);
    return () => clearInterval(t);
  }, []);

  const start = async () => {
    if (!targetId || !canMove) return;
    setWait({ kind: 'start', robot: targetId, since: Date.now(), acked: false, restarting: false, message: 'Mengirim perintah ke robot…', error: '', hidden: false });
    setPhase(targetId, 'starting');
    if (!(await send('MAPPING_START', { status: true }))) fail('Perintah tidak terkirim ke gateway. Periksa koneksi robot.');
  };

  const stop = async () => {
    const ok = await confirmDialog(saved[targetId]
      ? { title: 'Hentikan mapping?', message: 'Robot akan restart ke mode navigasi (±1 menit). Pastikan robot diam.', confirmText: 'Hentikan' }
      : { title: 'Peta belum disimpan', message: 'Menghentikan mapping me-restart robot ke mode navigasi dan hasil mapping HILANG. Simpan peta dulu bila ingin dipakai.', danger: true, confirmText: 'Tetap hentikan', cancelText: 'Kembali' });
    if (!ok) return;
    setWait({ kind: 'stop', robot: targetId, since: Date.now(), acked: false, restarting: false, message: 'Mengirim perintah berhenti…', error: '', hidden: false });
    setPhase(targetId, 'stopping');
    if (!(await send('MAPPING_STOP', { status: false }))) fail('Perintah tidak terkirim ke gateway. Periksa koneksi robot.');
  };

  const flagGoal = flagRoom ? (flagBed ? `${flagRoom}:${flagBed}` : flagRoom) : (NAME_RE.test(flagName.trim()) ? flagName.trim() : '');
  const flag = async () => {
    if (!flagGoal) return;
    pendingFlag.current[targetId] = flagGoal;
    if (!(await send('MAPPING_FLAG', { status: true, is_auto: false, goal_name: flagGoal }))) toast('Perintah tandai tidak terkirim.', 'error');
  };
  const save = async () => {
    const name = mapName.trim();
    if (!NAME_RE.test(name)) return;
    if (await send('MAPPING_SAVE', { status: true, map_name: name, category: 'NEVO', category_type: 'ROOM' })) toast(`Menyimpan peta "${name}"… tunggu konfirmasi robot`, 'info');
    else toast('Perintah simpan tidak terkirim.', 'error');
  };

  const blockReason = !targetId ? 'Pilih robot dulu.'
    : targetStatus === 'INITIALIZING' ? 'Robot masih persiapan. Tunggu status READY.'
    : !canMove ? 'Gerak robot belum diizinkan (perlu koneksi, peran OPERATOR, dan ALLOW_ROBOT_MOTION di gateway).'
    : '';
  const myWait = wait && wait.robot === targetId ? wait : null;
  const elapsed = myWait ? Math.max(0, Math.round((now - myWait.since) / 1000)) : 0;
  const myFlags = flags[targetId] ?? [];
  const since = startedAt[targetId];

  return (
    <div className="robot-mapping border-t border-border-base pt-4 space-y-3">
      <div className="flex items-center justify-between gap-3 flex-wrap">
        <p className="text-sm font-bold txt-main">Pemetaan (mapping)</p>
        {phase === 'active' && <span className="map-live"><span className="map-live-dot" />Mapping aktif{since ? ` · ${Math.floor((now - since) / 60000)} mnt` : ''}</span>}
        {(phase === 'starting' || phase === 'stopping') && <span className="map-live is-wait"><Loader2 size={13} className="animate-spin" />{phase === 'starting' ? 'Menyiapkan mapping' : 'Menghentikan mapping'}</span>}
      </div>

      {phase === 'idle' && (
        <div className="space-y-3">
          <ol className="text-xs txt-sec list-decimal pl-4 space-y-0.5">
            <li>Letakkan robot di titik awal (posisi ini jadi titik nol peta).</li>
            <li>Tekan <b>Mulai mapping</b>, tunggu robot siap (±1 menit).</li>
            <li>Jalankan robot pelan dengan teleop; di tiap bed tandai titiknya.</li>
            <li>Simpan peta, lalu hentikan. Tinjau di halaman Peta → Kirim ke robot.</li>
          </ol>
          <button type="button" className="btn-primary text-sm inline-flex items-center gap-2" disabled={!!blockReason || sending} onClick={() => void start()}>
            <Play size={15} />Mulai mapping
          </button>
          {blockReason && <p className="text-xs txt-sec">{blockReason}</p>}
        </div>
      )}

      {(phase === 'starting' || phase === 'stopping') && myWait?.hidden && (
        <div className="rounded-xl bg-warning/10 text-warning p-3 text-xs flex items-center justify-between gap-2">
          <span>{myWait.message} · {elapsed} dtk</span>
          <button type="button" className="btn-secondary text-xs" onClick={() => setWait({ ...myWait, hidden: false })}>Lihat proses</button>
        </div>
      )}

      {phase === 'active' && (
        <div className="space-y-4">
          <div className="map-card">
            <p className="map-card-title"><MapPin size={15} />1 · Tandai titik bed</p>
            <p className="text-xs txt-sec">Hentikan robot tepat di depan bed, pilih ruang/bed SIMRS, lalu Tandai. Robot menyimpan posenya saat ini.</p>
            <div className="flex items-center gap-2 flex-wrap">
              <select aria-label="Ruang SIMRS" className="input-field text-xs w-44" value={flagRoom} onChange={(e) => { setFlagRoom(e.target.value); setFlagBed(''); }}>
                <option value="">— ruang (opsional)</option>
                {rooms.map((r) => <option key={r.roomCode} value={r.roomCode}>{r.roomCode}{r.name ? ` · ${r.name}` : ''}</option>)}
              </select>
              <select aria-label="Bed SIMRS" className="input-field text-xs w-32" value={flagBed} disabled={!flagRoom} onChange={(e) => setFlagBed(e.target.value)}>
                <option value="">— bed</option>
                {(rooms.find((r) => r.roomCode === flagRoom)?.beds ?? []).filter((b) => b.number).map((b) => <option key={b.id ?? b.number} value={b.number}>Bed {b.number}</option>)}
              </select>
              {!flagRoom && <input aria-label="Nama titik" placeholder="nama titik (mis. DOCK)" value={flagName} onChange={(e) => setFlagName(e.target.value)} className="input-field text-xs w-40" />}
              <button type="button" className="btn-primary text-xs" disabled={!canMove || sending || !flagGoal} onClick={() => void flag()}>
                Tandai{flagGoal ? `: ${flagGoal}` : ''}
              </button>
            </div>
            {myFlags.length > 0
              ? <ul className="flex flex-wrap gap-1.5" aria-label="Titik tertanda">{myFlags.map((x, i) => <li key={`${x}-${i}`} className="map-chip"><CheckCircle2 size={12} />{x}</li>)}</ul>
              : <p className="text-[11px] txt-sec">Belum ada titik ditandai.</p>}
          </div>

          <div className="map-card">
            <p className="map-card-title"><Save size={15} />2 · Simpan peta</p>
            <p className="text-xs txt-sec">Robot menyimpan peta (PGM + YAML) dan titik, lalu mengunggahnya ke server.</p>
            <div className="flex items-center gap-2 flex-wrap">
              <input aria-label="Nama peta" placeholder="nama peta (mis. lantai2_v1)" value={mapName} onChange={(e) => setMapName(e.target.value)} className="input-field text-xs w-52 font-mono" />
              <button type="button" className="btn-primary text-xs" disabled={!canMove || sending || !NAME_RE.test(mapName.trim())} onClick={() => void save()}>Simpan peta</button>
              {saved[targetId] && <span className="map-chip is-ok"><CheckCircle2 size={12} />Tersimpan</span>}
            </div>
            {mapName && !NAME_RE.test(mapName.trim()) && <p className="text-[11px] text-error">Hanya huruf, angka, _ . - (maks. 60)</p>}
          </div>

          <div className="map-card">
            <p className="map-card-title"><Square size={14} />3 · Hentikan mapping</p>
            <p className="text-xs txt-sec">{saved[targetId] ? 'Peta sudah tersimpan. Hentikan untuk kembali ke mode navigasi.' : 'Simpan peta dulu; menghentikan sebelum disimpan menghapus hasil mapping.'}</p>
            <button type="button" className={`${saved[targetId] ? 'btn-primary' : 'btn-secondary'} text-xs inline-flex items-center gap-1.5`} disabled={!canMove || sending} onClick={() => void stop()}>
              <Square size={13} />Hentikan mapping
            </button>
          </div>
        </div>
      )}

      {myWait && !myWait.hidden && (
        <div className="fb-backdrop">
          <div role="dialog" aria-modal="true" aria-labelledby="map-wait-title" className="fb-dialog glass-panel space-y-4">
            <div className="flex items-start justify-between gap-3">
              <div>
                <h2 id="map-wait-title" className="text-base font-bold txt-main">{myWait.kind === 'start' ? 'Menyiapkan mode mapping' : 'Menghentikan mapping'}</h2>
                <p className="text-xs txt-sec">{myWait.robot} · {elapsed} dtk</p>
              </div>
              {myWait.error ? <XCircle className="text-error shrink-0" size={22} /> : <Loader2 className="animate-spin txt-accent shrink-0" size={22} />}
            </div>
            <ol className="space-y-3">
              <Step ok active={false} label="Perintah dikirim" />
              <Step ok={myWait.acked} active={!myWait.acked && !myWait.error} label="Robot menerima perintah" note={!myWait.acked ? 'Menunggu ACK dari robot…' : undefined} />
              <Step ok={false} active={myWait.acked && !myWait.error} label={myWait.kind === 'start' ? 'Restart & cek sensor' : 'Restart ke navigasi'} note={myWait.acked ? myWait.message : undefined} />
              <Step ok={false} active={false} label={myWait.kind === 'start' ? 'Mode mapping siap' : 'Navigasi siap'} />
            </ol>
            {myWait.error && <p role="alert" className="rounded-xl bg-error/10 text-error p-3 text-xs">{myWait.error}</p>}
            <div className="flex justify-end gap-2">
              {myWait.error ? (
                <>
                  <button type="button" className="btn-secondary text-sm" onClick={() => setWait(null)}>Tutup</button>
                  {myWait.kind === 'start' && <button type="button" className="btn-primary text-sm" disabled={!!blockReason} onClick={() => void start()}>Coba lagi</button>}
                </>
              ) : (
                <button type="button" className="btn-secondary text-sm" onClick={() => setWait({ ...myWait, hidden: true })}>Sembunyikan</button>
              )}
            </div>
            {!myWait.error && <p className="text-[11px] txt-sec">Tombol STOP darurat di atas tetap bisa dipakai setelah jendela ini disembunyikan.</p>}
          </div>
        </div>
      )}
    </div>
  );
}
