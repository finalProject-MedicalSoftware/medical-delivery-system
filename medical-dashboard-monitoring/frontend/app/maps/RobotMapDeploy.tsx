'use client';

/**
 * "Kirim ke robot" (pola TIFA mapActivation): MAP_DATA (zip peta) → tunggu ACK MAP_DATA RECEIVED →
 * MAP_SELECTED {map_id} → ACK LOADING (restart_map.sh) → ACK SUCCESS → baru peta ditandai aktif di web
 * (status ACK sesuai robot_api_node handleMapSelected; galat MAP_FILE_MISSING/MAP_LOAD_FAILED/MAP_ERROR).
 * ACK hanya bukti robot menerima/me-restart peta, bukan bukti lokalisasi benar: cek posisi robot di peta.
 */
import { useEffect, useState } from 'react';
import { Send } from 'lucide-react';
import { csrfHeaders } from '../lib/csrf';
import { confirmDialog, toast } from '../components/Feedback';

type Props = { mapId: string; defaultRobotId: string; nameOf: (robotId: string) => string; enabled: boolean; onRobotActive: () => Promise<void> };

function waitForAck(robotId: string, commandId: string, okStatus: string, timeoutMs: number, onProgress?: (status: string) => void): { promise: Promise<string>; cancel: () => void } {
  const es = new EventSource('/api/ws/stream?channels=all');
  let timer: ReturnType<typeof setTimeout>;
  const cancel = () => { clearTimeout(timer); es.close(); };
  const promise = new Promise<string>((resolve, reject) => {
    timer = setTimeout(() => { cancel(); reject(new Error(`Tidak ada ACK ${commandId} dalam ${timeoutMs / 1000} dtk`)); }, timeoutMs);
    es.onmessage = (ev) => {
      let f: any;
      try { f = JSON.parse(ev.data); } catch { return; }
      const d = f?.data;
      if (!d || d.robot_id !== robotId) return;
      if (f.code === 'ACK' && d.command_id === commandId) {
        if (d.status === 'LOADING') { onProgress?.(d.status); return; } // status antara, tunggu hasil akhir
        cancel();
        if (d.status === okStatus) resolve(d.status);
        else reject(new Error(`${commandId}: ${d.status}`));
      } else if (f.code === 'ERROR' && /MAP/i.test(`${d.error_code ?? ''} ${d.error_message ?? ''}`)) {
        cancel();
        reject(new Error(`${d.error_code ?? 'ERROR'}: ${d.error_message ?? ''}`));
      }
    };
  });
  return { promise, cancel };
}

async function post(url: string, body: unknown) {
  const res = await fetch(url, { method: 'POST', headers: { 'content-type': 'application/json', ...csrfHeaders() }, body: JSON.stringify(body) });
  const json = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(`${json.error || res.status}${json.message ? ` (${json.message})` : ''}`);
  return json;
}

export default function RobotMapDeploy({ mapId, defaultRobotId, nameOf, enabled, onRobotActive }: Props) {
  const [online, setOnline] = useState<string[]>([]);
  const [robotId, setRobotId] = useState(defaultRobotId);
  const [step, setStep] = useState('');
  const [busy, setBusy] = useState(false);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    fetch('/api/ws/command', { cache: 'no-store' })
      .then((r) => (r.ok ? r.json() : { robots: [] }))
      .then((j) => {
        const ids: string[] = (Array.isArray(j.robots) ? j.robots : []).map((r: { robot_id?: string }) => r.robot_id).filter(Boolean);
        setOnline(ids);
        setRobotId((cur) => cur || ids[0] || '');
      })
      .catch(() => {});
  }, []);

  const deploy = async () => {
    if (!robotId || !(await confirmDialog({ title: `Kirim peta ke ${nameOf(robotId)}?`, message: 'Robot akan me-restart navigasi dengan peta ini (pastikan robot diam), lalu peta ditandai aktif di web.', confirmText: 'Kirim peta' }))) return;
    setBusy(true);
    setFailed(false);
    let pending: { cancel: () => void } | null = null;
    try {
      setStep('Mengirim file peta (MAP_DATA)…');
      const dataAck = waitForAck(robotId, 'MAP_DATA', 'RECEIVED', 30_000);
      pending = dataAck;
      const sent = await post('/api/ws/map-deploy', { mapId, robotId });
      await dataAck.promise;
      setStep(`File diterima robot. Memilih peta #${sent.robotMapId} (MAP_SELECTED)…`);
      const selAck = waitForAck(robotId, 'MAP_SELECTED', 'SUCCESS', 120_000,
        () => setStep('Robot memuat peta (restart navigasi)…'));
      pending = selAck;
      await post('/api/ws/command', { code: 'MAP_SELECTED', data: { robot_id: robotId, map_id: sent.robotMapId } });
      await selAck.promise;
      setStep('Robot berhasil memuat peta. Menandai aktif di web…');
      await onRobotActive();
      setStep(`Selesai: peta #${sent.robotMapId} aktif di ${nameOf(robotId)}. Cek posisi robot di peta sebelum misi.`);
      toast(`Peta #${sent.robotMapId} aktif di ${nameOf(robotId)}`, 'success');
    } catch (e: any) {
      pending?.cancel();
      setFailed(true);
      setStep(`Gagal: ${e?.message || e}`);
      toast(`Kirim peta gagal: ${e?.message || e}`, 'error');
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="flex items-center gap-2 flex-wrap">
      <select aria-label="Robot tujuan peta" className="input-field text-xs w-32" value={robotId} onChange={(e) => setRobotId(e.target.value)} disabled={busy}>
        <option value="">— robot</option>
        {Array.from(new Set([...(defaultRobotId ? [defaultRobotId] : []), ...online])).map((id) => (
          <option key={id} value={id}>{nameOf(id)}{online.includes(id) ? '' : ' (offline)'}</option>
        ))}
      </select>
      <button type="button" className="btn-secondary text-xs flex items-center gap-1.5" disabled={!enabled || busy || !robotId} onClick={deploy} title="MAP_DATA + MAP_SELECTED ke robot">
        <Send size={14} /> Kirim ke robot
      </button>
      {step && <span role="status" className={`text-xs ${failed ? 'text-error' : 'txt-sec'}`}>{step}</span>}
    </div>
  );
}
