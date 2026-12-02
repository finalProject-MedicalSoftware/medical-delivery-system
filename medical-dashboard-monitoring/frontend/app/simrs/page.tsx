'use client';

import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { CheckCircle2, Loader2, RefreshCw, Save, ShieldAlert } from 'lucide-react';
import { PageHeading } from '../components/NevoUI';
import { useApp } from '../components/AppShell';
import { useLanguage } from '../components/LanguageProvider';
import { stepUp } from '../lib/step-up';

type SimrsStatus = {
  code?: string;
  message?: string;
  lastSyncTime?: string;
  mappingFreshness?: string;
  snapshotFreshness?: string;
  deliveriesFreshness?: string;
  deliveriesComplete?: boolean;
  sourceId?: string;
};

type SimrsConfig = {
  baseUrl?: string;
  configured?: boolean;
};
type SyncRow = { id: string; request_code: string; to_status: string; state: string; attempts: number; last_error_code?: string | null };
type WebhookRow = { event_id: string; request_code: string; projection_status: string; projection_attempts: number };

function validateUrl(value: string): string | null {
  try {
    const url = new URL(value);
    if (!['http:', 'https:'].includes(url.protocol)) return 'URL harus menggunakan HTTP atau HTTPS.';
    if (url.username || url.password) return 'URL tidak boleh memuat username atau password.';
    if (url.search || url.hash) return 'Gunakan Base URL tanpa query atau fragment.';
    return null;
  } catch {
    return 'Masukkan Base URL yang valid.';
  }
}

export default function SimrsPage() {
  const { request, user } = useApp();
  const { language } = useLanguage();
  const id = language === 'id';
  const canManage = ['OPERATOR', 'FARMASI'].includes(user?.role?.toUpperCase() || '');
  const [status, setStatus] = useState<SimrsStatus | null>(null);
  const [baseUrl, setBaseUrl] = useState('');
  const [savedUrl, setSavedUrl] = useState('');
  const [loading, setLoading] = useState(true);
  const [action, setAction] = useState<'save' | 'test' | null>(null);
  const [feedback, setFeedback] = useState<{ tone: 'success' | 'error'; text: string } | null>(null);
  const [syncRows, setSyncRows] = useState<SyncRow[]>([]);
  const [webhookRows, setWebhookRows] = useState<WebhookRow[]>([]);
  const [reconciliationError, setReconciliationError] = useState<string | null>(null);

  const loadReconciliation = useCallback(async () => {
    try {
      const [outbox, webhooks] = await Promise.all([
        request('integrations/simrs/outbox?limit=100'),
        request('integrations/simrs/webhooks/pending?limit=100'),
      ]) as [SyncRow[], WebhookRow[]];
      setSyncRows(outbox); setWebhookRows(webhooks); setReconciliationError(null);
    } catch (error) {
      setReconciliationError(error instanceof Error ? error.message : 'Status sinkronisasi tidak tersedia.');
    }
  }, [request]);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      const [nextStatus, config] = await Promise.all([
        request('integrations/simrs/status'),
        request('integrations/simrs/config'),
      ]) as [SimrsStatus, SimrsConfig];
      const nextUrl = config.baseUrl || '';
      setStatus(nextStatus);
      setBaseUrl(nextUrl);
      setSavedUrl(nextUrl);
    } catch (error) {
      setStatus(null);
      setFeedback({ tone: 'error', text: error instanceof Error ? error.message : 'Konfigurasi SIMRS tidak dapat dimuat.' });
    } finally {
      setLoading(false);
    }
  }, [request]);

  useEffect(() => { void load(); void loadReconciliation(); }, [load, loadReconciliation]);

  const syncNow = async () => {
    try {
      const result = await request('integrations/simrs/sync', { method: 'POST' }) as SimrsStatus;
      setStatus(result); await loadReconciliation();
      setFeedback({ tone: result.code === 'CONNECTED' ? 'success' : 'error',
        text: result.code === 'CONNECTED' ? 'Sinkronisasi SIMRS selesai.' : `Sinkronisasi belum lengkap: ${result.code ?? 'UNKNOWN'}` });
    } catch (error) { setFeedback({ tone: 'error', text: error instanceof Error ? error.message : 'Sinkronisasi gagal.' }); }
  };

  const retrySync = async (syncId: string) => {
    try {
      await request(`integrations/simrs/outbox/${syncId}/retry`, { method: 'POST' });
      await loadReconciliation();
      setFeedback({ tone: 'success', text: 'Retry dijadwalkan; hasil belum dikonfirmasi SIMRS.' });
    } catch (error) { setFeedback({ tone: 'error', text: error instanceof Error ? error.message : 'Retry ditolak.' }); }
  };

  const replayWebhook = async (eventId: string) => {
    try {
      await request(`integrations/simrs/webhooks/${eventId}/replay`, { method: 'POST' });
      await loadReconciliation();
      setFeedback({ tone: 'success', text: 'Projection diperiksa ulang; lihat status terbaru.' });
    } catch (error) { setFeedback({ tone: 'error', text: error instanceof Error ? error.message : 'Replay ditolak.' }); }
  };

  const validation = useMemo(() => baseUrl.trim() ? validateUrl(baseUrl.trim()) : 'Base URL wajib diisi.', [baseUrl]);
  const connected = !loading && status?.code === 'CONNECTED';
  const checking = loading || action !== null;
  const statusLabel = checking
    ? (id ? 'Memeriksa Koneksi' : 'Checking Connection')
    : connected
      ? (id ? 'Terhubung' : 'Connected')
      : (id ? 'Tidak Terhubung' : 'Disconnected');

  const testConnection = async () => {
    setFeedback(null);
    if (validation) { setFeedback({ tone: 'error', text: validation }); return; }
    setAction('test');
    try {
      await request('simrs/admin/config/test', {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ baseUrl: baseUrl.trim() }),
      });
      setFeedback({ tone: 'success', text: id ? 'Koneksi berhasil diuji. URL aktif belum diubah.' : 'Connection test passed. The active URL was not changed.' });
    } catch (error) {
      setFeedback({ tone: 'error', text: error instanceof Error ? error.message : 'Uji koneksi gagal.' });
    } finally { setAction(null); }
  };

  const saveUrl = async () => {
    setFeedback(null);
    if (validation) { setFeedback({ tone: 'error', text: validation }); return; }
    setAction('save');
    try {
      await stepUp(request, 'SIMRS_CONFIG');
      const config = await request('simrs/admin/config', {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ baseUrl: baseUrl.trim() }),
      }) as SimrsConfig;
      const nextUrl = config.baseUrl || baseUrl.trim();
      setBaseUrl(nextUrl);
      setSavedUrl(nextUrl);
      setStatus(await request('integrations/simrs/status'));
      setFeedback({ tone: 'success', text: id ? 'Base URL tersimpan dan sudah digunakan oleh backend.' : 'Base URL saved and now active on the backend.' });
    } catch (error) {
      setFeedback({ tone: 'error', text: error instanceof Error ? error.message : 'Base URL tidak dapat disimpan.' });
    } finally { setAction(null); }
  };

  return (
    <div className="space-y-6">
      <PageHeading
        title={id ? 'Integrasi SIMRS' : 'SIMRS Integration'}
        description={id ? 'Kelola koneksi API Sistem Informasi Manajemen Rumah Sakit.' : 'Manage the Hospital Information System API connection.'}
      />

      <section className="glass-panel p-5 sm:p-6 max-w-3xl" aria-labelledby="simrs-status-title">
        <div className="flex items-start gap-3">
          <span className={`mt-0.5 flex h-10 w-10 shrink-0 items-center justify-center rounded-xl ${checking ? 'bg-warning/10 text-warning' : connected ? 'bg-success/10 text-success' : 'bg-error/10 text-error'}`}>
            {checking ? <Loader2 className="animate-spin" size={20} /> : connected ? <CheckCircle2 size={20} /> : <ShieldAlert size={20} />}
          </span>
          <div className="min-w-0">
            <p id="simrs-status-title" className="text-xs font-medium txt-sec">{id ? 'Status koneksi' : 'Connection status'}</p>
            <p className="mt-1 font-semibold txt-main" aria-live="polite">{statusLabel}</p>
            {!checking && !connected && <p className="mt-1 text-sm txt-sec">{status?.message || (id ? 'Backend belum menerima respons SIMRS yang valid.' : 'The backend has not received a valid SIMRS response.')}</p>}
            {status?.lastSyncTime && <p className="mt-1 text-xs txt-sec">{id ? 'Pemeriksaan berhasil terakhir' : 'Last successful check'}: {new Date(status.lastSyncTime).toLocaleString(id ? 'id-ID' : 'en-US')}</p>}
            {status && <p className="mt-1 text-xs txt-sec">Mapping {status.mappingFreshness ?? 'UNKNOWN'} · Snapshot {status.snapshotFreshness ?? 'UNKNOWN'} · Requests {status.deliveriesFreshness ?? 'UNKNOWN'} ({status.deliveriesComplete ? 'complete' : 'incomplete'}) · Source {status.sourceId?.slice(0, 12) ?? 'unknown'}</p>}
          </div>
        </div>
      </section>

      <section className="glass-panel p-5 sm:p-6 max-w-3xl space-y-3" aria-labelledby="simrs-reconciliation-title">
        <div className="flex items-center justify-between gap-3"><h2 id="simrs-reconciliation-title" className="font-semibold txt-main">Sinkronisasi dan rekonsiliasi</h2><button type="button" className="btn-secondary" onClick={() => void syncNow()}>Sinkronkan sekarang</button></div>
        <p className="text-xs txt-sec">Status di bawah adalah pengiriman data simulasi; bukan bukti serah terima fisik.</p>
        {reconciliationError && <p role="alert" className="text-sm text-error">{reconciliationError}</p>}
        <div className="space-y-2">{syncRows.map((row) => <div key={row.id} className="rounded-lg border border-base p-3 text-xs txt-main"><span className="font-medium">{row.request_code}</span> · {row.to_status} · {row.state} · percobaan {row.attempts}{row.last_error_code ? ` · ${row.last_error_code}` : ''}{row.state === 'NEEDS_RECONCILIATION' && <button type="button" className="ml-3 underline" onClick={() => void retrySync(row.id)}>Retry</button>}</div>)}</div>
        {webhookRows.length > 0 && <div className="space-y-2"><h3 className="text-sm font-medium txt-main">Webhook handoff mock yang menunggu</h3>{webhookRows.map((row) => <div key={row.event_id} className="rounded-lg border border-base p-3 text-xs txt-main">{row.request_code} · {row.projection_status} · percobaan {row.projection_attempts}<button type="button" className="ml-3 underline" onClick={() => void replayWebhook(row.event_id)}>Periksa ulang</button></div>)}</div>}
      </section>

      <section className="glass-panel p-5 sm:p-6 max-w-3xl space-y-5" aria-labelledby="simrs-config-title">
        <div>
          <h2 id="simrs-config-title" className="font-semibold txt-main">{id ? 'Konfigurasi API' : 'API Configuration'}</h2>
          <p className="mt-1 text-sm txt-sec">{canManage ? (id ? 'URL diuji oleh backend sebelum diaktifkan.' : 'The backend tests the URL before activation.') : (id ? 'Masuk untuk mengubah konfigurasi.' : 'Sign in to change configuration.')}</p>
        </div>

        <div className="space-y-2">
          <label htmlFor="simrs-base-url" className="text-sm font-medium txt-main">Base URL API SIMRS</label>
          <input
            id="simrs-base-url"
            className="input-field font-mono"
            type="url"
            inputMode="url"
            autoComplete="url"
            placeholder="https://simrs.example.id"
            value={baseUrl}
            onChange={(event) => setBaseUrl(event.target.value)}
            disabled={loading || action !== null || !canManage}
            readOnly={!canManage}
            aria-invalid={canManage && Boolean(baseUrl && validation)}
            aria-describedby="simrs-url-help"
          />
          <p id="simrs-url-help" className={`text-xs ${canManage && baseUrl && validation ? 'text-error' : 'txt-sec'}`}>
            {canManage && baseUrl && validation ? validation : (id ? 'Credential dan token tetap tersimpan di backend.' : 'Credentials and tokens remain on the backend.')}
          </p>
        </div>

        {feedback && <div role={feedback.tone === 'error' ? 'alert' : 'status'} className={`rounded-xl border p-3 text-sm ${feedback.tone === 'success' ? 'border-success/30 bg-success/5 text-success' : 'border-error/30 bg-error/5 text-error'}`}>{feedback.text}</div>}

        {canManage && <div className="flex flex-col sm:flex-row gap-3">
          <button type="button" className="btn-primary inline-flex items-center justify-center gap-2" onClick={saveUrl} disabled={checking || Boolean(validation) || baseUrl.trim() === savedUrl}>
            {action === 'save' ? <Loader2 size={18} className="animate-spin" /> : <Save size={18} />}{id ? 'Simpan URL' : 'Save URL'}
          </button>
          <button type="button" className="btn-secondary inline-flex items-center justify-center gap-2" onClick={testConnection} disabled={checking || Boolean(validation)}>
            {action === 'test' ? <Loader2 size={18} className="animate-spin" /> : <RefreshCw size={18} />}{id ? 'Uji Koneksi' : 'Test Connection'}
          </button>
        </div>}
      </section>
    </div>
  );
}
