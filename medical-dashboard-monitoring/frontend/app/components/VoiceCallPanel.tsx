'use client';

import { useCallback, useEffect, useRef, useState } from 'react';
import { Mic, MicOff, Phone, PhoneOff, Volume2 } from 'lucide-react';
import { useApp } from './AppShell';
import { useLanguage } from './LanguageProvider';
import { csrfHeaders } from '../lib/csrf';
import { robotLabel } from '../lib/robot-roster';

type CallEvent = { seq: number; code: string; data: Record<string, unknown> };
type EventView = { callId: string; state: string; latestSeq: number; events: CallEvent[] };
type Availability = { available: boolean; reason: string; robotId: string; simulatedOnly: boolean };
type PatientRequest = { requestId: string; robotId: string; state: string; createdAt: string;
  expiresAt: string; locationVerified: boolean; locationLabel: string };

const terminal = new Set(['ENDED', 'DECLINED', 'FAILED', 'TIMED_OUT']);
const stun = (process.env.NEXT_PUBLIC_VOICE_STUN_URLS || '').split(',').map((url) => url.trim())
  .filter((url) => /^stuns?:[^\s]+$/i.test(url));

const voiceErrorEnglish = new Map<string, string>([
  ["Permintaan komunikasi pasien belum tersedia.","Patient communication requests are unavailable."],
  ["Koneksi terputus; server akan menutup panggilan melalui timeout.","Connection lost. The server will end the call when it times out."],
  ["Ketersediaan robot tidak dapat diperiksa.","Could not check robot availability."],
  ["Mikrofon memerlukan HTTPS atau localhost pada perangkat ini.","Microphone access requires HTTPS or localhost on this device."],
  ["Browser mengembalikan track video; panggilan dibatalkan.","The browser supplied a video track. The call was cancelled."],
  ["Izin mikrofon ditolak. Izinkan mikrofon lalu coba lagi.","Microphone access was denied. Allow access and try again."],
  ["Mikrofon tidak ditemukan.","No microphone found."],
  ["Panggilan tidak dapat dimulai.","Could not start the call."],
  ["Panggilan dimulai, tetapi permintaan belum dapat ditandai ditangani.","The call started, but the request could not be marked as handled."],
  ["Permintaan tidak dapat ditandai ditangani.","Could not mark the request as handled."],
  ["Signaling gagal.","Signaling failed."],
  ["Speaker tidak dapat diputar.","Could not play audio on the speaker."],
  ["Perangkat speaker tidak dapat dipilih.","Could not select the speaker."],
]);

const voiceReason: Record<string, [string, string]> = {
  TABLET_OFFLINE: ['tablet robot tidak tersambung', 'the robot tablet is not connected'],
  ROBOT_NOT_AT_BED: ['robot belum berhenti di samping pasien', 'the robot is not at a bedside'],
  STOP_NOT_VERIFIABLE: ['belum ada misi yang tiba', 'no mission has arrived yet'],
  ROBOT_BUSY: ['robot sedang dalam panggilan lain', 'the robot is in another call'],
  VOICE_SAFETY_APPROVAL_PENDING: ['panggilan ke robot fisik belum diaktifkan', 'calls to the physical robot are not enabled'],
  GATEWAY_UNAVAILABLE: ['gateway tidak menjawab', 'the gateway is not responding'],
  GATEWAY_NOT_CONFIGURED: ['gateway belum dikonfigurasi', 'the gateway is not configured'],
};

export default function VoiceCallPanel({ compact = false }: { compact?: boolean }) {
  const [showManual, setShowManual] = useState(false);
  const { language } = useLanguage();
  const locale = language === 'id' ? 'id-ID' : 'en-US';
  const errorText = (message: string) => language === 'id' ? message :
    voiceErrorEnglish.get(message) ?? message.replace(/^Panggilan belum tersedia: /, 'Call unavailable: ');
  const t = (id: string, en: string) => language === 'id' ? id : en;
  const reasonText = (reason: string) => {
    const known = voiceReason[reason];
    return known ? known[language === 'id' ? 0 : 1] : reason;
  };
  const { user, robots, request } = useApp();
  const [robotId, setRobotId] = useState('');
  const [availability, setAvailability] = useState<Availability | null>(null);
  const [patientRequests, setPatientRequests] = useState<PatientRequest[]>([]);
  const [requestError, setRequestError] = useState('');
  const [callId, setCallId] = useState('');
  const [state, setState] = useState('IDLE');
  const [error, setError] = useState('');
  const [muted, setMuted] = useState(false);
  const [seconds, setSeconds] = useState(0);
  const [speakerIssue, setSpeakerIssue] = useState(false);
  const [outputs, setOutputs] = useState<MediaDeviceInfo[]>([]);
  const local = useRef<MediaStream | null>(null);
  const peer = useRef<RTCPeerConnection | null>(null);
  const audio = useRef<HTMLAudioElement | null>(null);
  const activeId = useRef('');
  const latest = useRef(0);
  const offerSent = useRef(false);
  const offerReady = useRef(false);
  const localIce = useRef<string[]>([]);
  const pendingIce = useRef<RTCIceCandidateInit[]>([]);
  const closing = useRef(false);

  useEffect(() => {
    if (!robotId && robots.length) setRobotId(robots[0].robotId);
  }, [robotId, robots]);

  useEffect(() => {
    if (user?.role?.toUpperCase() !== 'PERAWAT' || !robotId || callId) return;
    let live = true;
    const refresh = () => request(`voice/web/availability/${encodeURIComponent(robotId)}`)
      .then((result: Availability) => { if (live) setAvailability(result); })
      .catch(() => { if (live) setAvailability({ available: false, reason: 'Fitur panggilan belum aktif', robotId, simulatedOnly: true }); });
    void refresh();
    const timer = window.setInterval(() => void refresh(), 5000);
    return () => { live = false; window.clearInterval(timer); };
  }, [user?.role, robotId, callId, request]);

  const refreshPatientRequests = useCallback(async () => {
    try {
      const rows: PatientRequest[] = await request('voice/web/patient-requests?limit=20');
      setPatientRequests(rows);
      setRequestError('');
    } catch {
      setPatientRequests([]);
      setRequestError('Permintaan komunikasi pasien belum tersedia.');
    }
  }, [request]);

  useEffect(() => {
    if (user?.role?.toUpperCase() !== 'PERAWAT') return;
    void refreshPatientRequests();
    const timer = window.setInterval(() => void refreshPatientRequests(), 5000);
    return () => window.clearInterval(timer);
  }, [user?.role, refreshPatientRequests]);

  const release = useCallback(() => {
    peer.current?.close();
    peer.current = null;
    local.current?.getTracks().forEach((track) => track.stop());
    local.current = null;
    if (audio.current) audio.current.srcObject = null;
    pendingIce.current = [];
    offerSent.current = false;
    offerReady.current = false;
    localIce.current = [];
    activeId.current = '';
  }, []);

  const end = useCallback(async (reason = 'HANGUP') => {
    if (closing.current) return;
    closing.current = true;
    const id = activeId.current;
    release();
    setCallId('');
    setState('ENDED');
    if (id) {
      try { await request(`voice/web/calls/${id}/end`, { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ reason }) }); }
      catch { setError('Koneksi terputus; server akan menutup panggilan melalui timeout.'); }
    }
    closing.current = false;
  }, [release, request]);

  const sendSignal = useCallback(async (id: string, kind: string, payload: string) => {
    await request(`voice/web/calls/${id}/signal`, { method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ kind, payload }) });
  }, [request]);

  const start = async (targetRobotId = robotId): Promise<boolean> => {
    if (callId || !targetRobotId) return false;
    setError('');
    let eligible: Availability;
    try {
      eligible = await request(`voice/web/availability/${encodeURIComponent(targetRobotId)}`);
    } catch {
      setError('Ketersediaan robot tidak dapat diperiksa.');
      return false;
    }
    if (!eligible.available) {
      setError(`Panggilan belum tersedia: ${reasonText(eligible.reason)}`);
      return false;
    }
    if (!window.isSecureContext || !navigator.mediaDevices?.getUserMedia) {
      setError('Mikrofon memerlukan HTTPS atau localhost pada perangkat ini.');
      return false;
    }
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true, video: false });
      if (stream.getVideoTracks().length) {
        stream.getTracks().forEach((track) => track.stop());
        throw new Error('Browser mengembalikan track video; panggilan dibatalkan.');
      }
      local.current = stream;
      if ('setSinkId' in HTMLMediaElement.prototype) {
        void navigator.mediaDevices.enumerateDevices().then((devices) =>
          setOutputs(devices.filter((device) => device.kind === 'audiooutput'))).catch(() => setOutputs([]));
      }
      const created = await request('voice/web/calls', { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ robotId: targetRobotId }) });
      const id = String(created.callId);
      activeId.current = id;
      latest.current = 0;
      offerSent.current = false;
      offerReady.current = false;
      closing.current = false;
      const connection = new RTCPeerConnection({ iceServers: stun.map((urls) => ({ urls })) });
      peer.current = connection;
      stream.getAudioTracks().forEach((track) => connection.addTrack(track, stream));
      connection.onicecandidate = (event) => {
        if (event.candidate && activeId.current === id) {
          const value = JSON.stringify(event.candidate.toJSON());
          if (!offerReady.current) localIce.current.push(value);
          else void sendSignal(id, 'ice', value).catch(() => void end('SIGNAL_FAILED'));
        }
      };
      connection.ontrack = (event) => {
        if (!audio.current || event.track.kind !== 'audio') return;
        audio.current.srcObject = event.streams[0] || new MediaStream([event.track]);
        void audio.current.play().then(() => setSpeakerIssue(false)).catch(() => setSpeakerIssue(true));
      };
      connection.onconnectionstatechange = () => {
        if (connection.connectionState === 'connected') {
          setState('CONNECTED');
          void request(`voice/web/calls/${id}/connected`, { method: 'POST' }).catch(() => void end('STATUS_FAILED'));
        } else if (connection.connectionState === 'failed' || connection.connectionState === 'closed') {
          if (activeId.current === id && !closing.current) void end('WEBRTC_FAILED');
        } else if (connection.connectionState === 'connecting') setState('CONNECTING');
      };
      setCallId(id);
      setState('REQUESTED');
      setSeconds(0);
      return true;
    } catch (problem) {
      const failedId = activeId.current;
      release();
      if (failedId) void request(`voice/web/calls/${failedId}/end`, { method: 'POST',
        headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ reason: 'START_FAILED' }) }).catch(() => {});
      setState('FAILED');
      const name = problem instanceof DOMException ? problem.name : '';
      setError(name === 'NotAllowedError' ? 'Izin mikrofon ditolak. Izinkan mikrofon lalu coba lagi.'
        : name === 'NotFoundError' ? 'Mikrofon tidak ditemukan.'
        : problem instanceof Error ? problem.message : 'Panggilan tidak dapat dimulai.');
      return false;
    }
  };

  const callForPatient = async (item: PatientRequest) => {
    setRobotId(item.robotId);
    if (!await start(item.robotId)) return;
    try {
      await request(`voice/web/patient-requests/${encodeURIComponent(item.requestId)}/ack`, { method: 'POST' });
      await refreshPatientRequests();
    } catch {
      setRequestError('Panggilan dimulai, tetapi permintaan belum dapat ditandai ditangani.');
    }
  };

  useEffect(() => {
    if (!callId) return;
    let live = true;
    let polling = false;
    const poll = async () => {
      if (polling) return;
      polling = true;
      try {
        const result: EventView = await request(`voice/web/calls/${callId}/events?since=${latest.current}`);
        if (!live || activeId.current !== callId) return;
        latest.current = result.latestSeq;
        if (terminal.has(result.state)) { await end(result.state === 'DECLINED' ? 'DECLINED' : 'REMOTE_END'); return; }
        for (const event of result.events) {
          if (event.code === 'CALL_ACCEPT' && !offerSent.current && peer.current) {
            offerSent.current = true;
            setState('CONNECTING');
            const offer = await peer.current.createOffer();
            await peer.current.setLocalDescription(offer);
            await sendSignal(callId, 'offer', offer.sdp || '');
            offerReady.current = true;
            for (const ice of localIce.current) await sendSignal(callId, 'ice', ice);
            localIce.current = [];
          } else if (event.code === 'CALL_DECLINE' || event.code === 'CALL_END') {
            await end(event.code === 'CALL_DECLINE' ? 'DECLINED' : 'REMOTE_END');
            return;
          } else if (event.code === 'CALL_SIGNAL' && event.data.from === 'HMI' && peer.current) {
            if (event.data.kind === 'answer') {
              await peer.current.setRemoteDescription({ type: 'answer', sdp: String(event.data.payload) });
              for (const ice of pendingIce.current) await peer.current.addIceCandidate(ice);
              pendingIce.current = [];
            } else if (event.data.kind === 'ice') {
              const ice = JSON.parse(String(event.data.payload)) as RTCIceCandidateInit;
              if (peer.current.remoteDescription) await peer.current.addIceCandidate(ice);
              else pendingIce.current.push(ice);
            }
          }
        }
      } catch (problem) {
        if (live) { setError(problem instanceof Error ? problem.message : 'Signaling gagal.'); await end('SIGNAL_FAILED'); }
      } finally { polling = false; }
    };
    void poll();
    const timer = window.setInterval(() => void poll(), 1000);
    return () => { live = false; window.clearInterval(timer); };
  }, [callId, request, sendSignal, end]);

  useEffect(() => {
    if (state !== 'CONNECTED') return;
    const timer = window.setInterval(() => setSeconds((current) => current + 1), 1000);
    return () => window.clearInterval(timer);
  }, [state]);

  useEffect(() => {
    const onLeave = () => {
      const id = activeId.current;
      if (!id) return;
      release();
      void fetch(`/api/proxy/voice/web/calls/${id}/end`, { method: 'POST', keepalive: true,
        credentials: 'include', headers: { ...csrfHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ reason: 'PAGE_CLOSED' }) }).catch(() => {});
    };
    window.addEventListener('pagehide', onLeave);
    return () => { window.removeEventListener('pagehide', onLeave); onLeave(); };
  }, [release]);

  if (user?.role?.toUpperCase() !== 'PERAWAT') return null;
  return <div className="space-y-3">
  <section className={compact ? 'nurse-requests space-y-3' : 'glass-panel p-4 space-y-3'} aria-label={t('Permintaan komunikasi pasien', 'Patient communication requests')}>
    <h2 className="font-semibold">{t('Permintaan Komunikasi Pasien', 'Patient Communication Requests')}
      {patientRequests.length > 0 && <span className="ml-2 rounded-full bg-amber-100 px-2 py-0.5 text-xs text-amber-800">{patientRequests.length}</span>}
    </h2>
    {!compact && <p className="text-xs txt-sec">{t('Permintaan dari HMI tidak memulai panggilan otomatis. Perawat harus memilih Panggil Suara.', 'HMI requests require a nurse to start a voice call.')}</p>}
    {patientRequests.length === 0 && !requestError && <p className="text-xs txt-sec">{t('Belum ada permintaan aktif.', 'No active requests.')}</p>}
    {patientRequests.map((item) => <div key={item.requestId} className={compact ? 'nurse-request-row' : 'flex flex-wrap items-center justify-between gap-2 rounded-lg border border-base p-3 text-sm'}>
      <div><span className="font-semibold">Robot {robotLabel(robots, item.robotId)}</span>
        <span className="block text-xs txt-sec">{item.locationLabel} · {new Date(item.createdAt).toLocaleString(locale)} · {item.state}</span></div>
      <div className="flex flex-wrap gap-2">
        {!compact && <button type="button" className="btn-secondary text-xs" onClick={() => setRobotId(item.robotId)}>{t('Lihat', 'View')}</button>}
        <button type="button" className="btn-primary text-xs" disabled={!!callId}
          onClick={() => void callForPatient(item)}>{t('Panggil Suara', 'Start voice call')}</button>
        <button type="button" className="btn-secondary text-xs" onClick={() => {
          void request(`voice/web/patient-requests/${encodeURIComponent(item.requestId)}/ack`, { method: 'POST' })
            .then(() => refreshPatientRequests()).catch(() => setRequestError('Permintaan tidak dapat ditandai ditangani.'));
        }}>{t('Tandai Ditangani', 'Mark as handled')}</button>
      </div>
    </div>)}
    {requestError && <p role="alert" className="text-xs text-error">{errorText(requestError)}</p>}
  </section>
  {compact && !callId && <button type="button" className="text-accent text-sm font-semibold" aria-expanded={showManual} onClick={() => setShowManual(value => !value)}>
    {showManual ? t('Tutup kontrol panggilan', 'Hide call controls') : t('Panggilan suara manual', 'Manual voice call')}
  </button>}
  <section className={compact ? 'space-y-3' : 'glass-panel p-4 space-y-3'} aria-label={t('Panggilan suara', 'Voice call')}
    hidden={compact && !callId && !showManual && !error}>
    <div className="flex flex-wrap items-center justify-between gap-3">
      <div><h2 className="font-semibold flex items-center gap-2"><Phone size={17} /> {t('Panggilan Suara', 'Voice Call')}</h2>
        <p className="text-xs txt-sec">{t('Audio saja. Tidak direkam. HMI harus menerima panggilan.', 'Audio only. Calls are not recorded. The HMI must accept the call.')}</p></div>
      <div className="flex flex-wrap gap-2 items-center">
        <select className="input-field text-sm" aria-label={t('Robot untuk panggilan', 'Robot for the call')} value={robotId}
          disabled={!!callId} onChange={(event) => setRobotId(event.target.value)}>
          {robots.map((robot) => <option key={robot.robotId} value={robot.robotId}>{robot.name || robot.robotId}</option>)}
        </select>
        {!callId ? <button className="btn-primary text-sm flex gap-2 items-center" type="button"
          disabled={!availability?.available} onClick={() => void start()}><Phone size={16} /> {t('Panggil Suara', 'Start voice call')}</button>
          : <button className="btn-secondary text-sm flex gap-2 items-center" type="button"
              onClick={() => void end()}><PhoneOff size={16} /> {t('Akhiri', 'End call')}</button>}
      </div>
    </div>
    {!callId && <p className="text-xs txt-sec">{availability?.available
      ? availability.simulatedOnly ? t('Siap untuk uji panggilan pada stop simulasi yang valid.', 'Ready for a test call at a valid simulated stop.')
        : t('Robot berada di samping pasien. Tablet mengangkat otomatis.', 'The robot is at the bedside. The tablet answers automatically.')
      : `${t('Belum tersedia', 'Unavailable')}: ${availability ? reasonText(availability.reason) : t('memeriksa robot dan HMI', 'checking robot and HMI')}`}</p>}
    {callId && <div className="flex flex-wrap items-center gap-3 text-sm">
      <span role="status">Status: {state} · {Math.floor(seconds / 60).toString().padStart(2, '0')}:{(seconds % 60).toString().padStart(2, '0')}</span>
      <button type="button" className="btn-secondary text-xs flex gap-1 items-center" onClick={() => {
        const next = !muted; local.current?.getAudioTracks().forEach((track) => { track.enabled = !next; }); setMuted(next);
      }}>{muted ? <MicOff size={14} /> : <Mic size={14} />}{muted ? t('Nyalakan mikrofon', 'Unmute microphone') : t('Bisukan', 'Mute microphone')}</button>
      {speakerIssue && <button type="button" className="btn-secondary text-xs" onClick={() =>
        void audio.current?.play().then(() => setSpeakerIssue(false)).catch(() => setError('Speaker tidak dapat diputar.'))}>
        <Volume2 size={14} /> {t('Aktifkan speaker', 'Enable speaker')}</button>}
      {outputs.length > 1 && <select className="input-field text-xs" aria-label={t('Pilih speaker', 'Select speaker')} defaultValue=""
        onChange={(event) => {
          const output = audio.current as (HTMLAudioElement & { setSinkId?: (id: string) => Promise<void> }) | null;
          void output?.setSinkId?.(event.target.value).catch(() => setError('Perangkat speaker tidak dapat dipilih.'));
        }}>
        <option value="">{t('Speaker bawaan', 'Default speaker')}</option>
        {outputs.map((device, index) => <option key={device.deviceId || index} value={device.deviceId}>
          {device.label || `Speaker ${index + 1}`}</option>)}
      </select>}
    </div>}
    <audio ref={audio} autoPlay controls aria-label={t('Audio dari HMI', 'Audio from the HMI')} className={callId ? 'w-full max-w-sm' : 'hidden'} />
    {error && <p role="alert" className="text-sm text-error">{errorText(error)}</p>}
  </section></div>;
}
