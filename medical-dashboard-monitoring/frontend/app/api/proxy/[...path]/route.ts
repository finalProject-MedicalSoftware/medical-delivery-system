import {NextRequest,NextResponse} from 'next/server';
import { simrsUrl } from '../../../lib/ws-config.server';
export const dynamic = 'force-dynamic';
async function forward(req:NextRequest,ctx:{params:Promise<{path:string[]}>}){
 const {path}=await ctx.params;
 // Endpoint perangkat (robot/tablet) di backend sengaja tanpa login; jangan bisa dijangkau lewat domain publik dashboard.
 if(/^(robot-maps\/upload|hmi\/device|voice\/device)(\/|$)/i.test(path.join('/'))) return NextResponse.json({error:'Not found'},{status:404});
 const parts=path.map(encodeURIComponent).join('/');
 const url=`${simrsUrl()}/api/v1/${parts}${req.nextUrl.search}`;
 const headers=new Headers();
 const proto=req.headers.get('x-forwarded-proto');
 if(proto) headers.set('x-forwarded-proto', proto);
 const cookie=req.headers.get('cookie');
 if(cookie) headers.set('cookie', cookie);
 const authorization=req.headers.get('authorization');
 if(authorization) headers.set('authorization', authorization);
 const csrf=req.headers.get('x-xsrf-token');
 if(csrf) headers.set('x-xsrf-token', csrf);
 const body=['GET','HEAD'].includes(req.method)?undefined:await req.arrayBuffer();
 if(body && req.headers.get('content-type'))headers.set('content-type',req.headers.get('content-type')!);
 try{
  const response=await fetch(url,{method:req.method,headers,body,cache:'no-store',redirect:'manual'});
  const outHeaders=new Headers(); const ct=response.headers.get('content-type');if(ct)outHeaders.set('content-type',ct);
  const setCookies = (response.headers as Headers & { getSetCookie?: () => string[] }).getSetCookie?.() || [];
  if (setCookies.length) setCookies.forEach((cookie) => outHeaders.append('set-cookie', cookie));
  outHeaders.set('cache-control','no-store');
  return new NextResponse(await response.arrayBuffer(),{status:response.status,headers:outHeaders});
 }catch{return NextResponse.json({error:'Backend unavailable'}, {status:502})}
}
export {forward as GET, forward as POST, forward as PUT, forward as PATCH, forward as DELETE};
