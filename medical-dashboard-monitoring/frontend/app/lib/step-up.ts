/** One-use, action-bound reauthentication for sensitive Settings changes. */
export async function stepUp(request: (path: string, init?: RequestInit) => Promise<unknown>, action: string): Promise<void> {
  const password = window.prompt('Masukkan password akun untuk mengonfirmasi perubahan ini:');
  if (!password) throw new Error('Autentikasi ulang dibatalkan.');
  await request('auth/reauth', {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ action, password }),
  });
}
