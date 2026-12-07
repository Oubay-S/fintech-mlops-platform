import { useEffect, useMemo, useState } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import { ArrowDown, ArrowUp, Banknote, ChevronLeft, Clock } from "lucide-react";
import { Tx, useStore } from "./store";
import { useAuth } from "./auth";
import { listAgents, lookupReceiver } from "./api/customer";
import { errorText } from "./api/client";
import { AmountInput, Avatar, Btn, Card, Chip, Field, IconWell, Input, Ledger, PageHead, Segmented, Table, Tabs, clock, cn, fd, money, useNow } from "./ui";

const useMine = () => {
  const { s } = useStore();
  const me = s.users[s.me!];
  return { s, me, mine: s.txs.filter((t) => t.from === me.id || t.to === me.id) };
};
const txRow = (s: any, me: any) => (t: Tx) => {
  const out = t.from === me.id, o = s.users[out ? t.to : t.from];
  const icon = t.status === "PENDING_REVIEW" ? <Clock className="h-4 w-4" /> : t.type === "CASH_OUT" ? <Banknote className="h-4 w-4" /> : out ? <ArrowUp className="h-4 w-4" /> : <ArrowDown className="h-4 w-4" />;
  return { icon, main: o.masked, sub: t.type === "CASH_OUT" ? "Retrait d’espèces" : out ? "Envoyé" : "Reçu", amt: <span>{out ? "−" : "+"}{money(t.amt)}</span>, st: t.status === "COMPLETED" ? null : <Chip k={t.status} /> };
};

export function ClientDash() {
  const { s, me, mine } = useMine();
  const nav = useNavigate();
  const waiting = s.reqs.filter((r) => r.to === me.id && r.status === "PENDING").length;
  const recent = [...new Set(mine.filter((t) => t.from === me.id && t.type === "TRANSFER").map((t) => t.to))].slice(0, 4);
  return (
    <div className="grid gap-6 lg:grid-cols-[400px_1fr]">
      <div className="space-y-5">
        <div className="relative overflow-hidden rounded-3xl border border-line bg-gradient-to-br from-white to-[#EAE7F6] p-7 shadow-[0_12px_32px_rgba(27,30,46,0.06)]">
          <div aria-hidden className="absolute -bottom-4 -right-2 opacity-40"><div className="ml-12 h-14 w-14 rounded-lg bg-lilac" /><div className="h-14 w-14 rounded-lg bg-lilac" /><div className="ml-14 h-14 w-14 rounded-lg bg-lilac" /></div>
          <p className="text-sm text-ink2">Solde</p>
          <p className="relative mt-2 font-display text-[44px] font-bold leading-none tracking-[-0.03em]">{money(me.bal)} <span className="text-sm font-normal text-mut">MAD</span></p>
          <p className="relative mt-4 max-w-[260px] text-sm text-ink2">{money(me.bal - me.held)} disponible.{me.held > 0 && ` ${money(me.held)} sont réservés pour les transferts en vérification.`}</p>
        </div>
        <div className="grid grid-cols-3 gap-3">{([["send", "Envoyer", ArrowUp], ["request", "Demander", ArrowDown], ["cash", "Retirer", Banknote]] as const).map(([m, l, I]) => (
          <button key={m} onClick={() => nav("/transfer?m=" + m)} className="rounded-2xl border border-line bg-white p-4 text-left shadow-[0_1px_2px_rgba(27,30,46,0.04)] transition hover:border-strong hover:shadow-md"><IconWell><I className="h-[18px] w-[18px]" /></IconWell><p className="mt-5 text-sm font-semibold">{l}</p></button>))}</div>
        {waiting > 0 && <div className="flex items-center justify-between rounded-2xl bg-tint px-5 py-3.5 text-sm"><span>{waiting} demande{waiting > 1 ? "s" : ""} en attente de votre réponse</span><Btn v="t" onClick={() => nav("/requests")}>Voir</Btn></div>}
        {recent.length > 0 && <Card className="!p-5"><p className="mb-4 text-sm font-semibold">Renvoyer à</p><div className="flex justify-between">{recent.map((id) => <button key={id} onClick={() => nav("/transfer?m=send&to=" + id)} className="flex flex-col items-center gap-2 text-xs"><Avatar name={s.users[id].masked} size={48} />{s.users[id].masked}</button>)}</div></Card>}
      </div>
      <Card className="h-fit"><div className="mb-2 flex items-baseline justify-between"><h2 className="text-[22px]">Transactions récentes</h2><Btn v="t" onClick={() => nav("/tx")}>Tout voir</Btn></div>
        <Ledger rows={mine.slice(0, 5)} per={5} row={txRow(s, me)} empty={<><p className="font-medium text-ink">Aucune transaction</p><p>Envoyez ou demandez de l’argent pour commencer.</p></>} /></Card>
    </div>
  );
}

export function Transfer() {
  const { s, d } = useStore();
  const nav = useNavigate();
  const auth = useAuth();
  const [sp] = useSearchParams();
  const me = s.users[s.me!];
  const [mode, setMode] = useState(sp.get("m") || "send");
  const [q, setQ] = useState("");
  const [rcv, setRcv] = useState<string | null>(sp.get("to"));
  const [agent, setAgent] = useState("amine");
  const [amt, setAmt] = useState("");
  const [note, setNote] = useState("");
  const [err, setErr] = useState("");
  const customers = Object.values(s.users).filter((u) => u.role === "CUSTOMER" && u.kind === "CUSTOMER" && u.id !== me.id);
  const apiMode = auth.mode === "api";
  const lookApi = async () => { try { const r = await lookupReceiver(q.trim()); d({ t: "ADD_USER", id: r.receiverId, name: r.maskedName, kind: "CUSTOMER" }); setRcv(r.receiverId); setErr(""); } catch (e) { setRcv(null); setErr(errorText(e)); } };
  useEffect(() => { if (apiMode && mode === "cash") listAgents().then((l) => { l.forEach((a) => d({ t: "ADD_USER", id: a.userId, name: a.displayName || a.username, kind: "AGENT" })); if (l[0]) setAgent(l[0].userId); }).catch((e) => setErr(errorText(e))); }, [mode]);
  const agents = Object.values(s.users).filter((u) => u.kind === "AGENT" && (!apiMode || u.real));
  const look = () => { if (apiMode) return lookApi(); const k = q.trim().toLowerCase().split("@")[0]; const u = customers.find((x) => x.id === k); setRcv(u ? u.id : null); setErr(u ? "" : "Aucun compte ne correspond. Essayez : youssef, karim, nadia ou hamza."); };
  const go = () => {
    const a = parseFloat(amt);
    if (mode === "cash") d({ t: "SEND", type: "CASH_OUT", to: agent, amt: a });
    else if (mode === "send") d({ t: "SEND", type: "TRANSFER", to: rcv, amt: a });
    else d({ t: "REQ_CREATE", to: rcv, amt: a, note });
    setAmt(""); setNote("");
  };
  const reset = (k: string) => { setMode(k); setRcv(null); setQ(""); setErr(""); };
  const a = parseFloat(amt);
  const valid = a > 0 && (mode === "request" || a <= me.bal - me.held);
  return (
    <div className="mx-auto max-w-[480px]">
      <Card className="!p-7">
        <div className="mb-6 flex items-center gap-3"><button onClick={() => nav(-1)} aria-label="Retour" className="rounded-lg p-1 hover:bg-mist"><ChevronLeft className="h-5 w-5" /></button><h1 className="text-[30px]">{mode === "send" ? "Envoyer de l’argent" : mode === "request" ? "Demander de l’argent" : "Retirer des espèces"}</h1></div>
        <div className="mb-6"><Segmented v={mode} on={reset} items={[["send", "Envoyer"], ["request", "Demander"], ["cash", "Retirer"]]} /></div>
        {mode !== "cash" && (<>
          <Field label={mode === "send" ? "À" : "De"}><div className="flex gap-2"><Input value={q} onChange={(e: any) => setQ(e.target.value)} onKeyDown={(e: any) => e.key === "Enter" && look()} placeholder="E-mail, nom d’utilisateur ou téléphone" /><Btn v="o" onClick={look}>Trouver</Btn></div></Field>
          {err && <p className="-mt-3 mb-4 text-sm text-wine">{err}</p>}
          {rcv && <div className="mb-5 flex items-center gap-3 rounded-2xl bg-mist px-4 py-3"><Avatar name={s.users[rcv].masked} size={32} /><b className="text-sm font-semibold">{s.users[rcv].masked}</b><Btn v="t" className="ml-auto !text-sm" onClick={() => setRcv(null)}>Changer</Btn></div>}
        </>)}
        {mode === "cash" && <Field label="Agent de retrait"><div className="space-y-2">{agents.map((u) => <button key={u.id} onClick={() => setAgent(u.id)} className={cn("flex w-full items-center gap-3 rounded-2xl border p-3 text-sm", agent === u.id ? "border-plum bg-tint" : "border-line")}><Avatar name={u.name} size={32} />{u.name}</button>)}</div></Field>}
        {(rcv || mode === "cash") && (<div className="border-t border-line pt-5">
          <p className="mb-2 text-sm font-medium">Montant</p><AmountInput value={amt} onChange={setAmt} />
          {mode !== "request" && <p className="mb-5 mt-2 text-sm text-mut">Disponible {money(me.bal - me.held)}</p>}
          {mode === "request" && <div className="mt-5"><Field label="Note (facultative)"><Input value={note} onChange={(e: any) => setNote(e.target.value)} placeholder="Part du loyer" maxLength={140} /></Field><p className="-mt-3 mb-5 text-xs text-mut">La demande expire après 2 minutes.</p></div>}
          <Btn onClick={go} disabled={!valid} className="w-full !py-3.5">{mode === "send" ? `Envoyer ${a > 0 ? money(a) : ""}` : mode === "request" ? "Envoyer la demande" : `Retirer ${a > 0 ? money(a) : ""}`}</Btn>
        </div>)}
      </Card>
      <p className="mx-auto mt-6 max-w-sm text-center text-xs leading-relaxed text-mut">À tester : 1 000 vers youssef (approuvé), 20 000 vers karim (revue), 600 000 vers hamza (montant élevé), presque tout le solde (refusé). Puis passez en Analyste.</p>
    </div>
  );
}

export function Requests() {
  const { s, d } = useStore();
  const me = s.users[s.me!];
  const now = useNow();
  const [tab, setTab] = useState("in");
  const rows = s.reqs.filter((r) => (tab === "in" ? r.to === me.id : r.from === me.id));
  return (
    <>
      <PageHead title="Demandes" sub="Une demande est valable 2 minutes" />
      <Card className="!p-0"><div className="px-6 pt-3"><Tabs items={[["in", "Entrantes", s.reqs.filter((r) => r.to === me.id).length], ["out", "Sortantes", s.reqs.filter((r) => r.from === me.id).length]]} v={tab} on={setTab} /></div>
        <Table rows={rows} empty="Aucune demande." cols={[
          { h: tab === "in" ? "De" : "À", r: (r: any) => <span className="flex items-center gap-3"><Avatar name={s.users[tab === "in" ? r.from : r.to].masked} size={32} /><b className="font-semibold">{s.users[tab === "in" ? r.from : r.to].masked}</b></span> },
          { h: "Note", r: (r: any) => <span className="text-ink2">{r.note}</span> },
          { h: "Montant", r: (r: any) => <b className="font-display font-semibold">{money(r.amt)}</b> },
          { h: "Statut", r: (r: any) => <Chip k={r.status} /> },
          { h: "Expiration", r: (r: any) => (r.status === "PENDING" ? <b className="font-semibold text-plum">{clock(r.exp - now, false)}</b> : <span className="text-mut">{fd(r.exp)}</span>) },
          { h: "Actions", right: true, r: (r: any) => r.status !== "PENDING" ? null : tab === "in" ? <div className="flex justify-end gap-2"><Btn onClick={() => d({ t: "REQ_ACCEPT", id: r.id })} className="!px-3 !py-1.5">Accepter</Btn><Btn v="o" onClick={() => d({ t: "REQ_DECLINE", id: r.id })} className="!px-3 !py-1.5">Refuser</Btn></div> : <Btn v="w" onClick={() => d({ t: "REQ_CANCEL", id: r.id })} className="!px-3 !py-1.5">Annuler</Btn> },
        ]} /></Card>
    </>
  );
}

export function TxPage() {
  const { s, me, mine } = useMine();
  const [tab, setTab] = useState("ALL");
  const [q, setQ] = useState("");
  const rows = useMemo(() => mine.filter((t) => (tab === "ALL" || t.status === tab) && (s.users[t.from === me.id ? t.to : t.from].masked + t.id).toLowerCase().includes(q.toLowerCase())), [mine, tab, q]);
  return (
    <>
      <PageHead title="Transactions" right={<div className="w-64"><Input value={q} onChange={(e: any) => setQ(e.target.value)} placeholder="Rechercher" aria-label="Rechercher une transaction" /></div>} />
      <Card>
        <div className="mb-3"><Segmented v={tab} on={setTab} items={[["ALL", "Toutes"], ["COMPLETED", "Terminées"], ["PENDING_REVIEW", "En vérification"], ["REJECTED", "Refusées"]]} /></div>
        <Ledger rows={rows} row={txRow(s, me)} empty={<><p className="font-medium text-ink">Aucune transaction</p><p>Essayez de modifier les filtres.</p></>} />
      </Card>
    </>
  );
}

export function Notifs() {
  const { s, d } = useStore();
  const rows = s.notifs.filter((n) => n.uid === s.me);
  useEffect(() => { const i = setTimeout(() => d({ t: "READ" }), 1500); return () => clearTimeout(i); }, []);
  return (
    <>
      <PageHead title="Notifications" sub={`${rows.filter((n) => !n.read).length} non lue(s)`} right={<Btn v="t" onClick={() => d({ t: "READ" })}>Tout marquer comme lu</Btn>} />
      <Card className="!py-2">{rows.map((n) => <div key={n.id} className="flex items-start gap-3 border-t border-line py-4 first:border-0"><i className={`mt-1.5 h-2 w-2 shrink-0 rounded-full ${n.read ? "bg-line" : "bg-plum"}`} /><div><p className={cn("text-[15px]", !n.read && "font-medium")}>{n.text}</p><p className="text-xs text-mut">{fd(n.at)}</p></div></div>)}{!rows.length && <p className="py-6 text-mut">Vous êtes à jour.</p>}</Card>
    </>
  );
}
