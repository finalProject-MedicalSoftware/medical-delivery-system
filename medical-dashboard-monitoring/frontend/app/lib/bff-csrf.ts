import type { NextRequest } from 'next/server';

/**
 * Origin yang dilihat browser. Di Docker, Next mendengar di :3000 dalam container sedangkan browser memakai
 * port terpetakan (mis. localhost:3100), jadi req.nextUrl.origin tidak cocok. Header Host (atau X-Forwarded-Host
 * dari proxy) diisi browser untuk server tujuan, sehingga situs lain tetap tidak bisa menyamakan Origin-nya.
 */
function browserOrigin(req: NextRequest): string | null {
  const host = req.headers.get('x-forwarded-host')?.split(',')[0].trim() || req.headers.get('host');
  if (!host) return null;
  const proto = req.headers.get('x-forwarded-proto')?.split(',')[0].trim() || req.nextUrl.protocol.replace(':', '');
  return `${proto}://${host}`;
}

/** Same-origin plus double-submit cookie check for cookie-authenticated BFF mutations. */
export function validBffMutation(req: NextRequest): boolean {
  const origin = req.headers.get('origin');
  if (!origin || (origin !== req.nextUrl.origin && origin !== browserOrigin(req))) return false;
  const token = req.headers.get('x-xsrf-token');
  const cookie = req.cookies.get('XSRF-TOKEN')?.value;
  if (!token || !cookie) return false;
  try { return token === decodeURIComponent(cookie); } catch { return false; }
}
