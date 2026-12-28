import { OUTCOME_ID, seconds, toCsv, wib } from './hmi-report';

/** Satu tujuan pengiriman beserta hasilnya di tablet (GET /api/v1/missions/recap). */
export type MissionRecap = {
  missionId: string; tripNo: number; roomCode: string | null; robotId: string; sequence: number | null; status: string; simulated: boolean;
  createdAt: string; compartmentNo: number | null; startedAt: string | null; arrivedAt: string | null; note: string | null;
  outcome: string | null; tabletArrivedAt: string | null; presentDoneAt: string | null; finishedAt: string | null;
};

const STATUS_ID: Record<string, string> = {
  SUCCEEDED: 'Tiba', CANCELLED: 'Dibatalkan', FAILED: 'Gagal', UNKNOWN: 'Terputus', EXECUTING: 'Dalam perjalanan',
};

const COLUMNS: [string, (r: MissionRecap, index: number) => unknown][] = [
  ['no', (_, i) => i + 1], ['dikirim_wib', r => wib(r.createdAt)], ['ruangan', r => r.roomCode], ['pengiriman_ke', r => r.tripNo],
  ['robot', r => r.robotId], ['urutan_tujuan', r => r.sequence], ['kompartemen', r => r.compartmentNo == null ? null : r.compartmentNo + 1],
  ['hasil_pengiriman', r => STATUS_ID[r.status] ?? 'Menunggu robot'], ['berangkat_wib', r => wib(r.startedAt)], ['tiba_wib', r => wib(r.arrivedAt)],
  // Waktu berangkat sama untuk semua tujuan satu rute: durasi tujuan ke-2 dst. memuat waktu di tujuan sebelumnya.
  ['detik_sejak_robot_berangkat', r => seconds(r.startedAt, r.arrivedAt)],
  ['hasil_di_tablet', r => r.outcome && (OUTCOME_ID[r.outcome] ?? r.outcome)], ['penjelasan_selesai_wib', r => wib(r.presentDoneAt)],
  ['durasi_penjelasan_detik', r => seconds(r.tabletArrivedAt, r.presentDoneAt)], ['selesai_di_tablet_wib', r => wib(r.finishedAt)],
  ['durasi_di_pasien_detik', r => seconds(r.tabletArrivedAt, r.finishedAt)], ['catatan_terakhir', r => r.note],
  ['simulasi', r => r.simulated], ['mission_id', r => r.missionId],
];

/** Urut dari pengiriman pertama agar nomor baris tetap saat data bertambah. */
export const missionRecapCsv = (rows: MissionRecap[]) => toCsv(COLUMNS, [...rows].reverse());

/** Ringkasan robot fisik saja; pengiriman yang masih berjalan tidak ikut dihitung. */
export function summarize(rows: MissionRecap[]) {
  const done = rows.filter(r => !r.simulated && ['SUCCEEDED', 'CANCELLED', 'FAILED', 'UNKNOWN'].includes(r.status));
  const count = (...status: string[]) => done.filter(r => status.includes(r.status)).length;
  const travel = done.filter(r => (r.sequence ?? 1) === 1).map(r => seconds(r.startedAt, r.arrivedAt)).filter((v): v is number => v != null);
  return { total: done.length, arrived: count('SUCCEEDED'), cancelled: count('CANCELLED'), failed: count('FAILED', 'UNKNOWN'),
    averageSeconds: travel.length ? Math.round(travel.reduce((a, b) => a + b, 0) / travel.length) : null };
}
