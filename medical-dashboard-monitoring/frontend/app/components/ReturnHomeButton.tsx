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
    !simulated ? 'Kirim robot fisik terpilih kembali ke titik homebase (harus ada orang mengawasi)' :
    'Kirim robot simulator terpilih ke waypoint HOMEBASE pada peta aktif';

  const returnHome = async () => {
    if (busy || unavailable) return;
    const id = robotId;
    if (!(await confirmDialog({
      title: `Kembali ke homebase ${id}?`,
      message: simulated
        ? 'Robot simulator harus IDLE dan peta aktif harus memiliki satu waypoint HOMEBASE tanpa kaitan ruang/kasur. Perintah yang diterima belum membuktikan robot sudah tiba.'
        : 'Robot FISIK akan bergerak ke titik homebase. Pastikan jalur kosong dan ada orang di dekat robot untuk menekan Stop. Robot harus tidak menjalankan misi. Perintah diterima belum membuktikan robot sudah tiba.',
      confirmText: 'Kirim ke homebase',
    }))) return;
    setBusy(true);
    try {
      await request(`robots/${encodeURIComponent(id)}/return-home`, { method: 'POST' });
      toast(`Perintah pulang dikirim ke ${simulated ? 'simulator' : 'robot'} ${id}. Pantau robot hingga benar-benar tiba.`, 'success');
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
