/** Hasil interaksi pasien di tablet robot (GET /api/v1/hmi-reports). Tanpa nama, MRN, atau isi resep. */
export type HmiReport = {
  missionId: string; robotId: string; roomCode: string; sequence: number | null; simulated: boolean; final: boolean; outcome: string;
  arrivedAt: string | null; presentDoneAt: string | null; finishedAt: string | null; pickupMethod: string | null;
  identityRequired: boolean; identityVerified: boolean; identityMethod: string | null; identityMismatches: number;
  allergyShown: boolean; replays: number; nurseCalled: boolean; teachbackAsked: boolean; teachbackCorrect: boolean | null;
  scheduleQrShown: boolean; createdAt: string;
};

/** Selang dua waktu dalam detik; null bila salah satunya tidak tercatat. */
export const seconds = (from: string | null, to: string | null) =>
  from && to ? Math.max(0, Math.round((Date.parse(to) - Date.parse(from)) / 1000)) : null;

const COLUMNS: [string, (r: HmiReport) => unknown][] = [
  ['mission_id', r => r.missionId], ['robot', r => r.robotId], ['ruangan', r => r.roomCode], ['urutan_tujuan', r => r.sequence],
  ['simulasi', r => r.simulated], ['hasil', r => r.outcome], ['laporan_tuntas', r => r.final],
  ['tiba', r => r.arrivedAt], ['penjelasan_selesai', r => r.presentDoneAt], ['selesai', r => r.finishedAt],
  ['durasi_penjelasan_detik', r => seconds(r.arrivedAt, r.presentDoneAt)], ['durasi_total_detik', r => seconds(r.arrivedAt, r.finishedAt)],
  ['cara_konfirmasi', r => r.pickupMethod], ['gelang_diperlukan', r => r.identityRequired], ['gelang_terverifikasi', r => r.identityVerified],
  ['cara_verifikasi', r => r.identityMethod], ['gelang_tidak_cocok_kali', r => r.identityMismatches], ['peringatan_alergi_tampil', r => r.allergyShown],
  ['ulangi_penjelasan_kali', r => r.replays], ['memanggil_perawat', r => r.nurseCalled], ['cek_pemahaman_ditanya', r => r.teachbackAsked],
  ['cek_pemahaman_benar', r => r.teachbackCorrect], ['qr_jadwal_tampil', r => r.scheduleQrShown],
];

const cell = (value: unknown) => {
  const text = value == null ? '' : typeof value === 'boolean' ? (value ? 'ya' : 'tidak') : String(value);
  // nilai yang diawali tanda rumus tidak boleh dijalankan spreadsheet
  const safe = /^[=+\-@\t\r]/.test(text) && typeof value !== 'number' ? `'${text}` : text;
  return /[",\n\r]/.test(safe) ? `"${safe.replaceAll('"', '""')}"` : safe;
};

export const hmiReportCsv = (rows: HmiReport[]) =>
  [COLUMNS.map(([name]) => name), ...rows.map(r => COLUMNS.map(([, get]) => cell(get(r))))].map(line => line.join(',')).join('\r\n');
