'use client';

import { useState } from 'react';
import { House } from 'lucide-react';
import { confirmDialog, toast } from './Feedback';

type Props = {
  robotId: string;
  simulated: boolean;
  request: (path: string, init?: RequestInit) => Promise<unknown>;
};

export default function ReturnHomeButton({ robotId, simulated, request }: Props) {
  const [busy, setBusy] = useState(false);
  const unavailable = !robotId;
  const reason = !robotId ? 'Pilih robot terlebih dahulu' :
    !simulated ? 'Kembali ke homebase robot fisik belum terverifikasi' :
    'Kirim robot simulator terpilih ke waypoint HOMEBASE pada peta aktif';

  const returnHome = async () => {
    if (busy || unavailable) return;
    if (!simulated) {
      toast('Kembali ke homebase robot fisik belum terverifikasi. Tidak ada perintah gerak yang dikirim.', 'error');
      return;
    }
    const id = robotId;
    if (!(await confirmDialog({
      title: `Kembali ke homebase ${id}?`,
      message: 'Robot simulator harus IDLE dan peta aktif harus memiliki satu waypoint HOMEBASE tanpa kaitan ruang/kasur. Perintah yang diterima belum membuktikan robot sudah tiba.',
      confirmText: 'Kirim ke homebase',
    }))) return;
    setBusy(true);
    try {
      await request(`robots/${encodeURIComponent(id)}/return-home`, { method: 'POST' });
      toast(`Perintah pulang diterima simulator ${id}. Pantau status robot di Dashboard hingga selesai.`, 'success');
    } catch (error) {
      toast(`Gagal kembali ke homebase: ${error instanceof Error ? error.message : 'perintah ditolak'}`, 'error');
    } finally {
      setBusy(false);
    }
  };

  return (
    <button type="button" onClick={() => void returnHome()} disabled={busy || unavailable}
      className="btn-secondary inline-flex items-center gap-1.5 text-xs font-bold px-3 min-h-10 rounded-xl"
      aria-label={`Kembali ke homebase robot ${robotId || 'terpilih'}`} title={reason}>
      <House size={16} /> <span className="hidden sm:inline">{busy ? 'Mengirim…' : 'Homebase'}</span>
    </button>
  );
}
