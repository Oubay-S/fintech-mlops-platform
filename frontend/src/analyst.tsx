import { useMemo, useState } from "react";
import { useNavigate, useParams, Link } from "react-router-dom";
import { ChevronLeft } from "lucide-react";
import { Case, useStore } from "./store";
import { Avatar, Banner, Btn, Card, Chip, Dialog, Input, Segmented, Select, Table, clock, cn, fd, money, useNow } from "./ui";

const REASON: Record<string, string> = { MODEL_UNCERTAIN: "Modèle incertain", AMOUNT_HIGH: "Montant élevé", SERVICE_DEGRADED: "Scoring indisponible" };

function CaseTable({ rows, onRow }: { rows: Case[]; onRow: (c: Case) => void }) {
  const { s } = useStore();
  const now = useNow();
  const tx = (c: Case) => s.txs.find((x) => x.id === c.tx)!;
  return (
    <Table rows={rows} per={6} onRow={onRow} empty="La file est vide. Les nouveaux cas apparaissent ici." cols={[
      { h: "Montant", right: true, r: (c: Case) => <b className="font-semibold text-plum">{money(tx(c).amt)}</b> },
      { h: "De", r: (c: Case) => s.users[tx(c).from].masked },
      { h: "Vers", r: (c: Case) => s.users[tx(c).to].masked },
      { h: "Motif", r: (c: Case) => REASON[c.why] || c.why },
      { h: "Reçu", r: (c: Case) => <span className="text-ink2">{fd(c.at)}</span> },
      { h: "Temps restant", right: true, r: (c: Case) => (["OPEN", "CLAIMED"].includes(c.status) ? (() => { const l = c.deadline - now; return <span className={cn("font-medium", l < 1800e3 ? "text-wine" : l < 7200e3 ? "text-warn" : "")}>{clock(l)}</span>; })() : <span className="text-mut">—</span>) },
      { h: "Priorité", r: (c: Case) => <Chip k={c.prio} /> },
      { h: "Statut", r: (c: Case) => <Chip k={c.status} /> },
      { h: "Pris par", r: (c: Case) => (c.by ? (c.by === s.me ? "Vous" : s.users[c.by].name) : "") },
    ]} />
  );
}

export function Queue() {
  const { s } = useStore();
  const nav = useNavigate();
  const now = useNow(30000);
  const [tab, setTab] = useState("ACTIVE");
  const [prio, setPrio] = useState("ALL");
  const [deg, setDeg] = useState(false);
  const [q, setQ] = useState("");
  const grp = (c: Case) => (c.status === "OPEN" ? "OPEN" : c.status === "CLAIMED" ? "CLAIMED" : "DONE");
  const rows = useMemo(() => s.cases.filter((c) => (tab === "ALL" || (tab === "ACTIVE" ? grp(c) !== "DONE" : grp(c) === tab)) && (prio === "ALL" || c.prio === prio) && (!deg || c.why === "SERVICE_DEGRADED") && ("#" + c.id + c.why + s.users[s.txs.find((t) => t.id === c.tx)!.to].masked).toLowerCase().includes(q.toLowerCase())), [s.cases, tab, prio, q, deg]);
  const active = s.cases.filter((c) => grp(c) !== "DONE");
  const oldest = active.length ? Math.max(...active.map((c) => now - c.at)) : 0;
  const h = Math.floor(oldest / 3600e3), m = Math.floor((oldest % 3600e3) / 60e3);
  const degN = active.filter((c) => c.why === "SERVICE_DEGRADED").length;
  return (
    <>
      <h1 className="mb-1 text-[30px]">File de revue</h1>
      <p className="mb-6 text-[15px] text-ink2">{active.length ? `${active.length} cas ouverts. Le plus ancien attend depuis ${h} h ${m} min.` : "Aucun cas ouvert."}{s.users[s.me!].role === "ADMIN" && " Lecture seule pour les administrateurs."}</p>
      {degN > 0 && <Banner tone="warn" title="Scoring dégradé">{degN} cas sont ici parce que le scoring était indisponible. Ils n’ont pas de résultat du modèle.</Banner>}
      <div className="mb-5 flex flex-wrap items-center gap-3">
        <Segmented v={tab} on={setTab} items={[["ACTIVE", "Ouverts et pris en charge"], ["OPEN", "Ouverts"], ["CLAIMED", "Pris en charge"], ["ALL", "Tous"]]} />
        <Select value={prio} onChange={(e: any) => setPrio(e.target.value)} aria-label="Priorité"><option value="ALL">Priorité : toutes</option><option value="HIGH">Haute</option><option value="MEDIUM">Normale</option><option value="LOW">Basse</option></Select>
        <label className="flex items-center gap-2 text-sm"><input type="checkbox" checked={deg} onChange={(e) => setDeg(e.target.checked)} className="h-4 w-4 accent-[#5A4FB0]" />Scoring indisponible seulement</label>
        {(prio !== "ALL" || deg || q) && <Btn v="t" onClick={() => { setPrio("ALL"); setDeg(false); setQ(""); }}>Effacer les filtres</Btn>}
        <div className="ml-auto w-56"><Input value={q} onChange={(e: any) => setQ(e.target.value)} placeholder="Rechercher un cas" aria-label="Rechercher un cas" className="!py-2" /></div>
      </div>
      <Card className="!p-0"><CaseTable rows={rows} onRow={(c) => nav("/queue/" + c.id)} /></Card>
    </>
  );
}

const WHY: Record<string, string> = { MODEL_UNCERTAIN: "Envoyé en revue parce que le modèle n’a pas pu décider avec confiance.", AMOUNT_HIGH: "Le modèle l’a jugé légitime, mais le montant dépasse le seuil de revue.", SERVICE_DEGRADED: "Envoyé en revue par précaution parce que le scoring était indisponible." };
const SET: Record<string, string> = { legit: "Légitime seulement", fraud: "Fraude seulement", "legit,fraud": "Légitime et fraude" };

export function CaseDetail() {
  const { id } = useParams();
  const { s, d } = useStore();
  const nav = useNavigate();
  const now = useNow();
  const [why, setWhy] = useState("");
  const [choice, setChoice] = useState<"yes" | "no" | "">("");
  const [ask, setAsk] = useState(false);
  const c = s.cases.find((x) => x.id === +id!);
  if (!c) return <p>Cas introuvable.</p>;
  const tx = s.txs.find((t) => t.id === c.tx)!, f = s.users[tx.from], r = s.users[tx.to];
  const me = s.users[s.me!], can = me.role === "ANALYST" && ["OPEN", "CLAIMED"].includes(c.status);
  const act = ["OPEN", "CLAIMED"].includes(c.status);
  const left = c.deadline - now;
  const wk = (u: string) => s.txs.filter((t) => (t.from === u || t.to === u) && now - t.at < 7 * 864e5);
  const wsum = (u: string) => wk(u).reduce((a, t) => a + t.amt, 0);
  const ex: [string, number][] = [["Montant du transfert", Math.min(0.9, tx.amt / 1000000)], ["Premier transfert vers ce destinataire", 0.22], ["Ancienneté et vérification de l’expéditeur", -0.26]];
  const rowsP: [string, string, string][] = [["Nom", f.masked, r.masked], ["Vérification d’identité", f.kyc, r.kyc], ["Statut du compte", "Actif", "Actif"], ["Compte depuis", f.since, r.since], ["Solde", money(f.bal), money(r.bal)], ["7 derniers jours", `${wk(f.id).length} transferts (${money(wsum(f.id))})`, `${wk(r.id).length} transferts (${money(wsum(r.id))})`]];
  const ok = choice !== "" && why.trim().length >= 10;
  const submit = () => { d({ t: "DECIDE", id: c.id, yes: choice === "yes", why }); setAsk(false); nav("/queue"); };
  const DL = ({ k, children }: any) => <div className="flex items-center justify-between border-b border-line py-3 text-sm"><span className="text-ink2">{k}</span><span className="font-medium">{children}</span></div>;
  return (
    <>
      <Link to="/queue" className="mb-4 inline-flex items-center gap-1 text-sm text-plum hover:underline"><ChevronLeft className="h-4 w-4" />File de revue</Link>
      <div className="mb-6 flex flex-wrap items-start justify-between gap-4">
        <div><div className="flex items-center gap-3"><h1 className="text-[28px]">Cas</h1><code className="text-xs text-mut">{String(c.id).padStart(8, "0")}</code><Chip k={c.status} /></div>
          <p className="mt-2 flex flex-wrap items-baseline gap-3"><span className="font-display text-[44px] font-bold leading-none tracking-[-0.03em]">{money(tx.amt)}</span><span className="text-sm text-mut">MAD</span><span className="text-[15px] text-ink2">{tx.type === "CASH_OUT" ? `Retrait d’espèces vers ${r.masked}` : `Transfert de ${f.masked} vers ${r.masked}`}</span></p>
          <p className="mt-2 text-xs text-mut">Consulter ce cas est enregistré dans le journal d’audit.</p></div>
        {act && <p className="text-sm text-ink2">Rejet automatique dans <b className={cn("font-semibold", left < 1800e3 ? "text-wine" : left < 7200e3 ? "text-warn" : "text-ink")}>{clock(left)}</b></p>}
      </div>
      <p className="mb-6 text-[15px]">{WHY[c.why]}</p>
      <div className="grid items-start gap-6 lg:grid-cols-[1fr_300px]">
        <div className="space-y-6">
          <Card><h2 className="mb-4 text-lg">Les deux parties</h2>
            <div className="grid grid-cols-[170px_1fr_1fr] text-sm"><div className="border-b border-line py-3 text-ink2">Détail</div><div className="flex items-center gap-2 border-b border-line py-3 font-medium"><Avatar name={f.masked} size={24} />Expéditeur</div><div className="flex items-center gap-2 border-b border-line py-3 font-medium"><Avatar name={r.masked} size={24} />Destinataire</div>
              {rowsP.map(([k, a, b]) => <div key={k} className="contents"><div className="border-b border-line py-3.5 text-ink2 last:border-0">{k}</div><div className="border-b border-line py-3.5">{a}</div><div className="border-b border-line py-3.5">{b}</div></div>)}</div></Card>
          <Card><h2 className="mb-4 text-lg">Modèle</h2>
            {c.set.length === 0 ? <Banner>Pas de résultat du modèle. Le scoring était indisponible au moment du transfert.</Banner> : <>
              <div className="grid gap-x-10 md:grid-cols-2">
                <DL k="Probabilité de fraude">{(c.p * 100).toFixed(2).replace(".", ",")} %</DL>
                <DL k="Score d’incertitude"><span className="flex items-center gap-3"><span className="relative h-1.5 w-24 rounded-full bg-line"><i className="absolute top-1/2 h-3 w-1.5 -translate-y-1/2 rounded-sm bg-plum" style={{ left: `${c.u * 100}%` }} /></span>{c.u.toFixed(2).replace(".", ",")}</span></DL>
                <DL k="Ensemble de prédiction">{SET[c.set.join(",")] || c.set.join(", ")}</DL><DL k="Niveau de confiance">95 %</DL>
                <DL k="Modèle"><code className="text-xs">fraud-xgb</code></DL><DL k="Version">7</DL><DL k="Étape">Production</DL><DL k="Version de la politique">2026.11</DL></div>
              <h3 className="mb-3 mt-6 text-sm">Facteurs principaux</h3>
              <div className="space-y-3">{ex.map(([k, v]) => <div key={k} className="grid grid-cols-[1fr_180px_48px] items-center gap-3 text-sm"><span>{k}</span><span className="relative h-2 rounded-full bg-mist"><i className={cn("absolute top-0 h-2 rounded-full", v > 0 ? "bg-ink left-0" : "bg-strong left-0")} style={{ width: `${Math.abs(v) * 100 * 1.8}%` }} /></span><span className="text-right font-mono text-xs">{v > 0 ? "+" : "−"}{Math.abs(v).toFixed(2)}</span></div>)}</div>
              <p className="mt-3 text-xs text-mut">Contribution au score du modèle. Les valeurs positives augmentent le risque de la transaction.</p></>}
          </Card>
          <Card><h2 className="mb-4 text-lg">Historique</h2>
            <ul className="space-y-4 text-sm"><li className="flex gap-3"><i className="mt-1.5 h-2 w-2 rounded-full bg-plum" /><span>Cas ouvert<span className="block text-xs text-mut">{fd(c.at)}</span></span></li>
              {c.by && <li className="flex gap-3"><i className="mt-1.5 h-2 w-2 rounded-full bg-plum" /><span>Pris en charge par {s.users[c.by].name}</span></li>}
              {c.note && <li className="flex gap-3"><i className="mt-1.5 h-2 w-2 rounded-full bg-plum" /><span>Décision : {c.note}</span></li>}</ul></Card>
        </div>
        <Card className="lg:sticky lg:top-6">
          {can ? (<>
            <div className="mb-5 flex items-center justify-between gap-2"><span className="flex items-center gap-2 text-sm"><i className={cn("h-2 w-2 rounded-full", c.status === "CLAIMED" ? "bg-warn" : "bg-mut")} />{c.status === "CLAIMED" ? (c.by === me.id ? "Pris en charge par vous" : "Pris par un autre analyste") : "Non pris en charge"}</span><Btn v="o" className="!px-3 !py-1.5 !text-xs" onClick={() => d({ t: c.status === "OPEN" ? "CLAIM" : "RELEASE", id: c.id })}>{c.status === "OPEN" ? "Prendre" : "Libérer"}</Btn></div>
            <fieldset className="mb-5"><legend className="mb-2 text-sm font-medium">Décision</legend>
              <div className="grid grid-cols-2 gap-3">{([["yes", "Approuver"], ["no", "Rejeter"]] as const).map(([k, l]) => <button key={k} role="radio" aria-checked={choice === k} onClick={() => setChoice(k)} className={cn("rounded-xl border px-3 py-2.5 text-sm font-semibold", choice === k ? "border-plum bg-tint text-plum outline outline-2 outline-plum" : "border-strong bg-white hover:bg-mist")}>{l}</button>)}</div></fieldset>
            <label className="block text-sm font-medium">Motif<textarea value={why} onChange={(e) => setWhy(e.target.value)} rows={4} placeholder="Expliquez les éléments qui fondent votre décision" className="mt-1.5 w-full rounded-xl border border-strong bg-white p-3 text-[15px] font-normal outline-none focus:border-plum" /></label>
            <p className="mb-5 mt-1.5 text-xs text-mut">10 caractères minimum. Enregistré avec votre décision, non modifiable.</p>
            <Btn disabled={!ok} className="w-full !py-3" onClick={() => setAsk(true)}>Vérifier la décision</Btn>
          </>) : me.role === "ADMIN" && act ? <p className="text-sm text-ink2">Les administrateurs peuvent consulter les cas mais pas les trancher.</p> : <p className="text-sm text-ink2">Ce cas est clôturé.</p>}
        </Card>
      </div>
      <Dialog open={ask} title={choice === "yes" ? "Approuver ce transfert ?" : "Rejeter ce transfert ?"} actions={<><Btn v="o" onClick={() => setAsk(false)}>Annuler</Btn><Btn onClick={submit}>{choice === "yes" ? "Approuver le transfert" : "Rejeter le transfert"}</Btn></>}>
        {choice === "yes" ? `${money(tx.amt)} MAD seront transférés de ${f.masked} vers ${r.masked}. Cette action est irréversible.` : "Les fonds réservés de l’expéditeur seront libérés. Cette action est irréversible."}
      </Dialog>
    </>
  );
}
