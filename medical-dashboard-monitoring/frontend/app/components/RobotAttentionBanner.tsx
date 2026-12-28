'use client';

/**
 * Peringatan yang butuh tindakan manusia, tampil di semua halaman untuk kedua peran:
 * henti darurat terkunci, robot tersangkut, obat belum diambil, gelang tidak cocok, pasien memanggil perawat.
 * Melepas kunci hanya OPERATOR dan tidak mengirim perintah gerak; lanjut atau pulang adalah keputusan terpisah.
 */
import { useState, type ReactNode } from 'react';
import { AlertTriangle, OctagonX } from 'lucide-react';
import { csrfHeaders } from '../lib/csrf';
import type { RobotAlerts } from '../lib/robot-roster';
import { confirmDialog, toast } from './Feedback';
import { useLanguage } from './LanguageProvider';

type Row = RobotAlerts & { robot_id: string };
type Alert = { key: string; danger?: boolean; title: string; text: string; actions?: ReactNode; dismissible?: boolean };

export default function RobotAttentionBanner({ robots, role, nameOf }: { robots: Row[]; role: string; nameOf: (robotId: string) => string }) {
  const { language } = useLanguage();
  const t = (id: string, en: string) => language === 'id' ? id : en;
  const [busy, setBusy] = useState(false);
  const [dismissed, setDismissed] = useState<string[]>([]);
  const operator = role.toUpperCase() === 'OPERATOR';

  const send = async (robotId: string, code: string, done: string) => {
    setBusy(true);
    try {
      const res = await fetch('/api/ws/command', {
        method: 'POST',
        headers: { 'content-type': 'application/json', ...csrfHeaders() },
        body: JSON.stringify({ code, data: { robot_id: robotId } }),
      });
      if (res.ok) { toast(done, 'success'); return; }
      const body = await res.json().catch(() => ({}));
      toast(`${t('Perintah ditolak', 'Command rejected')}: ${body.error ?? res.status}`, 'error');
    } catch {
      toast(t('Perintah gagal dikirim. Periksa koneksi.', 'Command was not sent. Check the connection.'), 'error');
    } finally {
      setBusy(false);
    }
  };

  const release = async (id: string) => {
    const name = nameOf(id);
    if (!(await confirmDialog({
      title: t(`Lepas henti darurat ${name}?`, `Release emergency stop on ${name}?`),
      message: t('Pastikan penyebabnya sudah ditangani dan area di sekitar robot aman. Setelah dilepas, robot kembali menerima perintah gerak.', 'Make sure the cause has been handled and the area around the robot is safe. Once released, the robot accepts motion commands again.'),
      confirmText: t('Lepas henti darurat', 'Release emergency stop'), danger: true,
    }))) return;
    await send(id, 'ESTOP_RESET', t(`Permintaan melepas henti darurat ${name} dikirim.`, `Release request for ${name} sent.`));
  };

  const move = async (id: string, code: 'INTERRUPT_CANCEL' | 'INTERRUPT_CONFIRM') => {
    const resume = code === 'INTERRUPT_CANCEL';
    const name = nameOf(id);
    if (!(await confirmDialog({
      title: resume ? t(`Lanjutkan perjalanan ${name}?`, `Resume ${name}?`) : t(`Pulangkan ${name}?`, `Send ${name} home?`),
      message: t('Robot akan BERGERAK. Pastikan jalur kosong dan ada orang di dekat robot. Bila misinya sudah dibatalkan, pilih pulangkan.', 'The robot will MOVE. Clear the route and keep someone near the robot. If the mission was cancelled, send it home instead.'),
      confirmText: resume ? t('Lanjutkan', 'Resume') : t('Pulangkan', 'Send home'),
    }))) return;
    await send(id, code, t('Perintah dikirim. Pantau robot.', 'Command sent. Monitor the robot.'));
  };

  const alerts = robots.flatMap((r): Alert[] => {
    const id = r.robot_id;
    const name = nameOf(id);
    const list: Alert[] = [];
    if (r.estopLatched) list.push({
      key: `${id}:estop`, danger: true, title: t(`${name}: henti darurat aktif`, `${name}: emergency stop active`),
      text: operator ? t('Semua perintah gerak ditolak sampai Anda melepasnya. Pastikan robot benar-benar diam.', 'All motion commands are rejected until you release it. Verify that the robot is stationary.')
        : t('Semua perintah gerak ditolak. Hubungi operator untuk melepasnya.', 'All motion commands are rejected. Ask an operator to release it.'),
      actions: operator ? <button type="button" className="btn-danger px-4 text-sm font-semibold" disabled={busy} onClick={() => void release(id)}>{t('Lepas henti darurat', 'Release emergency stop')}</button> : undefined,
    });
    else if (r.estopReleasedAt && operator) list.push({
      key: `${id}:released:${r.estopReleasedAt}`, title: t(`${name}: henti darurat sudah dilepas`, `${name}: emergency stop released`),
      text: t('Bila robot berhenti di tengah perjalanan, pilih lanjutkan atau pulangkan. Bila robot di samping pasien, tablet mengulang pelayanan dan robot bisa berputar setelah penjelasan selesai.', 'If the robot stopped mid-route, resume it or send it home. If it is at a bedside, the tablet restarts the service and the robot may rotate once the explanation ends.'), dismissible: true,
      actions: <>
        <button type="button" className="btn-secondary px-4 text-sm font-semibold" disabled={busy} onClick={() => void move(id, 'INTERRUPT_CANCEL')}>{t('Lanjutkan', 'Resume')}</button>
        <button type="button" className="btn-secondary px-4 text-sm font-semibold" disabled={busy} onClick={() => void move(id, 'INTERRUPT_CONFIRM')}>{t('Pulangkan', 'Send home')}</button>
      </>,
    });
    if (r.stuck) list.push({
      key: `${id}:stuck:${r.stuck.at}`, title: t(`${name}: robot tersangkut`, `${name}: robot is stuck`), dismissible: true,
      text: t('Robot berhenti dan tidak melanjutkan sendiri. Datangi robot, singkirkan halangan, lalu operator mengirim perintah baru.', 'The robot stopped and will not continue by itself. Go to the robot, clear the obstacle, then an operator sends a new command.'),
    });
    if (r.attention) list.push({
      key: `${id}:attention:${r.attention.at}`,
      title: r.attention.reason === 'IDENTITY_BLOCKED' ? t(`${name}: gelang pasien tidak cocok (tujuan ${r.attention.sequence})`, `${name}: wristband mismatch (stop ${r.attention.sequence})`)
        : r.attention.reason === 'NURSE_REQUEST' ? t(`${name}: pasien memanggil perawat (tujuan ${r.attention.sequence})`, `${name}: patient is asking for a nurse (stop ${r.attention.sequence})`)
        : t(`${name}: obat belum diambil (tujuan ${r.attention.sequence})`, `${name}: medication not collected (stop ${r.attention.sequence})`),
      text: r.attention.reason === 'NURSE_REQUEST' ? t('Pasien ingin bertanya. Datangi robot; penjelasan obat ditahan sebentar lalu dilanjutkan sendiri.', 'The patient has a question. Go to the robot; the explanation pauses briefly and then continues by itself.')
        : t('Datangi robot dan pilih langkah berikutnya di tablet. Robot menunggu di tempat, kecuali tablet diatur untuk membawa obat kembali bila tidak ada tanggapan.', 'Go to the robot and choose the next step on the tablet. It waits in place, unless the tablet is set to take the medication back when nobody responds.'),
    });
    return list;
  }).filter((a) => !dismissed.includes(a.key));

  if (!alerts.length) return null;
  return (
    <section aria-label={t('Perlu tindak lanjut', 'Needs attention')} className="shrink-0 px-4 md:px-8 pt-3 space-y-2">
      {alerts.map((a) => (
        <div key={a.key} role="alert" className={`${a.danger ? 'status-danger' : 'status-warning'} rounded-xl px-4 py-3 flex flex-wrap items-center gap-3`}>
          {a.danger ? <OctagonX size={20} aria-hidden="true" /> : <AlertTriangle size={20} aria-hidden="true" />}
          <div className="flex-1 min-w-[14rem]"><p className="text-sm font-semibold">{a.title}</p><p className="text-sm">{a.text}</p></div>
          {a.actions}
          {a.dismissible && <button type="button" className="btn-ghost px-3 text-sm" onClick={() => setDismissed((d) => [...d, a.key])}>{t('Tutup', 'Dismiss')}</button>}
        </div>
      ))}
    </section>
  );
}
