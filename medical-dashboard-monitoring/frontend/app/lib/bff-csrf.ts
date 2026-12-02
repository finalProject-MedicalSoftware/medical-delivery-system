import type { NextRequest } from 'next/server';

/** Same-origin plus double-submit cookie check for cookie-authenticated BFF mutations. */
export function validBffMutation(req: NextRequest): boolean {
  const origin = req.headers.get('origin');
  if (origin !== req.nextUrl.origin) return false;
  const token = req.headers.get('x-xsrf-token');
  const cookie = req.cookies.get('XSRF-TOKEN')?.value;
  if (!token || !cookie) return false;
  try { return token === decodeURIComponent(cookie); } catch { return false; }
}
