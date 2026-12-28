import type { DeliveryStatus, PrescriptionStatus } from "@prisma/client";

/**
 * Satu sumber kebenaran untuk label, tone, transisi status pengantaran,
 * dan label status resep. Dulu peta ini ada 4 salinan (ui.tsx, halaman
 * pengantaran, detail resep, route mapping, server action) yang bisa
 * berbeda satu dengan lain; semua sekarang baca dari sini.
 *
 * Kode status adalah nilai kontrak (wire) yang dipakai backend/dashboard; label
 * tampilan memakai bahasa operasional RS. (Awalan MOCK_ dihapus; nama lama masih
 * diterima pada input POST /monitoring/delivery-status selama masa transisi.)
 *
 * Modul ini sengaja prisma-free (import type saja, tanpa impor runtime
 * prisma/fs) supaya boleh dipakai komponen server maupun client.
 */

export const DELIVERY_STATUS_LABELS: Record<DeliveryStatus, string> = {
  DELIVERY_REQUESTED: "Belum dikirim ke robot",
  PENDING_INTEGRATION: "Menunggu Robot",
  IN_TRANSIT: "Dalam Perjalanan",
  ARRIVED_AT_ROOM: "Tiba di Ruangan",
  HANDOVER_CONFIRMED: "Serah Terima Selesai",
  TABLET_CONFIRMED: "Dikonfirmasi di Tablet",
  NOT_COLLECTED: "Obat Tidak Diambil",
  CANCELLED: "Dibatalkan",
};

export const DELIVERY_STATUS_TONES: Record<DeliveryStatus, string> = {
  DELIVERY_REQUESTED: "sky",
  PENDING_INTEGRATION: "amber",
  IN_TRANSIT: "sky",
  ARRIVED_AT_ROOM: "emerald",
  HANDOVER_CONFIRMED: "teal",
  TABLET_CONFIRMED: "teal",
  NOT_COLLECTED: "rose",
  CANCELLED: "slate",
};

export const PRESCRIPTION_STATUS_LABELS: Record<PrescriptionStatus, string> = {
  DRAFT: "Draft",
  SUBMITTED: "Diajukan",
  VERIFIED: "Diverifikasi",
  REJECTED: "Ditolak",
  PREPARING: "Disiapkan",
  READY_FOR_DELIVERY: "Siap Kirim",
  CANCELLED: "Dibatalkan",
};

/**
 * Transisi status pengantaran yang sah di server (UI + endpoint monitoring
 * memakai bagian/derive dari tabel yang sama). Satu-satunya jalur ke
 * HANDOVER_CONFIRMED dipertahankan sebagai kontrak, tetapi tidak aktif melalui
 * pengguna SIMRS maupun receiver NEVO tanpa bukti HMI sah (halaman /scan kini
 * hanya halaman kompatibilitas read-only).
 */
export const DELIVERY_TRANSITIONS: Partial<Record<DeliveryStatus, DeliveryStatus[]>> = {
  DELIVERY_REQUESTED: ["PENDING_INTEGRATION", "CANCELLED"],
  PENDING_INTEGRATION: ["IN_TRANSIT", "CANCELLED"],
  // PENDING_INTEGRATION dari IN_TRANSIT/ARRIVED_AT_ROOM = kirim ulang oleh NEVO, hanya selama pasien masih dirawat.
  IN_TRANSIT: ["ARRIVED_AT_ROOM", "CANCELLED", "PENDING_INTEGRATION"],
  // HANDOVER_CONFIRMED: edge historis, dikecualikan receiver mesin.
  // TABLET_CONFIRMED/NOT_COLLECTED dilaporkan backend dari hasil di tablet robot.
  ARRIVED_AT_ROOM: ["HANDOVER_CONFIRMED", "TABLET_CONFIRMED", "NOT_COLLECTED", "PENDING_INTEGRATION"],
  TABLET_CONFIRMED: ["PENDING_INTEGRATION"],
  // Receiver menolak kirim ulang sebelum perawat menandai obatnya sudah diambil kembali (notCollectedAckAt).
  NOT_COLLECTED: ["PENDING_INTEGRATION"],
};

/** Hasil kunjungan robot yang sudah pernah tiba di pasien. */
export const VISIT_OUTCOMES = ["ARRIVED_AT_ROOM", "TABLET_CONFIRMED", "NOT_COLLECTED"] as const;
const isVisitOutcome = (s: string): s is (typeof VISIT_OUTCOMES)[number] => (VISIT_OUTCOMES as readonly string[]).includes(s);

/** Hasil kunjungan terakhir dari riwayat (urut waktu naik); null = robot belum pernah tiba. */
export function lastVisitOutcome(events: { statusAfter: string }[]): DeliveryStatus | null {
  return events.map((e) => e.statusAfter).filter(isVisitOutcome).at(-1) ?? null;
}

/** Kirim ulang: robot berangkat lagi untuk permintaan yang sudah pernah jalan. */
export function isResend(from: string, to: string): boolean {
  return to === "PENDING_INTEGRATION" && (from === "IN_TRANSIT" || isVisitOutcome(from));
}

/** Perjalanan ulang yang batal mengembalikan hasil kunjungan sebelumnya, tidak menutup permintaannya. */
export function requestStatusAfter(to: DeliveryStatus, previous: DeliveryStatus | null): DeliveryStatus {
  return to === "CANCELLED" && previous ? previous : to;
}

/** Status pengantaran yang masih berjalan (untuk read API monitoring). */
export const ACTIVE_DELIVERY_STATUSES: DeliveryStatus[] = [
  "DELIVERY_REQUESTED",
  "PENDING_INTEGRATION",
  "IN_TRANSIT",
  "ARRIVED_AT_ROOM",
];

/**
 * Filter Prisma: permintaan yang boleh dimasukkan ke misi, termasuk kirim ulang. Lebih luas dari status aktif:
 * obat yang sudah dikonfirmasi di tablet, dan obat tidak diambil yang sudah ditindaklanjuti perawat.
 * Jangan dipakai untuk aturan "pengantaran masih berjalan" (mis. kunci pindah ruang).
 */
export const SENDABLE_WHERE = {
  OR: [
    { status: { in: [...ACTIVE_DELIVERY_STATUSES, "TABLET_CONFIRMED"] as DeliveryStatus[] } },
    { status: "NOT_COLLECTED" as DeliveryStatus, notCollectedAckAt: { not: null } },
  ],
};

/**
 * Pengantaran baru masuk web monitoring setelah petugas menekan "Kirim ke Robot"
 * (DELIVERY_REQUESTED -> PENDING_INTEGRATION). Sebelum itu hanya terlihat di SIMRS.
 * Pembatalan sebelum dikirim juga tidak pernah diketahui monitoring.
 */
export const MONITORING_ACTIVE_STATUSES: DeliveryStatus[] = ACTIVE_DELIVERY_STATUSES.filter(
  (s) => s !== "DELIVERY_REQUESTED"
);

/** Filter Prisma: pengantaran yang boleh dilihat monitoring/robot/HMI. */
export const MONITORING_VISIBLE_WHERE = {
  OR: [
    {
      status: {
        in: [
          "PENDING_INTEGRATION",
          "IN_TRANSIT",
          "ARRIVED_AT_ROOM",
          "HANDOVER_CONFIRMED",
          "TABLET_CONFIRMED",
          "NOT_COLLECTED",
        ] as DeliveryStatus[],
      },
    },
    {
      status: "CANCELLED" as DeliveryStatus,
      events: { some: { statusAfter: "PENDING_INTEGRATION" } },
    },
  ],
};

/** Versi murni dari MONITORING_VISIBLE_WHERE (untuk tes dan kode non-Prisma). */
export function isMonitoringVisible(status: string, wasDispatched: boolean): boolean {
  if (status === "DELIVERY_REQUESTED") return false;
  if (status === "CANCELLED") return wasDispatched;
  return true;
}

// Cast ke Record<string,...> hanya dilakukan di titik ini agar pemanggil
// tidak perlu men-cast kode string tak dikenal di banyak file.
function lookup<K extends string>(
  code: string,
  map: Record<K, string>,
  fallback: string
): string {
  return (map as Record<string, string>)[code] ?? fallback;
}

/** Label delivery untuk kode string apa pun; kode tak dikenal balik ke fallback. */
export function deliveryStatusLabel(code: string, fallback = code): string {
  return lookup(code, DELIVERY_STATUS_LABELS, fallback);
}

/** Tone delivery (slate/sky/emerald/amber/teal); fallback "slate". */
export function deliveryStatusTone(code: string, fallback = "slate"): string {
  return lookup(code, DELIVERY_STATUS_TONES, fallback);
}

/** Label resep untuk kode string apa pun; kode tak dikenal balik ke fallback. */
export function prescriptionStatusLabel(code: string, fallback = code): string {
  return lookup(code, PRESCRIPTION_STATUS_LABELS, fallback);
}
