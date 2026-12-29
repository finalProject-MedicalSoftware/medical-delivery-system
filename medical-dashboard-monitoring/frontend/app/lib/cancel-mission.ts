import { confirmDialog, toast } from '../components/Feedback';

type Request = (path: string, options?: RequestInit) => Promise<any>;
type CancelOutcome = { reconciliationRequired?: boolean; commandOutcome?: string; robotNotified?: boolean };

/** Permintaan pembatalan PERAWAT. false berarti dialog ditutup tanpa mengirim. */
export async function cancelMission(request: Request, id: string, language: string): Promise<false | CancelOutcome> {
  const t = (idText: string, enText: string) => (language === 'id' ? idText : enText);
  const ok = await confirmDialog({
    title: t('Batalkan misi ini?', 'Cancel this mission?'),
    message: t(
      'Permintaan ini dapat memengaruhi semua tujuan pada rute. Untuk robot fisik, periksa langsung hasil penghentian.',
      'This request may affect all destinations on the route. For a physical robot, verify the stop on site.'),
    danger: true,
    confirmText: t('Batalkan misi', 'Cancel mission'),
    cancelText: t('Kembali', 'Back'),
  });
  if (!ok) return false;
  const result: CancelOutcome = await request(`missions/${id}/cancel`, { method: 'POST' });
  if (result.reconciliationRequired) {
    toast(t('Permintaan pembatalan dicatat. Henti fisik belum terkonfirmasi.',
      'Cancellation requested. Physical stop is unconfirmed.'), 'error');
  } else if (result.robotNotified === false) {
    toast(t('Misi dibatalkan, tetapi robot tidak menerima perintah. Periksa robot secara langsung.',
      'Mission cancelled, but the robot did not receive the command. Check the robot in person.'), 'error');
  } else {
    toast(t('Misi dibatalkan.', 'Mission cancelled.'), 'success');
  }
  return result;
}
