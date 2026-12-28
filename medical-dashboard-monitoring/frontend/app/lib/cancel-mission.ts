import { confirmDialog, toast } from '../components/Feedback';

type Request = (path: string, options?: RequestInit) => Promise<any>;

/** Batalkan misi (PERAWAT). Robot mengosongkan seluruh antrean, jadi semua tujuan manifest yang sama ikut batal. false = tidak jadi. */
export async function cancelMission(request: Request, id: string, language: string): Promise<boolean> {
  const t = (idText: string, enText: string) => (language === 'id' ? idText : enText);
  const ok = await confirmDialog({
    title: t('Batalkan misi ini?', 'Cancel this mission?'),
    message: t(
      'Semua pasien dalam perjalanan yang sama ikut dibatalkan. Bila sedang berjalan, robot berhenti lalu BERGERAK kembali ke titik awal; pastikan jalurnya kosong.',
      'Every patient on the same trip is cancelled too. If the robot is driving, it stops and then MOVES back to its home point; keep the path clear.'),
    danger: true,
    confirmText: t('Batalkan misi', 'Cancel mission'),
    cancelText: t('Kembali', 'Back'),
  });
  if (!ok) return false;
  const result = await request(`missions/${id}/cancel`, { method: 'POST' });
  if (result?.robotNotified === false) {
    toast(t('Misi dibatalkan, tetapi robot tidak menerima perintah. Periksa robot secara langsung.',
      'Mission cancelled, but the robot did not receive the command. Check the robot in person.'), 'error');
  } else {
    toast(t('Misi dibatalkan.', 'Mission cancelled.'), 'success');
  }
  return true;
}
