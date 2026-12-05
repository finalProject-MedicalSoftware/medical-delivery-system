import { promptDialog } from '../components/Feedback';

/** One-use, action-bound reauthentication for sensitive Settings changes (dialog aplikasi, input password tersamar). */
export async function stepUp(request: (path: string, init?: RequestInit) => Promise<unknown>, action: string): Promise<void> {
  const password = await promptDialog({ title: 'Konfirmasi password', message: 'Masukkan password akun untuk mengonfirmasi perubahan ini.', inputLabel: 'Password', inputType: 'password', confirmText: 'Konfirmasi' });
  if (!password) throw new Error('Autentikasi ulang dibatalkan.');
  await request('auth/reauth', {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ action, password }),
  });
}
