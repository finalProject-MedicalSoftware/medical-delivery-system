'use client';

/**
 * Dialog & toast aplikasi (pengganti window.confirm/prompt/alert bawaan browser).
 * Dipanggil dari mana saja tanpa provider: `await confirmDialog({...})`, `await promptDialog({...})`, `toast(...)`.
 * <FeedbackHost /> dipasang sekali di layout root.
 */
import { useEffect, useRef, useState } from 'react';
import { AlertTriangle, CheckCircle2, Info, X, XCircle } from 'lucide-react';

type Tone = 'info' | 'success' | 'warning' | 'error';
type DialogReq = {
  kind: 'confirm' | 'prompt';
  title: string;
  message?: string;
  confirmText?: string;
  cancelText?: string;
  danger?: boolean;
  inputType?: 'text' | 'password';
  inputLabel?: string;
  resolve: (v: any) => void;
};
type ToastItem = { id: number; tone: Tone; text: string };

let pushDialog: ((d: DialogReq) => void) | null = null;
let pushToast: ((t: ToastItem) => void) | null = null;
let seq = 0;

export function confirmDialog(o: { title: string; message?: string; confirmText?: string; cancelText?: string; danger?: boolean }): Promise<boolean> {
  return new Promise((resolve) => {
    if (!pushDialog) { resolve(false); return; } // host belum terpasang: gagal aman (tidak lanjut)
    pushDialog({ kind: 'confirm', ...o, resolve });
  });
}

export function promptDialog(o: { title: string; message?: string; inputLabel?: string; inputType?: 'text' | 'password'; confirmText?: string }): Promise<string | null> {
  return new Promise((resolve) => {
    if (!pushDialog) { resolve(null); return; }
    pushDialog({ kind: 'prompt', ...o, resolve });
  });
}

export function toast(text: string, tone: Tone = 'info') {
  pushToast?.({ id: ++seq, tone, text });
}

const ICON = { info: Info, success: CheckCircle2, warning: AlertTriangle, error: XCircle };

export default function FeedbackHost() {
  const [queue, setQueue] = useState<DialogReq[]>([]);
  const [toasts, setToasts] = useState<ToastItem[]>([]);
  const [value, setValue] = useState('');
  const inputRef = useRef<HTMLInputElement>(null);
  const okRef = useRef<HTMLButtonElement>(null);
  const cur = queue[0];

  useEffect(() => {
    pushDialog = (d) => setQueue((q) => [...q, d]);
    pushToast = (t) => {
      setToasts((list) => [...list.slice(-3), t]);
      setTimeout(() => setToasts((list) => list.filter((x) => x.id !== t.id)), t.tone === 'error' ? 8000 : 4500);
    };
    return () => { pushDialog = null; pushToast = null; };
  }, []);

  useEffect(() => {
    if (!cur) return;
    setValue('');
    const t = setTimeout(() => (cur.kind === 'prompt' ? inputRef.current : okRef.current)?.focus(), 30);
    return () => clearTimeout(t);
  }, [cur]);

  const close = (result: boolean) => {
    if (!cur) return;
    cur.resolve(cur.kind === 'prompt' ? (result && value ? value : null) : result);
    setQueue((q) => q.slice(1));
  };

  return (
    <>
      {cur && (
        <div className="fb-backdrop" onMouseDown={(e) => { if (e.target === e.currentTarget) close(false); }} onKeyDown={(e) => { if (e.key === 'Escape') close(false); }}>
          <div role="alertdialog" aria-modal="true" aria-labelledby="fb-title" className="fb-dialog glass-panel">
            <div className="flex items-start gap-3">
              <span className={`fb-icon ${cur.danger ? 'is-danger' : ''}`}>{cur.danger ? <AlertTriangle size={20} /> : <Info size={20} />}</span>
              <div className="min-w-0 flex-1">
                <h2 id="fb-title" className="text-base font-bold txt-main">{cur.title}</h2>
                {cur.message && <p className="text-sm txt-sec mt-1 whitespace-pre-line">{cur.message}</p>}
              </div>
            </div>
            {cur.kind === 'prompt' && (
              <label className="block mt-4 space-y-1.5 text-xs txt-sec">
                <span>{cur.inputLabel || 'Isi'}</span>
                <input ref={inputRef} type={cur.inputType || 'text'} className="input-field w-full" value={value} autoComplete={cur.inputType === 'password' ? 'current-password' : 'off'}
                  onChange={(e) => setValue(e.target.value)} onKeyDown={(e) => { if (e.key === 'Enter' && value) close(true); }} />
              </label>
            )}
            <div className="flex justify-end gap-2 mt-5">
              <button type="button" className="btn-secondary text-sm" onClick={() => close(false)}>{cur.cancelText || 'Batal'}</button>
              <button ref={okRef} type="button" className={`${cur.danger ? 'btn-danger' : 'btn-primary'} text-sm`} disabled={cur.kind === 'prompt' && !value} onClick={() => close(true)}>
                {cur.confirmText || 'Lanjutkan'}
              </button>
            </div>
          </div>
        </div>
      )}
      <div className="fb-toasts" aria-live="polite">
        {toasts.map((t) => {
          const Icon = ICON[t.tone];
          return (
            <div key={t.id} role={t.tone === 'error' ? 'alert' : 'status'} className={`fb-toast is-${t.tone}`}>
              <Icon size={18} className="shrink-0" />
              <span className="flex-1 text-sm">{t.text}</span>
              <button type="button" aria-label="Tutup" className="fb-x" onClick={() => setToasts((list) => list.filter((x) => x.id !== t.id))}><X size={14} /></button>
            </div>
          );
        })}
      </div>
    </>
  );
}
