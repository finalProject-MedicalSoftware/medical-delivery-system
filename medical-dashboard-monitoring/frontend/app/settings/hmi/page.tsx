'use client';

import { useCallback, useEffect, useState } from 'react';
import Link from 'next/link';
import { PageHeading } from '../../components/NevoUI';
import { useApp } from '../../components/AppShell';
import { stepUp } from '../../lib/step-up';
import { robotLabel } from '../../lib/robot-roster';
import { csrfHeaders } from '../../lib/csrf';
import { confirmDialog } from '../../components/Feedback';
import { PairingPanel } from '../system/PairingPanel';

type Device = {
  deviceId: string; robotId: string; status: 'PENDING' | 'ACTIVE' | 'REVOKED';
  fingerprint: string; proofReady: boolean; createdAt: string;
};
type Robot = { robotId: string; name?: string; registrationStatus?: string };
type Availability = { connectionConfigured?: boolean; integrationEnabled: boolean | null; clinicalEnabled: boolean | null };

async function hmiRequest(path: string, init: RequestInit = {}): Promise<unknown> {
  const localPath = path === 'auth/reauth' ? 'reauth' : path;
  const headers = new Headers(init.headers);
  for (const [key, value] of Object.entries(csrfHeaders())) headers.set(key, value);
  const response = await fetch(`/api/hmi-admin/${localPath}`, {
    ...init, headers, credentials: 'include', cache: 'no-store',
  });
  const contentType = response.headers.get('content-type') || '';
  const data = contentType.includes('json') ? await response.json() : await response.text();
  if (!response.ok) {
    const detail = typeof data === 'string' ? data : data.message || data.error || 'Permintaan HMI ditolak.';
    throw new Error(detail);
  }
  return data;
}

export default function HmiDevicesPage() {
  const { user } = useApp();
  const operator = user?.role?.toUpperCase() === 'OPERATOR';
  const [availability, setAvailability] = useState<Availability | null>(null);
  const [devices, setDevices] = useState<Device[]>([]);
  const [robots, setRobots] = useState<Robot[]>([]);
  const [robotId, setRobotId] = useState('');
  const [publicKey, setPublicKey] = useState('');
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const [error, setError] = useState('');

  const load = useCallback(async () => {
    if (!operator) return;
    setError('');
    try {
      const state = await hmiRequest('availability') as Availability;
      setAvailability(state);
      if (state.connectionConfigured === false || !state.integrationEnabled) { setDevices([]); return; }
      const [deviceRows, robotRows] = await Promise.all([
        hmiRequest('devices'), hmiRequest('robots'),
      ]) as [Device[], Robot[]];
      setDevices(Array.isArray(deviceRows) ? deviceRows : []);
      setRobots(Array.isArray(robotRows) ? robotRows : []);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : 'Data perangkat HMI tidak dapat dimuat.');
    }
  }, [operator]);

  useEffect(() => { void load(); }, [load]);

  const register = async () => {
    if (!robotId || !publicKey.trim() || busy) return;
    setBusy(true); setError(''); setMessage('');
    try {
      await stepUp(hmiRequest, 'HMI_PAIR');
      const created = await hmiRequest('devices', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ robotId, publicKey: publicKey.trim() }),
      }) as Device;
      setPublicKey('');
      setMessage(`Perangkat ${created.deviceId} didaftarkan sebagai PENDING. Bandingkan fingerprint dengan HMI fisik; perangkat harus membuktikan kuncinya sebelum persetujuan.`);
      await load();
    } catch (cause) { setError(cause instanceof Error ? cause.message : 'Pendaftaran ditolak backend.'); }
    finally { setBusy(false); }
  };

  const act = async (device: Device, action: 'approve' | 'revoke') => {
    if (busy) return;
    const ok = await confirmDialog(action === 'approve'
      ? { title: 'Setujui pairing?', message: `Bandingkan fingerprint berikut dengan yang tampil pada HMI FISIK:\n${device.fingerprint}\n\nRobot: ${robotLabel(robots, device.robotId)} (${device.robotId}). Apakah benar cocok?`, confirmText: 'Cocok, setujui' }
      : { title: `Cabut perangkat ${device.deviceId}?`, message: `Seluruh sesi perangkat di robot ${robotLabel(robots, device.robotId)} akan dicabut.`, danger: true, confirmText: 'Cabut' });
    if (!ok) return;
    setBusy(true); setError(''); setMessage('');
    try {
      await stepUp(hmiRequest, 'HMI_PAIR');
      await hmiRequest(`devices/${device.deviceId}/${action}`, { method: 'POST' });
      setMessage(action === 'approve' ? 'Pairing disetujui backend. Koneksi HMI belum diverifikasi.' : 'Perangkat dicabut oleh backend.');
      await load();
    } catch (cause) { setError(cause instanceof Error ? cause.message : 'Operasi ditolak backend.'); }
    finally { setBusy(false); }
  };

  if (!operator) return <section role="alert" className="glass-panel p-6 text-sm">
    Akses perangkat HMI hanya untuk OPERATOR. <Link href="/settings" className="txt-accent underline">Kembali ke Pengaturan</Link>
  </section>;

  return <div className="max-w-5xl mx-auto space-y-5">
    <PageHeading title="Perangkat HMI" description="Daftarkan, periksa fingerprint, setujui, dan cabut perangkat yang terikat ke robot." actions={<Link href="/settings" className="btn-secondary">Kembali</Link>} />
    {message && <p role="status" className="glass-panel p-3 text-sm text-success">{message}</p>}
    {error && <p role="alert" className="glass-panel p-3 text-sm text-error">{error}</p>}
    {/* Pairing kode 6 digit lewat gateway: tidak bergantung pada integrasi HMI backend (kunci P-256) di bawah. */}
    <PairingPanel />
    {availability === null && !error && <p className="text-sm txt-sec">Memeriksa ketersediaan HMI…</p>}
    {availability && (availability.connectionConfigured === false || !availability.integrationEnabled) && <section className="glass-panel p-5 space-y-2">
      <h2 className="font-semibold">Integrasi HMI belum tersedia</h2>
      <p className="text-sm txt-sec">{availability.connectionConfigured === false
        ? 'Target HTTPS HMI_ADMIN_BACKEND_URL belum dikonfigurasi pada dashboard.'
        : 'Backend menonaktifkan API HMI secara default.'} Aktivasi memerlukan persetujuan owner, migrasi V20, dan koneksi HTTPS yang terverifikasi.</p>
    </section>}
    {availability?.integrationEnabled && <>
      <section className="glass-panel p-5 space-y-4">
        <div><h2 className="font-semibold">Daftarkan perangkat</h2><p className="text-xs txt-sec">Gunakan public key P-256 dari perangkat fisik. Private key tidak boleh dimasukkan ke web.</p></div>
        <label className="block text-sm space-y-1"><span>Robot terverifikasi</span>
          <select className="input-field w-full" value={robotId} onChange={(e) => setRobotId(e.target.value)}>
            <option value="">Pilih robot</option>
            {robots.filter((robot) => robot.registrationStatus === 'VERIFIED').map((robot) =>
              <option key={robot.robotId} value={robot.robotId}>{robot.name || robot.robotId} ({robot.robotId})</option>)}
          </select>
        </label>
        <label className="block text-sm space-y-1"><span>Public key perangkat (X.509 DER base64url)</span>
          <textarea className="input-field w-full min-h-24 font-mono text-xs" value={publicKey} onChange={(e) => setPublicKey(e.target.value)} autoComplete="off" spellCheck={false} maxLength={1024} placeholder="Public key dari HMI fisik" />
        </label>
        <button type="button" className="btn-primary" disabled={busy || !robotId || !publicKey.trim()} onClick={() => void register()}>Daftarkan sebagai PENDING</button>
      </section>
      <section className="glass-panel p-5 space-y-3">
        <div className="flex items-center justify-between gap-3"><h2 className="font-semibold">Daftar perangkat</h2><button type="button" className="btn-secondary" disabled={busy} onClick={() => void load()}>Muat ulang</button></div>
        {devices.length === 0 && <p className="text-sm txt-sec">Belum ada perangkat terdaftar.</p>}
        <div className="grid gap-3">{devices.map((device) => <article key={device.deviceId} className="rounded-xl border border-base p-4 space-y-2">
          <div className="flex flex-wrap items-center justify-between gap-2"><strong className="text-sm">{robotLabel(robots, device.robotId)} <span className="font-normal txt-sec">({device.robotId})</span></strong><span className="text-xs font-semibold">{device.status}</span></div>
          <p className="text-xs txt-sec break-all">ID: {device.deviceId}</p>
          <p className="text-xs txt-sec break-all">Fingerprint: <code className="font-mono">{device.fingerprint}</code></p>
          {device.status === 'PENDING' && <p className="text-xs txt-sec">{device.proofReady ? 'Bukti kunci baru tersedia. Tetap bandingkan fingerprint pada HMI fisik.' : 'Menunggu perangkat membuktikan kepemilikan kunci. Persetujuan belum tersedia.'}</p>}
          <div className="flex flex-wrap gap-2">
            {device.status === 'PENDING' && <button type="button" className="btn-primary" disabled={busy || !device.proofReady} onClick={() => void act(device, 'approve')}>Setujui pairing</button>}
            {device.status !== 'REVOKED' && <button type="button" className="btn-secondary" disabled={busy} onClick={() => void act(device, 'revoke')}>Cabut perangkat</button>}
          </div>
        </article>)}</div>
      </section>
      <p className="text-xs txt-sec">Status klinis: {availability.clinicalEnabled ? 'flag ON, bukti hardware tetap belum terverifikasi' : 'OFF (default)'}. Persetujuan pairing tidak membuktikan pengantaran fisik.</p>
    </>}
  </div>;
}
