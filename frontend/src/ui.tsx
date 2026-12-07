import { ReactNode, useEffect, useState } from "react";
import { PieChart, Pie, Cell, ResponsiveContainer } from "recharts";
import { AlertTriangle } from "lucide-react";

export const cn = (...a: any[]) => a.filter(Boolean).join(" ");
export const money = (n: number) => n.toLocaleString("fr-FR", { minimumFractionDigits: 2, maximumFractionDigits: 2 });
export const fd = (t: number) => new Date(t).toLocaleString("fr-FR", { day: "2-digit", month: "short", hour: "2-digit", minute: "2-digit" });
export const COL = ["#5A4FB0", "#9A92D6", "#CFC8EE", "#A7ADBE", "#1B1E2E"];
export const useNow = (ms = 1000) => { const [n, set] = useState(Date.now()); useEffect(() => { const i = setInterval(() => set(Date.now()), ms); return () => clearInterval(i); }, [ms]); return n; };
export const clock = (ms: number, hours = true) => { const s = Math.floor(Math.max(0, ms) / 1000); const p = (x: number) => String(x).padStart(2, "0"); return (hours ? p(Math.floor(s / 3600)) + ":" : "") + p(Math.floor((s % 3600) / 60)) + ":" + p(s % 60); };

const LBL: Record<string, string> = { COMPLETED: "Terminé", APPROVED: "Approuvé", PENDING_REVIEW: "En vérification", REJECTED: "Refusé", OPEN: "Ouvert", CLAIMED: "Pris en charge", EXPIRED: "Expiré", PENDING: "En attente", DECLINED: "Refusée", CANCELLED: "Annulée", PROCESSING: "En traitement", HIGH: "Haute", MEDIUM: "Normale", LOW: "Basse", ACTIVE: "Actif", BLOCKED: "Bloqué", SUSPENDED: "Suspendu" };
export const label = (k: string) => LBL[k] || k;

// Statut = point + mot (comme dans la maquette).
const DOT: Record<string, string> = { COMPLETED: "bg-ok", APPROVED: "bg-ok", ACTIVE: "bg-ok", PENDING_REVIEW: "bg-warn", OPEN: "bg-warn", CLAIMED: "bg-warn", REJECTED: "bg-wine", DECLINED: "bg-wine", BLOCKED: "bg-wine", SUSPENDED: "bg-wine", EXPIRED: "bg-mut", CANCELLED: "bg-mut", PENDING: "ring", PROCESSING: "ring" };
export const Chip = ({ k, text }: { k: string; text?: string }) => {
  const d = DOT[k];
  if (!d) return <span className="text-sm text-ink2">{text || label(k)}</span>;
  return <span className="inline-flex items-center gap-1.5 whitespace-nowrap text-xs font-medium text-ink2"><i className={cn("h-2 w-2 shrink-0 rounded-full", d === "ring" ? "ring-[1.5px] ring-inset ring-ink2" : d)} />{text || label(k)}</span>;
};

export const Card = ({ className, children }: { className?: string; children: ReactNode }) => <div className={cn("rounded-3xl border border-line bg-white p-6 shadow-[0_1px_2px_rgba(27,30,46,0.04),0_12px_32px_rgba(27,30,46,0.06)]", className)}>{children}</div>;
export const Group = ({ children, className }: { children: ReactNode; className?: string }) => <div className={cn("divide-y divide-line rounded-2xl border border-line bg-white", className)}>{children}</div>;
export const GRow = ({ k, children }: { k: string; children: ReactNode }) => <div className="flex items-center justify-between gap-4 px-5 py-3.5 text-[15px]"><span className="text-ink2">{k}</span><span className="font-medium">{children}</span></div>;
export const Avatar = ({ name, size = 40 }: { name: string; size?: number }) => <span style={{ width: size, height: size }} className="grid shrink-0 place-items-center rounded-full bg-tint text-xs font-semibold text-plum">{name.split(/[\s*]+/).filter(Boolean).slice(0, 2).map((w) => w[0]).join("").toUpperCase()}</span>;
export const IconWell = ({ children }: { children: ReactNode }) => <span className="grid h-10 w-10 shrink-0 place-items-center rounded-xl bg-tint text-plum">{children}</span>;
export const Switch = ({ on, set, label: l }: { on: boolean; set: (v: boolean) => void; label: string }) => <button role="switch" aria-checked={on} aria-label={l} onClick={() => set(!on)} className={cn("relative h-7 w-12 rounded-full transition", on ? "bg-plum" : "bg-strong")}><i className={cn("absolute top-0.5 h-6 w-6 rounded-full bg-white transition-all", on ? "left-[22px]" : "left-0.5")} /></button>;

export const Btn = ({ v = "p", className, ...p }: any) => (
  <button {...p} className={cn("rounded-xl px-5 py-2.5 text-sm font-semibold transition active:scale-[0.98] disabled:cursor-not-allowed disabled:opacity-40", (v === "p" || v === "g") && "bg-mid text-white hover:bg-midh", (v === "o" || v === "l") && "border border-strong bg-white text-ink hover:bg-mist", v === "w" && "border border-strong bg-white text-wine hover:bg-mist", v === "t" && "px-1 text-plum hover:underline", className)} />
);
export const Field = ({ label: l, children, help }: { label: string; children: ReactNode; help?: string }) => <label className="mb-5 block text-sm font-medium">{l}<div className="mt-1.5 font-normal">{children}</div>{help && <p className="mt-1.5 text-xs text-mut">{help}</p>}</label>;
export const Input = (p: any) => <input {...p} className={cn("w-full rounded-xl border border-strong bg-white px-4 py-3 text-[15px] outline-none placeholder:text-mut hover:border-mut focus:border-plum focus:ring-1 focus:ring-plum", p.className)} />;
export const Select = (p: any) => <select {...p} className={cn("rounded-xl border border-strong bg-white px-3.5 py-2.5 text-sm outline-none focus:border-plum", p.className)} />;
export const AmountInput = ({ value, onChange, suffix = "MAD" }: { value: string; onChange: (v: string) => void; suffix?: string }) => (
  <div className="flex items-end justify-between border-b border-line pb-2">
    <input value={value} inputMode="decimal" placeholder="0,00" aria-label="Montant" onChange={(e) => { const v = e.target.value.replace(",", "."); if (/^\d*\.?\d{0,2}$/.test(v)) onChange(v); }} className="w-full min-w-0 bg-transparent font-display text-[44px] font-bold leading-none tracking-[-0.025em] outline-none placeholder:text-strong" />
    <span className="pb-1 text-sm text-mut">{suffix}</span>
  </div>
);
export const Banner = ({ children, title, tone = "info" }: { children: ReactNode; title?: string; tone?: "info" | "warn" | "error" }) => (
  <div role="status" className={cn("mb-5 flex gap-3 rounded-2xl p-4 text-sm", tone === "info" && "bg-tint", tone === "warn" && "bg-[#F8EFE1]", tone === "error" && "bg-[#F8E9EA]")}>
    {tone !== "info" && <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warn" />}<div>{title && <p className="font-semibold">{title}</p>}<p className="text-ink2">{children}</p></div>
  </div>
);

export const PageHead = ({ title, sub, right }: { title: string; sub?: string; right?: ReactNode }) => (
  <div className="mb-8 flex flex-wrap items-end justify-between gap-3"><div><h1 className="text-[30px] leading-tight">{title}</h1>{sub && <p className="mt-1 text-[15px] text-ink2">{sub}</p>}</div>{right}</div>
);
export const Tabs = ({ items, v, on }: { items: [string, string, number?][]; v: string; on: (k: string) => void }) => (
  <div role="tablist" className="mb-5 flex flex-wrap gap-1 border-b border-line">{items.map(([k, l, n]) => (
    <button key={k} role="tab" aria-selected={v === k} onClick={() => on(k)} className={cn("-mb-px border-b-2 px-4 py-2.5 text-sm font-medium", v === k ? "border-plum text-plum" : "border-transparent text-ink2 hover:text-ink")}>{l}{n !== undefined && <span className="ml-2 text-mut">{n}</span>}</button>
  ))}</div>
);
// Contrôle segmenté en pilule (filtres de la file de revue).
export const Segmented = ({ items, v, on }: { items: [string, string][]; v: string; on: (k: string) => void }) => (
  <div role="tablist" className="inline-flex rounded-full border border-strong bg-white p-1">{items.map(([k, l]) => <button key={k} role="tab" aria-selected={v === k} onClick={() => on(k)} className={cn("rounded-full px-4 py-1.5 text-sm font-medium", v === k ? "bg-tint text-plum" : "text-ink2 hover:text-ink")}>{l}</button>)}</div>
);

export function Table<T>({ cols, rows, per = 8, onRow, empty = "Aucune donnée" }: { cols: { h: string; r: (x: T) => ReactNode; right?: boolean }[]; rows: T[]; per?: number; onRow?: (x: T) => void; empty?: string }) {
  const [p, setP] = useState(0);
  const pages = Math.max(1, Math.ceil(rows.length / per)), pg = Math.min(p, pages - 1);
  return (
    <div>
      <div className="overflow-x-auto"><table className="w-full text-left text-sm">
        <thead><tr className="border-b border-line text-mut">{cols.map((c) => <th key={c.h} className={cn("px-4 py-3 text-xs font-medium", c.right && "text-right")}>{c.h}</th>)}</tr></thead>
        <tbody>{rows.slice(pg * per, pg * per + per).map((r, i) => (
          <tr key={i} onClick={() => onRow?.(r)} className={cn("h-12 border-b border-line last:border-0", onRow && "cursor-pointer hover:bg-mist")}>{cols.map((c) => <td key={c.h} className={cn("px-4 py-2.5", c.right && "text-right")}>{c.r(r)}</td>)}</tr>
        ))}</tbody>
      </table></div>
      {!rows.length && <p className="py-12 text-center text-[15px] text-mut">{empty}</p>}
      {rows.length > per && <div className="flex items-center justify-between px-4 py-3 text-xs text-mut"><span>Affichage de {pg * per + 1} à {Math.min(rows.length, pg * per + per)} sur {rows.length}</span><div className="flex gap-4"><Btn v="t" className="!text-xs" disabled={pg === 0} onClick={() => setP(pg - 1)}>Précédent</Btn><Btn v="t" className="!text-xs" disabled={pg >= pages - 1} onClick={() => setP(pg + 1)}>Suivant</Btn></div></div>}
    </div>
  );
}

export function Ledger<T>({ rows, row, per = 8, empty }: { rows: T[]; row: (x: T) => { icon?: ReactNode; main: ReactNode; sub: ReactNode; amt: ReactNode; st?: ReactNode }; per?: number; empty: ReactNode }) {
  const [n, setN] = useState(per);
  if (!rows.length) return <div className="py-8 text-[15px] text-mut">{empty}</div>;
  return (
    <div>
      <ul className="divide-y divide-line">{rows.slice(0, n).map((x, i) => { const r = row(x); return (
        <li key={i} className="flex items-center gap-4 py-4"><IconWell>{r.icon}</IconWell><div className="min-w-0 flex-1"><div className="truncate font-medium">{r.main}</div><div className="text-sm text-mut">{r.sub}</div></div><div className="shrink-0 text-right"><div className="font-display text-[15px] font-semibold">{r.amt}</div>{r.st && <div className="mt-0.5 flex justify-end">{r.st}</div>}</div></li>); })}</ul>
      {n < rows.length && <div className="pt-3"><Btn v="t" onClick={() => setN(n + per)}>Voir plus</Btn></div>}
    </div>
  );
}

export function Dialog({ open, title, children, actions }: { open: boolean; title: string; children: ReactNode; actions: ReactNode }) {
  if (!open) return null;
  return (
    <div className="fixed inset-0 z-50 grid place-items-center bg-[rgba(27,30,46,0.4)] p-4">
      <div role="dialog" aria-modal="true" aria-label={title} className="w-full max-w-md rounded-3xl bg-white p-7 shadow-[0_24px_64px_rgba(27,30,46,0.2)]">
        <h2 className="mb-3 text-[19px]">{title}</h2><div className="text-[15px] text-ink2">{children}</div><div className="mt-6 flex items-center justify-end gap-3">{actions}</div>
      </div>
    </div>
  );
}

export function Donut({ data, center, sub }: { data: { name: string; value: number }[]; center: string; sub: string }) {
  return (
    <div className="flex items-center gap-6">
      <div className="relative h-40 w-40 shrink-0">
        <ResponsiveContainer><PieChart><Pie data={data} dataKey="value" innerRadius={56} outerRadius={76} paddingAngle={2} stroke="none">{data.map((_, i) => <Cell key={i} fill={COL[i % COL.length]} />)}</Pie></PieChart></ResponsiveContainer>
        <div className="absolute inset-0 grid place-items-center text-center"><div><div className="font-display text-2xl font-semibold">{center}</div><div className="text-xs text-mut">{sub}</div></div></div>
      </div>
      <ul className="space-y-1.5 text-sm">{data.map((d, i) => <li key={d.name} className="flex items-center gap-2"><i className="h-2 w-2 rounded-full" style={{ background: COL[i % COL.length] }} />{d.name}<b className="ml-1 font-semibold">{d.value}</b></li>)}</ul>
    </div>
  );
}
