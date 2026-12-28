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

/** Hasil di tablet. "Dikonfirmasi" bukan bukti obat sudah diminum. */
export const OUTCOME_ID: Record<string, string> = {
  IN_PROGRESS: 'Belum tuntas', IDENTITY_BLOCKED: 'Gelang tidak cocok', HANDED_OVER: 'Dikonfirmasi diambil',
  NOT_COLLECTED: 'Obat tidak diserahkan', ABORTED: 'Berakhir tanpa konfirmasi di tablet',
};
const PICKUP_ID: Record<string, string> = {
  NURSE_MANUAL: 'Tombol perawat', WRISTBAND_RESCAN: 'Pindai gelang ulang', NURSE_SKIP: 'Dilewati perawat', AUTO_NO_RESPONSE: 'Otomatis, tidak ada respons',
};
const IDENTITY_ID: Record<string, string> = {
  camera: 'Kamera', keyboard: 'Pemindai genggam', nurse_override: 'Dicek perawat', not_required: 'Tidak diperlukan',
};

/** Waktu WIB yang dibaca spreadsheet sebagai tanggal: 2026-12-28 12:30:05. */
export const wib = (value: string | null) => value ? new Date(value).toLocaleString('sv-SE', { timeZone: 'Asia/Jakarta' }) : null;

const COLUMNS: [string, (r: HmiReport) => unknown][] = [
  ['mission_id', r => r.missionId], ['robot', r => r.robotId], ['ruangan', r => r.roomCode], ['urutan_tujuan', r => r.sequence],
  ['simulasi', r => r.simulated], ['hasil', r => OUTCOME_ID[r.outcome] ?? r.outcome], ['laporan_tuntas', r => r.final],
  ['tiba_wib', r => wib(r.arrivedAt)], ['penjelasan_selesai_wib', r => wib(r.presentDoneAt)], ['selesai_wib', r => wib(r.finishedAt)],
  ['durasi_penjelasan_detik', r => seconds(r.arrivedAt, r.presentDoneAt)], ['durasi_total_detik', r => seconds(r.arrivedAt, r.finishedAt)],
  ['cara_konfirmasi', r => r.pickupMethod && (PICKUP_ID[r.pickupMethod] ?? r.pickupMethod)], ['gelang_diperlukan', r => r.identityRequired], ['gelang_terverifikasi', r => r.identityVerified],
  ['cara_verifikasi', r => r.identityMethod && (IDENTITY_ID[r.identityMethod] ?? r.identityMethod)], ['gelang_tidak_cocok_kali', r => r.identityMismatches], ['peringatan_alergi_tampil', r => r.allergyShown],
  ['ulangi_penjelasan_kali', r => r.replays], ['memanggil_perawat', r => r.nurseCalled], ['cek_pemahaman_ditanya', r => r.teachbackAsked],
  ['cek_pemahaman_benar', r => r.teachbackCorrect], ['qr_jadwal_tampil', r => r.scheduleQrShown],
];

const cell = (value: unknown) => {
  const text = value == null ? '' : typeof value === 'boolean' ? (value ? 'ya' : 'tidak') : String(value);
  // nilai yang diawali tanda rumus tidak boleh dijalankan spreadsheet
  const safe = /^[=+\-@\t\r]/.test(text) && typeof value !== 'number' ? `'${text}` : text;
  return /[";\n\r]/.test(safe) ? `"${safe.replaceAll('"', '""')}"` : safe;
};

/** Pemisah titik koma: Excel berbahasa Indonesia menumpuk CSV koma dalam satu kolom. BOM agar terbaca UTF-8. */
export const toCsv = <T,>(columns: [string, (row: T, index: number) => unknown][], rows: T[]) =>
  '\ufeff' + [columns.map(([name]) => name), ...rows.map((r, i) => columns.map(([, get]) => cell(get(r, i))))].map(line => line.join(';')).join('\r\n');

export const hmiReportCsv = (rows: HmiReport[]) => toCsv(COLUMNS, rows);
