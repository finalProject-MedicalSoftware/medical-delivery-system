'use client';

/**
 * Pasangkan tablet HMI (kontrak robot-ws-tifa.md §3a): OPERATOR membuat kode 6 digit, perawat mengetiknya di tablet
 * (Mode Perawat → Pengaturan → Koneksi). Kode berlaku PAIRING_TTL_SEC (bawaan 24 jam) dan sekali pakai; kode aktif
 * tetap tampil setelah halaman dimuat ulang (disimpan di memori gateway, hilang bila gateway restart).
 * Token perangkat hasil pairing tidak kedaluwarsa sampai dicabut.
 */
import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Copy, KeyRound, RefreshCw, Trash2, Tablet } from 'lucide-react';
import { csrfHeaders } from '../../lib/csrf';
import { confirmDialog, toast } from '../../components/Feedback';

type Device = { ui_id: string; instance_id: string; paired_at: string; last_seen: string; code_pending: boolean };
type Code = { ui_id: string; code: string; expires_at: string; attempts_left?: number };

const ERR: Record<string, string> = {
  WS_INTERNAL_SECRET_NOT_SET: 'WS_INTERNAL_SECRET belum diisi di env dashboard (samakan dengan INTERNAL_PUBLISH_SECRET gateway).',
  GATEWAY_UNREACHABLE: 'Gateway medical-ws tidak terjangkau.',
  INVALID_UI_ID: 'UI ID hanya huruf, angka, titik, minus, garis bawah.',
  FORBIDDEN: 'Hanya OPERATOR.',
  CSRF_ORIGIN_INVALID: 'Sesi keamanan tidak cocok. Muat ulang halaman lalu coba lagi.',
  UNAUTHORIZED: 'Secret internal ditolak gateway.',
};
const LAST_UI = 'nevo-pair-last-ui';
const UI_ID_RE = /^[A-Za-z0-9._-]{1,64}$/;

function remaining(ms: number) {
  if (ms <= 0) return 'kedaluwarsa';
  const m = Math.floor(ms / 60000);
  const h = Math.floor(m / 60);
  return h > 0 ? `${h} jam ${m % 60} menit lagi` : m > 0 ? `${m} menit lagi` : `${Math.ceil(ms / 1000)} detik lagi`;
}

export function PairingPanel() {
  const [uiId, setUiId] = useState('');
  const [codes, setCodes] = useState<Code[]>([]);
  const [devices, setDevices] = useState<Device[]>([]);
  const [busy, setBusy] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const [now, setNow] = useState(Date.now());
  const known = useRef<Set<string> | null>(null);

  const load = useCallback(async (quiet = false) => {
    const r = await fetch('/api/ws/pairing', { cache: 'no-store' }).catch(() => null);
    const d = r ? await r.json().catch(() => ({})) : { error: 'GATEWAY_UNREACHABLE' };
    if (!r?.ok) { if (!quiet) setMsg(ERR[d.error] ?? d.error ?? 'Gagal memuat daftar tablet.'); return; }
    setMsg(null);
    const devs: Device[] = Array.isArray(d.devices) ? d.devices : [];
    setDevices(devs);
    setCodes(Array.isArray(d.codes) ? d.codes : []);
    // Beri tahu saat tablet baru selesai pairing (kode dipakai → muncul di daftar terpasang).
    const ids = new Set(devs.map((x) => `${x.ui_id}:${x.instance_id}`));
    if (known.current) for (const x of devs) if (!known.current.has(`${x.ui_id}:${x.instance_id}`)) toast(`Tablet ${x.ui_id} berhasil terpasang`, 'success');
    known.current = ids;
    setUiId((cur) => cur || (() => { try { return localStorage.getItem(LAST_UI) || ''; } catch { return ''; } })() || devs[0]?.ui_id || '');
  }, []);

  useEffect(() => {
    void load();
    const poll = setInterval(() => void load(true), 10_000);
    const tick = setInterval(() => setNow(Date.now()), 30_000);
    return () => { clearInterval(poll); clearInterval(tick); };
  }, [load]);

  const create = async (id = uiId.trim()) => {
    if (!UI_ID_RE.test(id)) { setMsg(ERR.INVALID_UI_ID); return; }
    setBusy(id); setMsg(null);
    const r = await fetch('/api/ws/pairing', { method: 'POST', headers: { 'content-type': 'application/json', ...csrfHeaders() }, body: JSON.stringify({ ui_id: id }) }).catch(() => null);
    const d = r ? await r.json().catch(() => ({})) : { error: 'GATEWAY_UNREACHABLE' };
    setBusy(null);
    if (!r?.ok) { setMsg(ERR[d.error] ?? d.error ?? 'Gagal membuat kode.'); return; }
    try { localStorage.setItem(LAST_UI, id); } catch { /* abaikan */ }
    setUiId(id);
    setNow(Date.now());
    toast(`Kode baru untuk ${id} berlaku 24 jam`, 'success');
    void load(true);
  };

  const copy = async (c: Code) => {
    try { await navigator.clipboard.writeText(c.code); toast('Kode disalin', 'success'); }
    catch { toast('Browser menolak salin otomatis. Ketik kodenya manual.', 'warning'); }
  };

  const revoke = async (id: string) => {
    if (!(await confirmDialog({ title: `Cabut tablet ${id}?`, message: 'Tablet langsung terputus dan harus dipasangkan ulang dengan kode baru.', danger: true, confirmText: 'Cabut' }))) return;
    const r = await fetch(`/api/ws/pairing?ui_id=${encodeURIComponent(id)}`, { method: 'DELETE', headers: csrfHeaders() }).catch(() => null);
    if (r?.ok) toast(`Tablet ${id} dicabut`, 'success'); else toast('Gagal mencabut tablet.', 'error');
    void load(true);
  };

  const suggestions = Array.from(new Set([...devices.map((d) => d.ui_id), ...codes.map((c) => c.ui_id)]));
  const live = codes.filter((c) => Date.parse(c.expires_at) > now);
  const hasCode = live.some((c) => c.ui_id === uiId.trim());

  return (
    <section className="glass-panel p-6 space-y-5">
      <div className="flex items-center gap-3">
        <span className="stat-icon"><Tablet size={22} /></span>
        <div>
          <p className="text-sm font-bold txt-main">Pasangkan tablet HMI</p>
          <p className="text-xs txt-sec">Kode 6 digit berlaku <b>24 jam</b> dan sekali pakai. Ketik di tablet: Mode Perawat → Pengaturan → Koneksi → Pasangkan. Tablet tetap terpasang setelah kode dipakai, sampai dicabut.</p>
        </div>
      </div>
      {msg && <p className="text-xs text-error" role="alert">{msg}</p>}

      <form className="flex flex-wrap items-end gap-3" onSubmit={(e) => { e.preventDefault(); void create(); }}>
        <label className="space-y-1.5 text-xs txt-sec">
          <span>UI ID tablet</span>
          <input value={uiId} onChange={(e) => setUiId(e.target.value)} placeholder="mis. TFUI5" className="input-field font-mono w-40" autoComplete="off" spellCheck={false} />
        </label>
        <button type="submit" disabled={!!busy || !uiId.trim()} className="btn-primary inline-flex items-center gap-2 disabled:opacity-40 disabled:cursor-not-allowed">
          <KeyRound size={15} />{busy ? 'Membuat…' : hasCode ? 'Buat ulang kode' : 'Buat kode 24 jam'}
        </button>
        {suggestions.filter((s) => s !== uiId.trim()).map((s) => (
          <button key={s} type="button" className="btn-secondary text-xs font-mono" onClick={() => setUiId(s)}>{s}</button>
        ))}
      </form>

      {live.length > 0 && (
        <div className="grid gap-3 sm:grid-cols-2" aria-live="polite">
          {live.map((c) => {
            const exp = Date.parse(c.expires_at);
            return (
              <div key={c.ui_id} className="bg-elevated rounded-xl p-4 border border-border-base space-y-2">
                <p className="text-xs txt-sec">Kode aktif untuk <b className="font-mono txt-main">{c.ui_id}</b></p>
                <p className="font-mono text-4xl font-bold tracking-[0.3em] txt-main">{c.code.slice(0, 3)} {c.code.slice(3)}</p>
                <p className="text-xs txt-sec">
                  Berlaku s.d. {new Date(exp).toLocaleString('id-ID', { day: '2-digit', month: 'short', hour: '2-digit', minute: '2-digit' })} · {remaining(exp - now)}
                  {typeof c.attempts_left === 'number' && c.attempts_left < 5 ? ` · sisa ${c.attempts_left}× percobaan` : ''}
                </p>
                <div className="flex gap-2">
                  <button type="button" className="btn-secondary text-xs inline-flex items-center gap-1.5" onClick={() => void copy(c)}><Copy size={13} />Salin</button>
                  <button type="button" className="btn-secondary text-xs inline-flex items-center gap-1.5" disabled={!!busy} onClick={() => void create(c.ui_id)}><RefreshCw size={13} />Buat ulang</button>
                </div>
              </div>
            );
          })}
        </div>
      )}

      <div className="space-y-2">
        <div className="flex items-center justify-between">
          <p className="text-xs font-bold txt-main">Tablet terpasang</p>
          <button type="button" onClick={() => void load()} className="btn-secondary inline-flex items-center gap-1.5 text-xs"><RefreshCw size={13} />Muat ulang</button>
        </div>
        {devices.length === 0 ? <p className="text-xs txt-sec">Belum ada tablet terpasang.</p> : (
          <ul className="space-y-2">
            {devices.map((d) => (
              <li key={d.ui_id} className="bg-elevated rounded-xl p-3 border border-border-base flex items-center justify-between gap-3 text-xs">
                <div>
                  <p className="font-mono font-bold txt-main">{d.ui_id}</p>
                  <p className="txt-sec">Terpasang {new Date(d.paired_at).toLocaleString('id-ID')} · terakhir aktif {new Date(d.last_seen).toLocaleString('id-ID')}</p>
                </div>
                <div className="flex gap-2">
                  <button type="button" onClick={() => void create(d.ui_id)} disabled={!!busy} className="btn-secondary inline-flex items-center gap-1.5" title="Kode baru untuk memasang ulang / ganti tablet"><KeyRound size={13} />Kode baru</button>
                  <button type="button" onClick={() => void revoke(d.ui_id)} className="btn-secondary inline-flex items-center gap-1.5"><Trash2 size={13} />Cabut</button>
                </div>
              </li>
            ))}
          </ul>
        )}
      </div>
    </section>
  );
}
