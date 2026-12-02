"use client";

import { useState, useTransition } from "react";
import { useRouter } from "next/navigation";
import { updatePrescriptionStatusAction, verifyPrescriptionItemsAction } from "@/app/actions/prescriptions";
import type { UserAuthContext } from "@/lib/rbac";
import type { PrescriptionStatus } from "@prisma/client";
import { useToast } from "@/components/Toast";
import { cardCls, inputCls } from "@/components/ui";

type MedicationItem = {
  id: string;
  verificationStatus: "PENDING" | "APPROVED" | "REJECTED";
  rejectionReason: string | null;
  quantity: number;
  instructions: string;
  medicine: { name: string; unit: string };
};
type Decision = { decision: "PENDING" | "APPROVED" | "REJECTED"; reason: string };

export default function PrescriptionActions({ rx, user }: {
  rx: { id: string; status: PrescriptionStatus; items: MedicationItem[] };
  user: UserAuthContext;
}) {
  const [draft, setDraft] = useState<Record<string, Decision>>({});
  const [error, setError] = useState("");
  const [pending, startTransition] = useTransition();
  const router = useRouter();
  const toast = useToast();
  const canVerify = user.roles.includes("SYSTEM_ADMIN") || user.permissions.includes("prescription:verify");
  const canCancel = (user.roles.includes("SYSTEM_ADMIN") || user.permissions.includes("prescription:create")) &&
    rx.status === "SUBMITTED" && rx.items.every((item) => item.verificationStatus !== "APPROVED");
  const undecided = rx.items.filter((item) => item.verificationStatus === "PENDING");
  const changes = rx.items.filter((item) => item.verificationStatus === "PENDING" || item.verificationStatus === "APPROVED")
    .map((item) => ({ itemId: item.id,
    decision: draft[item.id]?.decision, reason: draft[item.id]?.reason ?? "" }))
    .filter((item): item is { itemId: string; decision: "APPROVED" | "REJECTED"; reason: string } =>
      item.decision === "APPROVED" || item.decision === "REJECTED");
  const reasonsValid = changes.every((item) => item.decision !== "REJECTED" || Boolean(item.reason.trim()));

  function save() {
    setError("");
    startTransition(async () => {
      const result = await verifyPrescriptionItemsAction(rx.id, changes);
      if (!result.ok) { setError(result.error ?? "Keputusan obat tidak tersimpan"); return; }
      setDraft({});
      toast.success("Keputusan obat tersimpan");
      router.refresh();
    });
  }
  function cancel() {
    setError("");
    startTransition(async () => {
      const result = await updatePrescriptionStatusAction(rx.id, "CANCELLED");
      if (!result.success) { setError(result.error ?? "Resep tidak dapat dibatalkan"); return; }
      toast.success("Resep dibatalkan");
      router.refresh();
    });
  }

  return <section className={cardCls} aria-label="Keputusan obat">
    <h2 className="text-sm font-semibold text-slate-900">Keputusan per obat</h2>
    <p className="mt-1 text-xs text-slate-500">Hanya obat yang diterima tersedia untuk misi NEVO. Obat yang belum diputuskan tetap menunggu.</p>
    {error && <p role="alert" className="mt-3 text-sm text-rose-700">{error}</p>}
    <div className="mt-4 space-y-3">{rx.items.map((item) => {
      const current = draft[item.id] ?? { decision: item.verificationStatus, reason: item.rejectionReason ?? "" };
      return <div key={item.id} className="rounded-xl border border-slate-200 p-4">
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div><p className="font-medium text-slate-900">{item.medicine.name}</p>
            <p className="text-xs text-slate-500">{item.quantity} {item.medicine.unit} · {item.instructions}</p></div>
          {canVerify && item.verificationStatus === "PENDING" ? <div className="flex gap-2 text-sm">
            <button type="button" disabled={pending} onClick={() => setDraft((old) => ({ ...old, [item.id]: { ...current, decision: "APPROVED" } }))}
              className={`rounded-lg px-3 py-2 ${current.decision === "APPROVED" ? "bg-emerald-700 text-white" : "border border-slate-200"}`}>Terima</button>
            <button type="button" disabled={pending} onClick={() => setDraft((old) => ({ ...old, [item.id]: { ...current, decision: "REJECTED" } }))}
              className={`rounded-lg px-3 py-2 ${current.decision === "REJECTED" ? "bg-rose-700 text-white" : "border border-slate-200"}`}>Tolak</button>
            <button type="button" disabled={pending} onClick={() => setDraft((old) => ({ ...old, [item.id]: { decision: "PENDING", reason: "" } }))}
              className="rounded-lg border border-slate-200 px-3 py-2">Tunda</button>
          </div> : item.verificationStatus === "APPROVED" && canVerify ?
            <button type="button" disabled={pending} onClick={() => setDraft((old) => {
              const next = { ...old };
              if (next[item.id]?.decision === "REJECTED") delete next[item.id];
              else next[item.id] = { decision: "REJECTED", reason: "" };
              return next;
            })}
              className="rounded-lg border border-rose-200 px-3 py-2 text-xs text-rose-700">
              {current.decision === "REJECTED" ? "Batalkan pencabutan" : "Cabut persetujuan"}</button> :
            <span className="text-xs font-semibold text-slate-600">{item.verificationStatus === "APPROVED" ? "Diterima" : item.verificationStatus === "REJECTED" ? "Ditolak" : "Menunggu"}</span>}
        </div>
        {canVerify && item.verificationStatus !== "REJECTED" && current.decision === "REJECTED" &&
          <label className="mt-3 block text-xs text-slate-600">Alasan penolakan
            <input className={`${inputCls} mt-1`} value={current.reason} onChange={(event) => setDraft((old) => ({ ...old,
              [item.id]: { decision: "REJECTED", reason: event.target.value } }))} /></label>}
        {item.verificationStatus === "REJECTED" && item.rejectionReason && <p className="mt-2 text-xs text-rose-700">Alasan: {item.rejectionReason}</p>}
      </div>;
    })}</div>
    <div className="mt-4 flex flex-wrap gap-3">
      {canVerify && (undecided.length > 0 || rx.items.some((item) => item.verificationStatus === "APPROVED")) &&
        <button type="button" disabled={pending || changes.length === 0 || !reasonsValid}
        onClick={save} className="rounded-lg bg-teal-700 px-4 py-2 text-sm font-semibold text-white disabled:opacity-50">Simpan keputusan</button>}
      {canCancel && <button type="button" disabled={pending} onClick={cancel}
        className="rounded-lg border border-slate-300 px-4 py-2 text-sm text-slate-600">Batalkan resep</button>}
    </div>
  </section>;
}
