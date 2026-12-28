import { describe, it, expect } from "vitest";
import { groupTrips } from "@/lib/delivery-trips";
import { isResend, requestStatusAfter } from "@/lib/delivery-status";

const at = (minute: number) => new Date(Date.UTC(2026, 11, 28, 3, minute));
const ev = (statusAfter: string, minute: number, payload?: unknown) =>
  ({ statusAfter, createdAt: at(minute), notes: "Robot TFRB5 dalam perjalanan", payload });

describe("lib/delivery-trips", () => {
  it("mengelompokkan kirim ulang menjadi perjalanan terpisah", () => {
    const trips = groupTrips([
      ev("DELIVERY_REQUESTED", 0), ev("PENDING_INTEGRATION", 1), ev("IN_TRANSIT", 2),
      ev("ARRIVED_AT_ROOM", 5, { compartmentNo: 1 }),
      ev("PENDING_INTEGRATION", 10), ev("IN_TRANSIT", 10), ev("CANCELLED", 12),
      ev("PENDING_INTEGRATION", 20), ev("IN_TRANSIT", 20),
    ]);
    expect(trips.map((t) => [t.no, t.result])).toEqual([[1, "ARRIVED"], [2, "CANCELLED"], [3, "RUNNING"]]);
    expect(trips[0]).toMatchObject({ robot: "TFRB5", departedAt: at(2), arrivedAt: at(5), compartmentNo: 1 });
  });

  it("perjalanan tanpa kabar ditandai terputus saat dikirim ulang; batal tanpa perjalanan diabaikan", () => {
    const trips = groupTrips([ev("IN_TRANSIT", 1), ev("PENDING_INTEGRATION", 90)]);
    expect(trips.map((t) => t.result)).toEqual(["INTERRUPTED", "RUNNING"]);
    expect(groupTrips([ev("DELIVERY_REQUESTED", 0), ev("CANCELLED", 1)])).toEqual([]);
  });

  it("aturan kirim ulang dan batal", () => {
    expect(isResend("ARRIVED_AT_ROOM", "PENDING_INTEGRATION")).toBe(true);
    expect(isResend("DELIVERY_REQUESTED", "PENDING_INTEGRATION")).toBe(false);
    expect(requestStatusAfter("CANCELLED", true)).toBe("ARRIVED_AT_ROOM");
    expect(requestStatusAfter("CANCELLED", false)).toBe("CANCELLED");
  });
});
