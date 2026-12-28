/** Riwayat pengiriman per perjalanan robot (fungsi murni). Dipakai log pengantaran yang dibaca petugas. */

export interface TripEvent {
  statusAfter: string;
  createdAt: Date;
  notes: string | null;
  payload?: unknown;
}

export type TripResult = "RUNNING" | "ARRIVED" | "HANDED_OVER" | "TABLET_CONFIRMED" | "NOT_COLLECTED" | "CANCELLED" | "INTERRUPTED";

export interface Trip {
  no: number;
  robot: string | null;
  departedAt: Date;
  arrivedAt: Date | null;
  endedAt: Date | null;
  compartmentNo: number | null;
  result: TripResult;
}

export const TRIP_RESULT_LABELS: Record<TripResult, string> = {
  RUNNING: "Dalam perjalanan",
  ARRIVED: "Tiba di ruangan",
  HANDED_OVER: "Serah terima selesai",
  TABLET_CONFIRMED: "Diambil, dikonfirmasi di tablet",
  NOT_COLLECTED: "Obat tidak diambil",
  CANCELLED: "Dibatalkan",
  INTERRUPTED: "Terputus, dikirim ulang",
};

const robotOf = (notes: string | null) => notes?.match(/\bRobot (\S+)/)?.[1] ?? null;

/** `events` harus urut waktu naik. */
export function groupTrips(events: TripEvent[]): Trip[] {
  const trips: Trip[] = [];
  for (const e of events) {
    const last = trips.at(-1);
    const open = last?.result === "RUNNING" ? last : undefined;
    switch (e.statusAfter) {
      case "PENDING_INTEGRATION":
      case "IN_TRANSIT":
        if (open && e.statusAfter === "IN_TRANSIT") {
          open.departedAt = e.createdAt;
          open.robot ??= robotOf(e.notes);
          break;
        }
        if (open) {
          open.result = "INTERRUPTED";
          open.endedAt = e.createdAt;
        }
        trips.push({ no: trips.length + 1, robot: robotOf(e.notes), departedAt: e.createdAt,
          arrivedAt: null, endedAt: null, compartmentNo: null, result: "RUNNING" });
        break;
      case "ARRIVED_AT_ROOM":
        if (open) {
          const no = (e.payload as { compartmentNo?: unknown } | null | undefined)?.compartmentNo;
          Object.assign(open, { arrivedAt: e.createdAt, endedAt: e.createdAt, result: "ARRIVED",
            compartmentNo: typeof no === "number" ? no : null });
        }
        break;
      case "HANDOVER_CONFIRMED":
      case "TABLET_CONFIRMED":
      case "NOT_COLLECTED":
        if (last?.result === "ARRIVED") {
          last.result = e.statusAfter === "HANDOVER_CONFIRMED" ? "HANDED_OVER" : e.statusAfter;
          last.endedAt = e.createdAt;
        }
        break;
      case "CANCELLED":
        if (open) {
          open.result = "CANCELLED";
          open.endedAt = e.createdAt;
        }
        break;
    }
  }
  return trips;
}
