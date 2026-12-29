'use client';

import { Suspense, useCallback, useEffect, useRef, useState } from 'react';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { ArrowLeft, ArrowRight, CalendarDays, Check, CheckCircle2, Clock3, Loader2, Search, Send, Trash2, UserRound } from 'lucide-react';
import { PageHeading } from '../components/NevoUI';
import { useApp } from '../components/AppShell';

type Patient = {
  id: string; mrn: string; fullName: string; roomCode: string | null; roomName: string | null;
  bedId: string | null; bedNumber: string | null; active: boolean; isInfectious: boolean;
  placementUpdatedAt: string; activeRequestCodes?: string[];
};
type Delivery = { requestCode: string; status: string; verificationStatus?: string; prescriptionItemId?: string; medicineName?: string };
type Waypoint = { id: string; name: string; room_code: string | null; bed_id: string | null; enabled: boolean };
/** compartmentNo 0..11 -> "Tray 1 (atas) · Komp. 3"; tray 1 = atas, kompartemen kiri ke kanan, 6 per tray. */
const PER_TRAY = 6;
function compartmentLabel(n: number): string {
  const tray = Math.floor(n / PER_TRAY) + 1;
  return `Tray ${tray} (${tray === 1 ? 'atas' : 'bawah'}) · Komp. ${(n % PER_TRAY) + 1}`;
}

type ChosenPatient = Patient & { waypointId: string; waypointName: string; compartmentNo: number; requestCodes: string[];
  approvedItems: { requestCode: string; medicineName: string; note: string }[] };
/** Status yang sudah pernah dikunjungi atau sedang dibawa robot: tidak ikut otomatis, perawat memilih sendiri. */
const RESEND_NOTES: Record<string, string> = {
  IN_TRANSIT: 'tercatat sedang dalam perjalanan',
  ARRIVED_AT_ROOM: 'sudah pernah tiba di ruangan',
  TABLET_CONFIRMED: 'sudah dikonfirmasi diambil di tablet',
  NOT_COLLECTED: 'tidak diambil pada pengiriman sebelumnya',
};
type Step = 1 | 2 | 3;
type Mode = 'NOW' | 'SCHEDULED';

function MissionContent() {
  const params = useSearchParams();
  const { request, robots, telemetry, selectedRobotId, selectRobot, selectedRobotConnected } = useApp();
  const [step, setStep] = useState<Step>(1);
  const [query, setQuery] = useState(params.get('mrn') ?? '');
  const [patients, setPatients] = useState<Patient[]>([]);
  const [nextCursor, setNextCursor] = useState<string | null>(null);
  const [searching, setSearching] = useState(false);
  const [patientLoadError, setPatientLoadError] = useState('');
  const [waypoints, setWaypoints] = useState<Waypoint[]>([]);
  const [mappingReady, setMappingReady] = useState(false);
  const [chosen, setChosen] = useState<ChosenPatient[]>([]);
  const [selectingMrn, setSelectingMrn] = useState<string | null>(null);
  const [mode, setMode] = useState<Mode>('NOW');
  const [scheduledLocal, setScheduledLocal] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState('');
  const [receipt, setReceipt] = useState<{ text: string; href: string; label: string } | null>(null);
  const pending = useRef<{ payload: string; requestId: string } | null>(null);
  const searchGeneration = useRef(0);

  const rawCapacity = Number(telemetry.compartmentCount);
  const capacity = Number.isInteger(rawCapacity) && rawCapacity > 0 ? rawCapacity : 0;
  const selectedRobot = robots.find((robot) => robot.robotId === selectedRobotId);
  const selectedMrns = new Set(chosen.map((patient) => patient.mrn));

  useEffect(() => {
    let live = true;
    request('mappings').then(async (rows: Array<{ id: string; kind: string; active: boolean }>) => {
      const active = Array.isArray(rows) ? rows.find((row) => row.kind === 'ROS' && row.active) : null;
      if (!active) throw new Error('Peta tujuan aktif belum tersedia.');
      const points = await request(`maps/${active.id}/waypoints`);
      if (live) { setWaypoints(Array.isArray(points) ? points : []); setMappingReady(true); }
    }).catch((problem: unknown) => {
      if (live) { setMappingReady(false); setError(problem instanceof Error ? problem.message : 'Tujuan pasien belum tersedia.'); }
    });
    return () => { live = false; };
  }, [request]);

  const loadPatients = useCallback(async (cursor = '', append = false) => {
    const generation = ++searchGeneration.current;
    setSearching(true);
    setPatientLoadError('');
    try {
      const result = await request(`integrations/simrs/patients?query=${encodeURIComponent(query.trim())}&limit=8${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`);
      if (generation !== searchGeneration.current) return;
      if (!Array.isArray(result?.patients)) throw new Error('Format daftar pasien SIMRS tidak sesuai kontrak.');
      const rows: Patient[] = result.patients;
      setPatients((current) => append ? [...current, ...rows] : rows);
      setNextCursor(result?.nextCursor ?? null);
    } catch {
      if (generation !== searchGeneration.current) return;
      setPatients([]); setNextCursor(null);
      setPatientLoadError('Data pasien SIMRS tidak dapat dimuat. Periksa koneksi integrasi, lalu coba lagi.');
    } finally {
      if (generation === searchGeneration.current) setSearching(false);
    }
  }, [query, request]);

  useEffect(() => {
    const timer = window.setTimeout(() => void loadPatients(), 250);
    return () => { window.clearTimeout(timer); searchGeneration.current += 1; };
  }, [loadPatients]);

  const waypointFor = (patient: Patient) =>
    waypoints.find((point) => point.enabled && point.room_code === patient.roomCode && point.bed_id === patient.bedId);

  const patientIssue = (patient: Patient): string | null => {
    if (!patient.active || !patient.roomCode || !patient.bedId || !patient.placementUpdatedAt) return 'Penempatan pasien belum aktif';
    if (!patient.isInfectious) return 'Belum memenuhi kriteria pengantaran';
    if (!patient.activeRequestCodes?.length) return 'Tidak ada permintaan obat aktif';
    if (!mappingReady) return 'Tujuan kasur belum tersedia';
    if (!waypointFor(patient)) return 'Tujuan kasur belum dipetakan';
    if (!selectedRobotId || capacity === 0) return 'Kapasitas robot belum diketahui';
    if (chosen.length >= capacity && !selectedMrns.has(patient.mrn)) return 'Semua kompartemen sudah terpakai';
    return null;
  };

  const choosePatient = async (patient: Patient) => {
    if (selectedMrns.has(patient.mrn) || selectingMrn) return;
    const issue = patientIssue(patient);
    if (issue) { setError(`${patient.fullName}: ${issue}.`); return; }
    setSelectingMrn(patient.mrn); setError('');
    try {
      const response = await request(`integrations/simrs/patient/${encodeURIComponent(patient.mrn)}`);
      const detail: Patient | undefined = response?.patient;
      const deliveries: Delivery[] = Array.isArray(response?.activeDeliveries) ? response.activeDeliveries : [];
      const approved = deliveries.filter((delivery) => delivery.verificationStatus === 'APPROVED' &&
        typeof delivery.prescriptionItemId === 'string' && delivery.prescriptionItemId.length > 0);
      const codes = [...new Set(approved.map((delivery) => delivery.requestCode).filter((code): code is string => typeof code === 'string' && code.length > 0))];
      if (!detail?.active || !detail.isInfectious || !detail.roomCode || !detail.bedId ||
          !detail.placementUpdatedAt || codes.length === 0) throw new Error('Data pasien atau permintaan obat tidak lagi memenuhi syarat.');
      const waypoint = waypointFor(detail);
      if (!waypoint) throw new Error('Tujuan kasur belum dipetakan. Hubungi Operator.');
      setChosen((current) => {
        if (current.some((item) => item.mrn === detail.mrn)) return current;
        const used = new Set(current.map((item) => item.compartmentNo));
        const free = Array.from({ length: capacity }, (_, index) => index).find((index) => !used.has(index));
        if (free === undefined) return current;
        return [...current, { ...detail, waypointId: waypoint.id, waypointName: waypoint.name, compartmentNo: free,
          requestCodes: codes.filter((code) => approved.some((delivery) => delivery.requestCode === code && !RESEND_NOTES[delivery.status])),
          approvedItems: approved.map((delivery) => ({ requestCode: delivery.requestCode,
            medicineName: delivery.medicineName || 'Obat disetujui', note: RESEND_NOTES[delivery.status] ?? '' })) }];
      });
    } catch (problem) {
      setError(problem instanceof Error ? problem.message : 'Pasien tidak dapat dipilih.');
    } finally { setSelectingMrn(null); }
  };

  const toggleRequest = (mrn: string, code: string) => setChosen((current) => current.map((item) => item.mrn !== mrn ? item
    : { ...item, requestCodes: item.requestCodes.includes(code) ? item.requestCodes.filter((other) => other !== code) : [...item.requestCodes, code] }));

  const changeTray = (mrn: string, tray: number) => {
    if (!Number.isInteger(tray) || tray < 0 || tray >= capacity ||
        chosen.some((item) => item.mrn !== mrn && item.compartmentNo === tray)) {
      setError('Kompartemen harus tersedia dan hanya digunakan oleh satu pasien.');
      return;
    }
    setError('');
    setChosen((current) => current.map((item) => item.mrn === mrn ? { ...item, compartmentNo: tray } : item));
  };

  const validTrays = chosen.length > 0 && capacity >= chosen.length &&
    chosen.every((item) => item.waypointId &&
      Number.isInteger(item.compartmentNo) && item.compartmentNo >= 0 && item.compartmentNo < capacity) &&
    new Set(chosen.map((item) => item.mrn)).size === chosen.length &&
    new Set(chosen.map((item) => item.compartmentNo)).size === chosen.length;
  const validAssignment = validTrays && chosen.every((item) => item.requestCodes.length > 0);

  const next = () => {
    if (!(step === 1 ? validTrays : validAssignment)) { setError('Periksa pasien, permintaan obat, dan kompartemen sebelum melanjutkan.'); return; }
    setError('');
    setStep(step === 1 ? 2 : 3);
  };

  const submit = async () => {
    if (submitting || !validAssignment || !selectedRobotId) {
      setError('Pilih robot dan pastikan setiap pasien mempunyai kompartemen berbeda.');
      return;
    }
    if (mode === 'NOW' && (!selectedRobotConnected || telemetry.status !== 'IDLE')) {
      setError('Robot belum siap menerima pengantaran sekarang.');
      return;
    }
    const due = mode === 'SCHEDULED' ? new Date(scheduledLocal) : null;
    if (mode === 'SCHEDULED' && (!scheduledLocal || !due || !Number.isFinite(due.getTime()) || due.getTime() <= Date.now())) {
      setError('Pilih tanggal dan jam mendatang yang valid.');
      return;
    }
    setSubmitting(true); setError('');
    try {
      const body = {
        robotId: selectedRobotId,
        items: chosen.map((item) => ({
          patientMrn: item.mrn, roomCode: item.roomCode, bedId: item.bedId,
          placementUpdatedAt: item.placementUpdatedAt, waypointId: item.waypointId,
          compartmentNo: item.compartmentNo, requestCodes: item.requestCodes,
        })),
      };
      const payload = JSON.stringify({ body, mode, scheduledLocal });
      if (pending.current?.payload !== payload) pending.current = { payload, requestId: crypto.randomUUID() };
      const requestId = pending.current.requestId;
      const result = await request(mode === 'NOW' ? 'missions/manifest' : 'missions/schedules', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(mode === 'NOW'
          ? { ...body, requestId }
          : { manifest: { ...body, requestId }, scheduledAt: due!.toISOString(),
              timezone: Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC' }),
      });
      pending.current = null;
      if (mode === 'NOW') {
        const missionId = result?.missions?.[0]?.missionId;
        const receiptText = result?.status === 'RECONCILIATION_REQUIRED'
          ? 'Outcome pengiriman rute belum terverifikasi. Tinjau misi sebelum mengirim perintah lain.'
          : result?.missions?.[0]?.simulated === true
            ? 'Pengantaran diterima untuk antrean simulasi. Status robot dan serah-terima obat tetap perlu dipantau.'
            : 'Manifest tercatat. Pantau konfirmasi rute dari controller dan hasil pengantaran.';
        setReceipt({ text: receiptText,
          href: missionId ? `/missions/${missionId}` : '/monitoring',
          label: missionId ? 'Lihat detail misi' : 'Buka Monitoring' });
      } else {
        setReceipt({ text: 'Jadwal tersimpan. Saat jatuh tempo, data pasien, tujuan, permintaan, dan robot diperiksa kembali.',
          href: result?.id ? `/missions/schedules/${result.id}` : '/monitoring',
          label: result?.id ? 'Lihat detail jadwal' : 'Buka Monitoring' });
      }
    } catch (problem) {
      const text = problem instanceof Error ? problem.message : 'Pengantaran tidak dapat dikirim.';
      setError(text.replace(/manifest/gi, 'pengantaran'));
    } finally { setSubmitting(false); }
  };

  if (receipt) return <div className="mx-auto max-w-5xl space-y-6">
    <PageHeading title="Misi" description="Susun pengantaran obat dari pasien dan permintaan aktif di SIMRS." />
    <section className="glass-panel max-w-2xl p-6 sm:p-8 space-y-4">
      <div className="flex h-12 w-12 items-center justify-center rounded-2xl bg-green-50 text-green-700"><CheckCircle2 size={26} /></div>
      <h2 className="text-xl font-semibold txt-main">Permintaan pengantaran tercatat</h2>
      <p className="text-sm txt-sec leading-relaxed">{receipt.text}</p>
      <div className="flex flex-wrap gap-3 pt-2">
        <Link href={receipt.href} className="btn-primary inline-flex items-center gap-2">{receipt.label}<ArrowRight size={17} /></Link>
        <Link href="/monitoring" className="btn-secondary inline-flex items-center">Monitoring</Link>
        <button type="button" className="btn-secondary" onClick={() => {
          setReceipt(null); setChosen([]); setStep(1); setMode('NOW'); setScheduledLocal('');
        }}>Buat misi lain</button>
      </div>
    </section>
  </div>;

  return <div className="mx-auto max-w-5xl space-y-6">
    <PageHeading title="Misi" description="Pilih pasien SIMRS, tinjau obatnya, lalu kirim ke robot." />
    <ol className="grid grid-cols-3 gap-2 sm:gap-3" aria-label="Langkah pembuatan misi">
      {['Pilih Pasien', 'Tinjau Pengantaran', telemetry.simulated ? 'Atur Waktu dan Kirim' : 'Periksa dan Kirim'].map((label, index) =>
        <li key={label} className={`rounded-xl border px-3 py-3 text-xs sm:text-sm ${step === index + 1
          ? 'border-[#EC1C24] bg-[#EC1C24]/5 font-semibold text-[#B34444]'
          : step > index + 1 ? 'border-[#B34444]/25 bg-white txt-main' : 'border-base bg-white/70 txt-sec'}`}>
          <span className="mr-2 inline-flex h-6 w-6 items-center justify-center rounded-full bg-[#B34444]/10">{step > index + 1 ? <Check size={14} /> : index + 1}</span>
          {label}
        </li>)}
    </ol>
    {error && <p role="alert" className="rounded-xl border border-error/30 bg-error/5 p-3 text-sm text-error">{error}</p>}

    {step === 1 && <section className="glass-panel p-5 sm:p-7 space-y-5">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div><h2 className="text-lg font-semibold txt-main">Pilih Pasien</h2><p className="mt-1 text-sm txt-sec">Pilih satu atau beberapa pasien dengan permintaan obat aktif.</p></div>
        <span className="rounded-full bg-[#B34444]/10 px-3 py-1 text-sm font-medium text-[#B34444]">{chosen.length} pasien dipilih</span>
      </div>
      <label className="block max-w-sm text-sm font-medium txt-main">Robot pengantar
        <select className="input-field mt-2 w-full" value={selectedRobotId ?? ''} onChange={(event) => {
          selectRobot(event.target.value); setChosen([]); setError('');
        }} disabled={!robots.length}>
          <option value="">Pilih robot</option>
          {robots.map((robot) => <option key={robot.robotId} value={robot.robotId}>{robot.name || robot.model || robot.robotId}</option>)}
        </select>
      </label>
      <p className="text-xs txt-sec">{capacity > 0 ? `${chosen.length} dari ${capacity} kompartemen terpakai. Setiap pasien mendapat satu kompartemen khusus.`
        : 'Kapasitas robot belum dapat dipastikan; pemilihan pasien ditahan.'}</p>
      {chosen.length > 0 && <div className="flex flex-wrap gap-2" aria-label="Pasien terpilih">{chosen.map((item) =>
        <span key={item.mrn} className="rounded-full bg-[#B34444]/10 px-3 py-1 text-xs text-[#B34444]">{item.fullName} · Tray {item.compartmentNo + 1}</span>)}</div>}
      <label className="relative block"><span className="sr-only">Cari pasien</span>
        <Search size={18} className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 txt-sec" />
        <input className="input-field w-full !pl-10" value={query} onChange={(event) => setQuery(event.target.value)}
          placeholder="Cari nama pasien atau MRN" /></label>
      <div className="flex items-center justify-between gap-3">
        <p className="text-xs txt-sec">Daftar diperbarui saat halaman dibuka atau pencarian berubah.</p>
        <button type="button" className="btn-secondary" disabled={searching} onClick={() => void loadPatients()}>Muat ulang pasien</button>
      </div>
      {patientLoadError && <p role="alert" className="rounded-xl border border-error/30 bg-error/5 p-3 text-sm text-error">{patientLoadError}</p>}
      <div className="grid gap-3 md:grid-cols-2" aria-busy={searching}>
        {patients.map((patient) => {
          const selected = selectedMrns.has(patient.mrn);
          const issue = patientIssue(patient);
          return <button key={patient.id} type="button" onClick={() => void choosePatient(patient)}
            disabled={selected || Boolean(issue) || Boolean(selectingMrn)}
            aria-pressed={selected}
            className={`w-full rounded-2xl border p-4 text-left transition-colors ${selected
              ? 'border-[#B34444] bg-[#B34444]/5' : issue ? 'border-base bg-elevated/50 opacity-75'
                : 'border-base bg-white hover:border-[#B34444]/60 hover:bg-[#B34444]/5'}`}>
            <div className="flex items-start justify-between gap-2"><span className="flex items-center gap-2 font-semibold txt-main"><UserRound size={18} />{patient.fullName}</span>
              <span className={`shrink-0 rounded-full px-2 py-1 text-xs ${selected ? 'bg-[#B34444]/10 text-[#B34444]' : issue ? 'bg-warning/10 text-warning' : 'bg-green-50 text-green-700'}`}>
                {selected ? 'Dipilih' : issue ?? 'Siap dipilih'}</span></div>
            <p className="mt-2 text-xs txt-sec">{patient.mrn} · {patient.roomName ?? patient.roomCode ?? 'Ruangan belum ada'} · Bed {patient.bedNumber ?? patient.bedId ?? '—'}</p>
            <p className="mt-1 text-xs txt-sec">{patient.activeRequestCodes?.length ?? 0} permintaan obat aktif</p>
            {selectingMrn === patient.mrn && <Loader2 size={16} className="mt-2 animate-spin text-[#B34444]" />}
          </button>;
        })}
      </div>
      {!searching && !patientLoadError && patients.length === 0 && <p className="rounded-xl bg-elevated p-5 text-center text-sm txt-sec">Tidak ada pasien yang cocok atau memenuhi syarat pengantaran saat ini.</p>}
      {nextCursor && <button type="button" className="btn-secondary" disabled={searching} onClick={() => void loadPatients(nextCursor, true)}>Muat pasien lainnya</button>}
      <div className="flex justify-end border-t border-base pt-5"><button type="button" className="btn-primary inline-flex items-center gap-2"
        disabled={!validTrays} onClick={next}>Tinjau Pengantaran<ArrowRight size={17} /></button></div>
    </section>}

    {step === 2 && <section className="glass-panel p-5 sm:p-7 space-y-5">
      <div><h2 className="text-lg font-semibold txt-main">Tinjau Pengantaran</h2>
        <p className="mt-1 text-sm txt-sec">Setiap pasien mempunyai satu tray tersendiri, termasuk bila menerima beberapa obat.</p></div>
      <div className="space-y-3">{chosen.map((item, index) => <article key={item.mrn} className="rounded-2xl border border-base bg-white p-4">
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div className="flex gap-3"><span className="flex h-9 w-9 shrink-0 items-center justify-center rounded-xl bg-[#B34444]/10 text-sm font-bold text-[#B34444]">{index + 1}</span>
            <div><h3 className="font-semibold txt-main">{item.fullName}</h3><p className="text-xs txt-sec">{item.roomName ?? item.roomCode} · Bed {item.bedNumber ?? item.bedId} · {item.approvedItems.length} permintaan obat</p></div></div>
          {item.requestCodes.length > 0 && <span className="inline-flex items-center gap-1 rounded-full bg-green-50 px-3 py-1 text-xs font-medium text-green-700"><CheckCircle2 size={14} />{item.requestCodes.length} obat dipilih</span>}
        </div>
        <div className="mt-4 flex flex-wrap items-end justify-between gap-3 border-t border-base pt-3">
          <label className="text-xs font-medium txt-main">Kompartemen khusus
            <select className="input-field mt-1 block min-w-44" value={item.compartmentNo}
              onChange={(event) => changeTray(item.mrn, Number(event.target.value))}>
              {Array.from({ length: capacity }, (_, number) => <option key={number} value={number}
                disabled={chosen.some((other) => other.mrn !== item.mrn && other.compartmentNo === number)}>
                {compartmentLabel(number)}</option>)}
            </select>
          </label>
          <button type="button" className="inline-flex items-center gap-1 p-2 text-sm text-error" onClick={() => {
            setChosen((current) => current.filter((patient) => patient.mrn !== item.mrn));
          }}><Trash2 size={16} />Hapus pasien</button>
        </div>
        <fieldset className="mt-3 text-sm"><legend className="text-xs font-medium txt-main">Obat yang dikirim</legend>
          <ul className="mt-1">{item.approvedItems.map((approved) => <li key={approved.requestCode}>
            <label className="flex min-h-11 cursor-pointer items-center gap-3">
              <input type="checkbox" className="h-5 w-5 shrink-0 accent-[#B34444]" checked={item.requestCodes.includes(approved.requestCode)}
                onChange={() => toggleRequest(item.mrn, approved.requestCode)} />
              <span className="txt-main">{approved.medicineName} <span className="font-mono text-xs txt-sec">{approved.requestCode}</span>
                {approved.note && <span className="block text-xs text-warning">Kirim ulang: {approved.note}. Centang hanya bila perlu dikirim lagi.</span>}</span>
            </label></li>)}</ul>
          {item.requestCodes.length === 0 && <p className="text-xs text-error">Pilih minimal satu obat untuk pasien ini.</p>}
        </fieldset>
      </article>)}</div>
      {!validTrays && <p className="text-sm text-error">Pilihan pasien atau kompartemen tidak lagi valid. Periksa kembali.</p>}
      <div className="flex flex-wrap justify-between gap-3 border-t border-base pt-5">
        <button type="button" className="btn-secondary inline-flex items-center gap-2" onClick={() => { setError(''); setStep(1); }}><ArrowLeft size={17} />Pilih Pasien</button>
        <button type="button" className="btn-primary inline-flex items-center gap-2" disabled={!validAssignment} onClick={next}>{telemetry.simulated ? 'Atur Waktu' : 'Lanjut'}<ArrowRight size={17} /></button>
      </div>
    </section>}

    {step === 3 && <section className="glass-panel p-5 sm:p-7 space-y-6">
      <div><h2 className="text-lg font-semibold txt-main">{telemetry.simulated ? 'Atur Waktu dan Kirim' : 'Periksa dan Kirim'}</h2><p className="mt-1 text-sm txt-sec">{telemetry.simulated ? 'Tentukan kapan pengantaran masuk antrean.' : 'Periksa ringkasan, lalu kirim misi ke robot.'}</p></div>
      {/* Jadwal hanya didukung simulator; backend menolaknya untuk robot fisik. */}
      {telemetry.simulated && <div className="grid gap-3 sm:grid-cols-2">
        <label className={`cursor-pointer rounded-2xl border p-4 ${mode === 'NOW' ? 'border-[#EC1C24] bg-[#EC1C24]/5' : 'border-base bg-white'}`}>
          <input type="radio" name="send-mode" className="sr-only" checked={mode === 'NOW'} onChange={() => setMode('NOW')} />
          <span className="flex items-center gap-2 font-semibold txt-main"><Send size={18} className="text-[#B34444]" />Kirim Misi Sekarang</span>
          <span className="mt-1 block text-xs txt-sec">Ajukan ke antrean pengantaran yang tersedia.</span>
        </label>
        <label className={`cursor-pointer rounded-2xl border p-4 ${mode === 'SCHEDULED' ? 'border-[#EC1C24] bg-[#EC1C24]/5' : 'border-base bg-white'}`}>
          <input type="radio" name="send-mode" className="sr-only" checked={mode === 'SCHEDULED'} onChange={() => setMode('SCHEDULED')} />
          <span className="flex items-center gap-2 font-semibold txt-main"><CalendarDays size={18} className="text-[#B34444]" />Kirim Misi Terjadwal</span>
          <span className="mt-1 block text-xs txt-sec">Simpan waktu paling awal untuk validasi ulang.</span>
        </label>
      </div>}
      {mode === 'SCHEDULED' && <label className="block max-w-sm text-sm font-medium txt-main">Tanggal dan jam pengiriman
        <input type="datetime-local" className="input-field mt-2 block w-full" value={scheduledLocal}
          onChange={(event) => setScheduledLocal(event.target.value)} /></label>}
      <div className="rounded-2xl bg-elevated/70 p-4 text-sm">
        <p className="font-semibold txt-main">Ringkasan</p>
        <p className="mt-2 txt-sec">{chosen.length} pasien · {chosen.length} kompartemen berbeda · {chosen.reduce((sum, item) => sum + item.requestCodes.length, 0)} permintaan obat</p>
        <ul className="mt-2 space-y-1 txt-sec">{chosen.map((item) => <li key={item.mrn}>{item.fullName} · Kompartemen {item.compartmentNo + 1}</li>)}</ul>
        <p className="mt-1 txt-sec">Robot: {selectedRobot?.name || selectedRobot?.model || selectedRobotId || 'Belum dipilih'}</p>
        <p className="mt-1 txt-sec">Waktu: {mode === 'NOW' ? 'Sekarang' : scheduledLocal ? new Date(scheduledLocal).toLocaleString('id-ID') : 'Belum ditentukan'}</p>
        <p className="mt-3 text-xs txt-sec">Pembuatan atau penjadwalan misi tidak membuktikan robot berangkat maupun obat diterima.</p>
      </div>
      {mode === 'NOW' && (!selectedRobotConnected || telemetry.status !== 'IDLE') &&
        <p className="rounded-xl bg-warning/10 p-3 text-xs text-warning">Robot belum siap untuk pengiriman sekarang.</p>}
      <div className="flex flex-wrap justify-between gap-3 border-t border-base pt-5">
        <button type="button" className="btn-secondary inline-flex items-center gap-2" onClick={() => { setError(''); setStep(2); }}><ArrowLeft size={17} />Tinjau Pengantaran</button>
        <button type="button" className="btn-primary inline-flex items-center gap-2" onClick={() => void submit()}
          disabled={submitting || !validAssignment || (mode === 'NOW' && (!selectedRobotConnected || telemetry.status !== 'IDLE')) ||
            (mode === 'SCHEDULED' && (!scheduledLocal || !Number.isFinite(new Date(scheduledLocal).getTime()) || new Date(scheduledLocal).getTime() <= Date.now()))}>
          {submitting ? <Loader2 size={17} className="animate-spin" /> : mode === 'NOW' ? <Send size={17} /> : <Clock3 size={17} />}
          {mode === 'NOW' ? 'Kirim Misi' : 'Jadwalkan Misi'}
        </button>
      </div>
    </section>}
  </div>;
}

export default function MissionsPage() {
  return <Suspense fallback={<div className="skeleton mt-8 h-96" />}><MissionContent /></Suspense>;
}
