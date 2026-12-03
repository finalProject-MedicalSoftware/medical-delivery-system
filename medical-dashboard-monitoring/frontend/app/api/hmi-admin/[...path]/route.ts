import { NextRequest, NextResponse } from 'next/server';

export const dynamic = 'force-dynamic';

function endpoint(): string | null {
  try {
    const value = process.env.HMI_ADMIN_BACKEND_URL;
    if (!value) return null;
    const url = new URL(value);
    if (url.protocol !== 'https:' || url.username || url.password || url.search || url.hash ||
        url.pathname !== '/') return null;
    return url.origin;
  } catch { return null; }
}

function target(parts: string[], method: string): string | null {
  if (method === 'GET' && parts.length === 1 && parts[0] === 'availability') return 'hmi/admin/availability';
  if (method === 'GET' && parts.length === 1 && parts[0] === 'devices') return 'hmi/admin/devices';
  if (method === 'GET' && parts.length === 1 && parts[0] === 'robots') return 'robots/registry';
  if (method === 'POST' && parts.length === 1 && parts[0] === 'reauth') return 'auth/reauth';
  if (method === 'POST' && parts.length === 1 && parts[0] === 'devices') return 'hmi/admin/devices';
  if (method === 'POST' && parts.length === 3 && parts[0] === 'devices' &&
      /^[0-9a-fA-F-]{36}$/.test(parts[1]) && ['approve', 'revoke'].includes(parts[2]))
    return `hmi/admin/devices/${parts[1]}/${parts[2]}`;
  return null;
}

async function forward(req: NextRequest, ctx: { params: Promise<{ path: string[] }> }) {
  const { path } = await ctx.params;
  const destination = target(path, req.method);
  if (!destination) return NextResponse.json({ error: 'HMI_ROUTE_NOT_ALLOWED' }, { status: 404 });
  const origin = endpoint();
  if (!origin) {
    if (destination === 'hmi/admin/availability')
      return NextResponse.json({ connectionConfigured: false, integrationEnabled: null, clinicalEnabled: null });
    return NextResponse.json({ error: 'HMI_HTTPS_BACKEND_NOT_CONFIGURED' }, { status: 503 });
  }
  const headers = new Headers();
  const cookie = req.headers.get('cookie');
  if (cookie) headers.set('cookie', cookie);
  const csrf = req.headers.get('x-xsrf-token');
  if (csrf) headers.set('x-xsrf-token', csrf);
  if (req.method === 'POST') headers.set('content-type', 'application/json');
  const body = req.method === 'POST' ? await req.arrayBuffer() : undefined;
  if (body && body.byteLength > 4096) return NextResponse.json({ error: 'HMI_REQUEST_TOO_LARGE' }, { status: 413 });
  try {
    const response = await fetch(`${origin}/api/v1/${destination}`, {
      method: req.method, headers, body, cache: 'no-store', redirect: 'manual',
    });
    const responseHeaders = new Headers({ 'cache-control': 'no-store' });
    const contentType = response.headers.get('content-type');
    if (contentType) responseHeaders.set('content-type', contentType);
    const cookies = (response.headers as Headers & { getSetCookie?: () => string[] }).getSetCookie?.() || [];
    for (const value of cookies) responseHeaders.append('set-cookie', value);
    return new NextResponse(await response.arrayBuffer(), { status: response.status, headers: responseHeaders });
  } catch {
    return NextResponse.json({ error: 'HMI_BACKEND_UNAVAILABLE' }, { status: 502 });
  }
}

export { forward as GET, forward as POST };
