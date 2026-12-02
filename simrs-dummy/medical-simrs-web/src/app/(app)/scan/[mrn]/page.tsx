import Link from "next/link";
import { ArrowLeft, QrCode } from "lucide-react";
import { PageHeader, cardCls } from "@/components/ui";

export const dynamic = "force-dynamic";

/** Compatibility landing page for already printed SIMRS QR wristbands. No clinical or delivery mutation. */
export default function ScanPage() {
  return <div className="space-y-5">
    <Link href="/pasien" className="inline-flex items-center gap-2 text-sm text-slate-600 hover:text-slate-900">
      <ArrowLeft className="h-4 w-4" /> Kembali ke pasien
    </Link>
    <PageHeader icon={QrCode} title="QR Gelang Lama" subtitle="Alur serah-terima dari SIMRS sudah dinonaktifkan." />
    <div className={cardCls}>
      <p className="text-sm text-slate-700">
        QR gelang SIMRS lama tidak diproses di aplikasi ini. Verifikasi pasien, akses tray,
        dan serah-terima merupakan tanggung jawab HMI robot setelah integrasi resminya tersedia.
        Tidak ada status pengantaran yang diubah.
      </p>
      <Link href="/pengantaran" className="mt-3 inline-block text-sm font-medium text-teal-700 hover:underline">
        Lihat riwayat pengantaran
      </Link>
    </div>
  </div>;
}
