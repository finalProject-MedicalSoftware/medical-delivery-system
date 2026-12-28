import prisma from "@/lib/prisma";
import { notFound } from "next/navigation";
import Link from "next/link";
import { ArrowLeft, Truck, Info } from "lucide-react";
import { StatusBadge, cardCls } from "@/components/ui";
import { groupTrips, TRIP_RESULT_LABELS } from "@/lib/delivery-trips";
import { bedDisplayName } from "@/lib/bed-info";

export const dynamic = "force-dynamic";

const clock = (d: Date) =>
  d.toLocaleString("id-ID", { day: "numeric", month: "short", hour: "2-digit", minute: "2-digit" });
const minutesBetween = (a: Date, b: Date) => Math.max(1, Math.round((b.getTime() - a.getTime()) / 60_000));

export default async function PengantaranDetailPage({
  params,
}: {
  params: Promise<{ id: string }>;
}) {
  const { id } = await params;

  const delivery = await prisma.deliveryRequest.findUnique({
    where: { id },
    include: {
      prescription: {
        include: {
          patient: { include: { bed: { select: { bedNumber: true } } } },
        },
      },
      room: { include: { ward: true } },
      requestedBy: { select: { fullName: true, username: true } },
      prescriptionItem: { include: { medicine: { select: { name: true, unit: true } } } },
      events: { orderBy: { createdAt: "asc" } },
    },
  });

  if (!delivery) notFound();

  const trips = groupTrips(delivery.events);
  // Pembatalan di luar perjalanan (ditutup petugas atau pasien selesai rawat inap).
  const closedNote = delivery.events.findLast(
    (e) => e.statusAfter === "CANCELLED" && (e.payload as { source?: string } | null)?.source !== "monitoring");

  return (
    <div className="space-y-5">
      <div className="flex items-center gap-3">
        <Link href="/pengantaran" className="text-slate-400 transition hover:text-slate-700" aria-label="Kembali">
          <ArrowLeft className="h-5 w-5" />
        </Link>
        <div className="flex-1">
          <h1 className="flex items-center gap-2 text-xl font-bold text-slate-900">
            <Truck className="h-5 w-5 text-teal-700" />
            {delivery.requestCode}
          </h1>
          <p className="font-mono text-xs text-slate-500">{delivery.id}</p>
          <Link href={`/pengantaran/${delivery.id}/berita-acara`} className="mt-1 inline-block text-xs font-medium text-teal-700 hover:underline">Berita acara serah terima</Link>
        </div>
        <StatusBadge status={delivery.status} />
      </div>

      {delivery.status === "NOT_COLLECTED" && (
        <div role="alert" className="rounded-xl border border-rose-300 bg-rose-50 p-4 text-sm text-rose-900">
          <p className="font-semibold">Obat tidak diambil pasien</p>
          <p className="mt-1">
            Robot tiba tetapi obat tidak diambil, lalu robot membawanya kembali. Setelah obat diambil dari robot dan ditandai, perawat dapat mengirimnya ulang dari web monitoring.
          </p>
          <p className="mt-1 text-rose-800">
            {delivery.notCollectedAckAt
              ? `Sudah ditindaklanjuti oleh ${delivery.notCollectedAckBy} pada ${new Date(delivery.notCollectedAckAt).toLocaleString("id-ID")}.`
              : "Belum ditindaklanjuti. Tandai dari dashboard setelah obat diambil dari robot."}
          </p>
        </div>
      )}

      <div className="grid gap-4 md:grid-cols-2">
        {/* Delivery info */}
        <div className={cardCls}>
          <h2 className="mb-3 text-sm font-semibold text-slate-900">Info Pengantaran</h2>
          <dl className="space-y-2.5 text-sm">
            <div className="flex justify-between">
              <dt className="text-slate-500">Kode Request</dt>
              <dd className="font-mono text-xs font-semibold text-teal-700">{delivery.requestCode}</dd>
            </div>
            <div className="flex justify-between">
              <dt className="text-slate-500">Ruang Tujuan</dt>
              <dd className="font-mono text-xs font-bold text-teal-700">{delivery.roomCode}</dd>
            </div>
            <div className="flex justify-between">
              <dt className="text-slate-500">Bed Tujuan</dt>
              <dd className="text-xs font-semibold text-slate-900">
                {bedDisplayName(delivery.prescription.patient.bed?.bedNumber)}
              </dd>
            </div>
            <div className="flex justify-between">
              <dt className="text-slate-500">Bangsal</dt>
              <dd className="text-slate-700">{delivery.room.ward.name}</dd>
            </div>
            <div className="flex justify-between">
              <dt className="text-slate-500">Pemohon</dt>
              <dd className="text-slate-900">{delivery.requestedBy.fullName}</dd>
            </div>
            <div className="flex justify-between">
              <dt className="text-slate-500">Waktu Dibuat</dt>
              <dd className="text-slate-700">{new Date(delivery.requestedAt).toLocaleString("id-ID")}</dd>
            </div>
            {delivery.notes && (
              <div>
                <dt className="text-slate-500">Catatan</dt>
                <dd className="mt-1 text-slate-700">{delivery.notes}</dd>
              </div>
            )}
          </dl>
        </div>

        {/* Prescription summary */}
        <div className={cardCls}>
          <h2 className="mb-3 text-sm font-semibold text-slate-900">Resep Terkait</h2>
          <Link
            href={`/resep/${delivery.prescription.id}`}
            className="font-mono text-sm font-semibold text-teal-700 hover:underline"
          >
            {delivery.prescription.code}
          </Link>
          <p className="mt-1 text-sm font-medium text-slate-900">{delivery.prescription.patient.fullName}</p>
          <p className="font-mono text-xs text-slate-500">
            {delivery.prescription.patient.mrn} · {bedDisplayName(delivery.prescription.patient.bed?.bedNumber)}
          </p>
          <ul className="mt-3 space-y-1">
            {(delivery.prescriptionItem ? [delivery.prescriptionItem] : []).map((item) => (
              <li key={item.id} className="text-xs text-slate-500">
                • {item.medicine.name} - {item.quantity} {item.medicine.unit}
              </li>
            ))}
          </ul>
        </div>
      </div>

      {!delivery.prescriptionItem && <p className="text-xs text-amber-700">Data historis: permintaan ini belum mempunyai identitas item obat terverifikasi dan tidak eligible untuk misi baru.</p>}

      {/* Riwayat per perjalanan robot */}
      <div className={cardCls}>
        <h2 className="mb-4 text-sm font-semibold text-slate-900">
          Riwayat Pengiriman{trips.length > 0 ? ` (${trips.length} kali)` : ""}
        </h2>
        <ol className="space-y-3">
          {trips.map((trip) => (
            <li key={trip.no} className="rounded-lg border border-slate-200 p-3">
              <p className="text-sm font-semibold text-slate-900">
                Pengiriman ke-{trip.no}: {TRIP_RESULT_LABELS[trip.result]}
              </p>
              <p className="mt-1 text-xs text-slate-600">
                Berangkat {clock(trip.departedAt)}
                {trip.arrivedAt ? `, tiba ${clock(trip.arrivedAt)} (${minutesBetween(trip.departedAt, trip.arrivedAt)} menit)` : ""}
                {trip.endedAt && !trip.arrivedAt ? `, berakhir ${clock(trip.endedAt)}` : ""}
              </p>
              <p className="text-xs text-slate-500">
                {[trip.robot && `Robot ${trip.robot}`, trip.compartmentNo !== null && `Kompartemen ${trip.compartmentNo + 1}`]
                  .filter(Boolean).join(" · ")}
              </p>
            </li>
          ))}
        </ol>
        {trips.length === 0 && <p className="text-xs text-slate-500">Belum dikirim oleh robot.</p>}
        <p className="mt-3 text-xs text-slate-500">
          Permintaan dibuat {clock(delivery.requestedAt)}
          {closedNote ? `. ${closedNote.notes ?? "Dibatalkan"} (${clock(closedNote.createdAt)})` : ""}
        </p>
      </div>
    </div>
  );
}
