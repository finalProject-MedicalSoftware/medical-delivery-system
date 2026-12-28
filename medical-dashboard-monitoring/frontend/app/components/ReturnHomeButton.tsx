'use client';

import { useState } from 'react';
import { House } from 'lucide-react';
import { confirmDialog, toast } from './Feedback';
import { useLanguage } from './LanguageProvider';

type Props = {
  robotId: string; name: string;
  simulated: boolean;
  request: (path: string, init?: RequestInit) => Promise<unknown>;
};

export default function ReturnHomeButton({ robotId, name, simulated, request }: Props) {
  const { language } = useLanguage();
  const t = (id: string, en: string) => language === 'id' ? id : en;
  const [busy, setBusy] = useState(false);
  const unavailable = !robotId;
  const reason = !robotId ? t('Pilih robot terlebih dahulu', 'Select a robot first') :
    !simulated ? t('Kirim robot fisik terpilih kembali ke titik homebase (harus ada orang mengawasi)', 'Send the selected physical robot to home base with someone supervising') :
    t('Kirim robot simulator terpilih ke waypoint HOMEBASE pada peta aktif', 'Send the selected simulated robot to the HOMEBASE waypoint on the active map');

  const returnHome = async () => {
    if (busy || unavailable) return;
    const id = robotId;
    if (!(await confirmDialog({
      title: t(`Kembali ke homebase ${name}?`, `Return ${name} to home base?`),
      message: simulated
        ? t('Robot simulator harus IDLE dan peta aktif harus memiliki satu waypoint HOMEBASE tanpa kaitan ruang/kasur. Perintah yang diterima belum membuktikan robot sudah tiba.', 'The simulated robot must be idle and the active map must have one HOMEBASE waypoint without a room or bed link. Command acceptance does not confirm arrival.')
        : t('Robot FISIK akan bergerak ke titik homebase. Pastikan jalur kosong dan ada orang di dekat robot untuk menekan Stop. Robot harus tidak menjalankan misi. Perintah diterima belum membuktikan robot sudah tiba.', 'The physical robot will move toward home base. Clear the route and make sure someone is near the robot to press Stop. The robot must not have an active mission. Command acceptance does not confirm arrival.'),
      confirmText: t('Kirim ke homebase', 'Send to home base'),
    }))) return;
    setBusy(true);
    try {
      await request(`robots/${encodeURIComponent(id)}/return-home`, { method: 'POST' });
      toast(t(`Perintah pulang dikirim ke ${simulated ? 'simulator' : 'robot'} ${name}. Pantau robot hingga tiba.`, `Return command sent to ${simulated ? 'simulator' : 'robot'} ${name}. Monitor the robot until it arrives.`), 'success');
    } catch (error) {
      toast(`${t('Gagal kembali ke homebase', 'Unable to return to home base')}: ${error instanceof Error ? error.message : t('perintah ditolak', 'command rejected')}`, 'error');
    } finally {
      setBusy(false);
    }
  };

  return (
    <button type="button" onClick={() => void returnHome()} disabled={busy || unavailable}
      className="btn-secondary inline-flex items-center gap-1.5 text-xs font-bold px-3 min-h-10 rounded-xl"
      aria-label={t(`Kembali ke homebase robot ${robotId ? name : 'terpilih'}`, `Return ${robotId ? name : 'selected robot'} to home base`)} title={reason}>
      <House size={16} /> <span className="hidden sm:inline">{busy ? t('Mengirim…', 'Sending…') : 'Homebase'}</span>
    </button>
  );
}
