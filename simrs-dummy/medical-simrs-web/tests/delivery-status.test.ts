import { describe, it, expect } from "vitest";
import { DeliveryStatus, PrescriptionStatus } from "@prisma/client";
import {
  DELIVERY_STATUS_LABELS,
  DELIVERY_STATUS_TONES,
  DELIVERY_TRANSITIONS,
  ACTIVE_DELIVERY_STATUSES,
  MONITORING_ACTIVE_STATUSES,
  SENDABLE_WHERE,
  isMonitoringVisible,
  PRESCRIPTION_STATUS_LABELS,
  deliveryStatusLabel,
  deliveryStatusTone,
  prescriptionStatusLabel,
} from "@/lib/delivery-status";

describe("lib/delivery-status", () => {
  it("setiap status delivery punya label dan tone non-kosong", () => {
    for (const status of Object.values(DeliveryStatus)) {
      expect(DELIVERY_STATUS_LABELS[status].length).toBeGreaterThan(0);
      expect(DELIVERY_STATUS_TONES[status].length).toBeGreaterThan(0);
    }
  });

  it("label status tidak memuat penanda mock", () => {
    for (const label of Object.values(DELIVERY_STATUS_LABELS)) {
      expect(label).not.toMatch(/mock/i);
    }
  });

  it("target semua transisi adalah status delivery yang dikenal", () => {
    const known = Object.values(DeliveryStatus);
    for (const [from, targets] of Object.entries(DELIVERY_TRANSITIONS)) {
      expect(known).toContain(from);
      for (const to of targets!) {
        expect(known).toContain(to);
        expect(to).not.toBe(from);
      }
    }
  });

  it("HANDOVER_CONFIRMED hanya bisa dicapai dari ARRIVED_AT_ROOM", () => {
    for (const [from, targets] of Object.entries(DELIVERY_TRANSITIONS)) {
      if (from === "ARRIVED_AT_ROOM") {
        // dari tiba: serah terima (manusia, QR), hasil di tablet robot, atau kirim ulang
        expect(targets).toEqual(["HANDOVER_CONFIRMED", "TABLET_CONFIRMED", "NOT_COLLECTED", "PENDING_INTEGRATION"]);
      } else {
        expect(targets).not.toContain("HANDOVER_CONFIRMED");
      }
    }
  });

  it("ACTIVE_DELIVERY_STATUSES subset status dikenal, tanpa batal/serah-terima", () => {
    const known = Object.values(DeliveryStatus);
    for (const status of ACTIVE_DELIVERY_STATUSES) {
      expect(known).toContain(status);
    }
    expect(ACTIVE_DELIVERY_STATUSES).toContain("ARRIVED_AT_ROOM");
    expect(ACTIVE_DELIVERY_STATUSES).not.toContain("HANDOVER_CONFIRMED");
    expect(ACTIVE_DELIVERY_STATUSES).not.toContain("CANCELLED");
  });

  it("setiap status resep punya label non-kosong", () => {
    for (const status of Object.values(PrescriptionStatus)) {
      expect(PRESCRIPTION_STATUS_LABELS[status].length).toBeGreaterThan(0);
    }
  });

  it("helper label mengembalikan fallback untuk kode tak dikenal", () => {
    expect(deliveryStatusLabel("BUKAN_STATUS")).toBe("BUKAN_STATUS");
    expect(deliveryStatusLabel("BUKAN_STATUS", "-")).toBe("-");
    expect(prescriptionStatusLabel("BUKAN_STATUS")).toBe("BUKAN_STATUS");
    expect(deliveryStatusTone("BUKAN_STATUS", "slate")).toBe("slate");
  });

  it("helper label/tone mengembalikan nilai kanonik untuk kode dikenal", () => {
    expect(deliveryStatusLabel("DELIVERY_REQUESTED")).toBe(
      DELIVERY_STATUS_LABELS.DELIVERY_REQUESTED
    );
    expect(deliveryStatusTone("PENDING_INTEGRATION")).toBe(
      DELIVERY_STATUS_TONES.PENDING_INTEGRATION
    );
    expect(prescriptionStatusLabel("DRAFT")).toBe(PRESCRIPTION_STATUS_LABELS.DRAFT);
  });

  it("monitoring hanya melihat pengantaran yang sudah dikirim ke robot", () => {
    expect(MONITORING_ACTIVE_STATUSES).not.toContain("DELIVERY_REQUESTED");
    expect(MONITORING_ACTIVE_STATUSES).toContain("PENDING_INTEGRATION");
    expect(isMonitoringVisible("DELIVERY_REQUESTED", false)).toBe(false);
    expect(isMonitoringVisible("CANCELLED", false)).toBe(false); // batal sebelum dikirim
    expect(isMonitoringVisible("CANCELLED", true)).toBe(true);
    expect(isMonitoringVisible("IN_TRANSIT", true)).toBe(true);
  });
});

describe("NOT_COLLECTED (obat tidak diambil)", () => {
  it("tidak aktif, hanya bisa dikirim ulang, tetap terlihat monitoring", () => {
    expect(ACTIVE_DELIVERY_STATUSES).not.toContain("NOT_COLLECTED");
    expect(DELIVERY_TRANSITIONS.NOT_COLLECTED).toEqual(["PENDING_INTEGRATION"]);
    expect(isMonitoringVisible("NOT_COLLECTED", true)).toBe(true);
  });
  it("hanya dicapai dari ARRIVED_AT_ROOM", () => {
    for (const [from, targets] of Object.entries(DELIVERY_TRANSITIONS)) {
      expect((targets ?? []).includes("NOT_COLLECTED")).toBe(from === "ARRIVED_AT_ROOM");
    }
  });
  it("berlabel operasional", () => {
    expect(DELIVERY_STATUS_LABELS.NOT_COLLECTED).toBe("Obat Tidak Diambil");
  });
});

describe("TABLET_CONFIRMED (pengambilan dikonfirmasi di tablet)", () => {
  it("bukan serah terima dan bukan pengantaran berjalan, tetapi boleh dikirim ulang", () => {
    expect(ACTIVE_DELIVERY_STATUSES).not.toContain("TABLET_CONFIRMED");
    expect(DELIVERY_TRANSITIONS.TABLET_CONFIRMED).toEqual(["PENDING_INTEGRATION"]);
    expect(isMonitoringVisible("TABLET_CONFIRMED", true)).toBe(true);
  });
  it("daftar untuk misi memuatnya, dan obat tidak diambil hanya setelah ditindaklanjuti", () => {
    const [open, uncollected] = SENDABLE_WHERE.OR;
    expect(open).toMatchObject({ status: { in: [...ACTIVE_DELIVERY_STATUSES, "TABLET_CONFIRMED"] } });
    expect(uncollected).toEqual({ status: "NOT_COLLECTED", notCollectedAckAt: { not: null } });
  });
});
