import { useEffect, useMemo, useState } from "react";
import { Role, useStore } from "./store";
import { Btn, Card, Chip, Field, Input, PageHead, Select, Table, Tabs, fd, money } from "./ui";
import { MODE, useAuth } from "./auth";
import { createStaff, listCustomers, Profile, setStatus } from "./api/customer";
import { errorText } from "./api/client";

function UsersDemo() {
  const { s, d } = useStore();
  const [uid, setUid] = useState("salma");
  const [amt, setAmt] = useState("");
  const [name, setName] = useState("");
  const [role, setRole] = useState<Role>("ANALYST");
  const rows = Object.values(s.users);
  return (
    <>
      <PageHead title="Utilisateurs" sub="Gestion des comptes et des portefeuilles" />
      <div className="mb-6 grid gap-6 md:grid-cols-2">
        <Card><h2 className="mb-3 text-base">Créditer un portefeuille (argent simulé)</h2>
          <div className="flex gap-2"><Select value={uid} onChange={(e: any) => setUid(e.target.value)}>{rows.filter((u) => u.role === "CUSTOMER").map((u) => <option key={u.id} value={u.id}>{u.name}</option>)}</Select><Input value={amt} onChange={(e: any) => setAmt(e.target.value)} placeholder="Montant" /><Btn onClick={() => { d({ t: "TOPUP", uid, amt: parseFloat(amt.replace(",", ".")) }); setAmt(""); }}>Créditer</Btn></div></Card>
        <Card><h2 className="mb-3 text-base">Créer un compte du personnel</h2>
          <div className="flex gap-2"><Input value={name} onChange={(e: any) => setName(e.target.value)} placeholder="Nom complet" /><Select value={role} onChange={(e: any) => setRole(e.target.value)}><option value="ANALYST">Analyste</option><option value="ADMIN">Admin</option></Select><Btn disabled={!name.trim()} onClick={() => { d({ t: "STAFF", name, role }); setName(""); }}>Créer</Btn></div></Card>
      </div>
      <Card className="!p-0"><Table rows={rows} per={8} cols={[
        { h: "Utilisateur", r: (u: any) => <div className="flex items-center gap-3"><div className="grid h-9 w-9 place-items-center rounded-xl bg-tint text-sm font-semibold text-plum">{u.name[0]}</div><div><b>{u.name}</b><div className="text-xs text-mut">{u.email}</div></div></div> },
        { h: "Rôle", r: (u: any) => (u.kind === "AGENT" ? "Agent de retrait" : u.role === "CUSTOMER" ? "Client" : u.role === "ANALYST" ? "Analyste" : "Admin") },
        { h: "KYC", r: (u: any) => u.kyc },
        { h: "Solde", r: (u: any) => (u.role === "CUSTOMER" ? <b className="font-display">{money(u.bal)}</b> : <span className="text-mut">Pas de portefeuille</span>) },
        { h: "Statut", r: (u: any) => <Chip k={u.status} /> },
        { h: "Action", right: true, r: (u: any) => u.role !== "ADMIN" && <Btn v={u.status === "ACTIVE" ? "w" : "l"} className="!px-3 !py-1.5" onClick={() => d({ t: "BLOCK", uid: u.id })}>{u.status === "ACTIVE" ? "Bloquer" : "Débloquer"}</Btn> },
      ]} /></Card>
    </>
  );
}

export function Audit() {
  const { s } = useStore();
  const [q, setQ] = useState("");
  const rows = useMemo(() => s.audit.filter((a) => (a.action + a.actor + a.detail).toLowerCase().includes(q.toLowerCase())), [s.audit, q]);
  return (
    <>
      <PageHead title="Journal d’audit" sub="Piste immuable des actions significatives" right={<div className="w-64"><Input value={q} onChange={(e: any) => setQ(e.target.value)} placeholder="Filtrer (acteur, action)" /></div>} />
      <Card className="!p-0"><Table rows={rows} per={8} cols={[
        { h: "Date", r: (a: any) => <span className="text-mut">{fd(a.at)}</span> },
        { h: "Acteur", r: (a: any) => <b>{a.actor}</b> },
        { h: "Action", r: (a: any) => <code className="rounded bg-tint px-2 py-1 text-xs text-plum">{a.action}</code> },
        { h: "Détail", r: (a: any) => a.detail },
      ]} /></Card>
    </>
  );
}

export function System() {
  const { s, d } = useStore();
  const [res, setRes] = useState<string[] | null>(null);
  const verify = () => {
    const us = Object.values(s.users);
    const held = s.txs.filter((t) => t.status === "PENDING_REVIEW");
    const i1 = us.every((u) => u.bal >= 0 && u.held <= u.bal);
    const i2 = us.every((u) => Math.abs(u.held - held.filter((t) => t.from === u.id).reduce((a, t) => a + t.amt, 0)) < 0.01);
    const i3 = Math.abs(us.reduce((a, u) => a + u.bal, 0) - (s.baseTotal + s.tops)) < 0.01;
    setRes([`I1 soldes cohérents : ${i1 ? "✔" : "✘"}`, `I2 fonds réservés = transferts en revue : ${i2 ? "✔" : "✘"}`, `I3 somme des soldes = crédits (${money(s.baseTotal + s.tops)}) : ${i3 ? "✔" : "✘"}`]);
  };
  return (
    <>
      <PageHead title="Système" sub="Vérification du grand livre et simulation de pannes" />
      <div className="grid gap-6 md:grid-cols-2">
        <Card><div className="mb-3 flex items-center gap-3"><h2 className="text-base">Vérifier le grand livre</h2></div>
          <p className="mb-4 text-sm text-mut">Recalcule les invariants I1 à I3 (l’argent n’est jamais créé ni perdu).</p><Btn onClick={verify}>Lancer la vérification</Btn>
          {res && <ul className="mt-4 space-y-1.5 rounded-xl bg-tint p-4 text-sm">{res.map((x) => <li key={x}>{x}</li>)}</ul>}</Card>
        <Card><div className="mb-3 flex items-center gap-3"><h2 className="text-base">ML Serving</h2></div>
          <p className="mb-4 text-sm text-mut">Simule une panne du modèle : la règle R2 envoie tous les nouveaux transferts en revue humaine.</p>
          <div className="flex items-center gap-4"><Chip k={s.mlDown ? "REJECTED" : "COMPLETED"} text={s.mlDown ? "Dégradé" : "Opérationnel"} /><Btn v={s.mlDown ? "g" : "w"} onClick={() => d({ t: "ML" })}>{s.mlDown ? "Rétablir" : "Simuler une panne"}</Btn></div></Card>
      </div>
    </>
  );
}

export const Users = () => (MODE === "api" ? <UsersApi /> : <UsersDemo />);

// Version connectée : liste et statut via customer-service, création via auth-service.
function UsersApi() {
  const { d } = useStore();
  const { user } = useAuth();
  const [rows, setRows] = useState<Profile[]>([]);
  const [q, setQ] = useState("");
  const [err, setErr] = useState("");
  const [busy, setBusy] = useState(false);
  const [f, setF] = useState({ displayName: "", email: "", username: "", phone: "", password: "", role: "ANALYST" as "ANALYST" | "ADMIN" | "AGENT" });
  const load = () => listCustomers({ search: q }).then((p) => { setRows(p.content); setErr(""); }).catch((e) => setErr(errorText(e)));
  useEffect(() => { const t = setTimeout(load, 300); return () => clearTimeout(t); }, [q]);
  const toggle = async (c: Profile) => { try { await setStatus(c.userId, c.accountStatus === "ACTIVE" ? "BLOCKED" : "ACTIVE"); d({ t: "TOAST", text: c.accountStatus === "ACTIVE" ? "Utilisateur bloqué." : "Utilisateur débloqué." }); load(); } catch (e) { d({ t: "TOAST", text: errorText(e) }); } };
  const create = async () => { setBusy(true); try { await createStaff(f); d({ t: "TOAST", text: "Compte créé." }); setF({ ...f, displayName: "", email: "", username: "", phone: "", password: "" }); setTimeout(load, 1500); } catch (e: any) { d({ t: "TOAST", text: e?.errors?.length ? e.errors.map((x: any) => x.message).join(" ") : errorText(e) }); } setBusy(false); };
  const KIND: Record<string, string> = { AGENT: "Agent de retrait", MERCHANT: "Commerçant", PERSONAL: "Client" };
  const KYC: Record<string, string> = { PENDING: "En attente", VERIFIED: "Vérifié", REJECTED: "Refusé" };
  const ok = f.password.length >= 10 && /^\S+@\S+\.\S+$/.test(f.email) && f.username.length >= 3 && !!f.phone && !!f.displayName;
  return (
    <>
      <PageHead title="Utilisateurs" sub="Comptes enregistrés dans le service client" right={<div className="w-64"><Input value={q} onChange={(e: any) => setQ(e.target.value)} placeholder="Rechercher" aria-label="Rechercher un utilisateur" /></div>} />
      {err && <p className="mb-5 rounded-2xl bg-[#F8E9EA] p-4 text-sm">{err}</p>}
      <Card className="mb-6 !p-0"><Table rows={rows} per={8} empty="Aucun utilisateur." cols={[
        { h: "Utilisateur", r: (c: Profile) => <div><b className="font-semibold">{c.displayName}</b><div className="text-xs text-mut">{c.email}</div></div> },
        { h: "Nom d’utilisateur", r: (c: Profile) => "@" + c.username },
        { h: "Type", r: (c: Profile) => KIND[c.accountKind] || c.accountKind },
        { h: "Identité", r: (c: Profile) => KYC[c.kycStatus] },
        { h: "Statut", r: (c: Profile) => <Chip k={c.accountStatus} /> },
        { h: "Créé", r: (c: Profile) => <span className="text-ink2">{fd(new Date(c.createdAt).getTime())}</span> },
        { h: "Action", right: true, r: (c: Profile) => c.userId === user?.id ? null : <Btn v={c.accountStatus === "ACTIVE" ? "w" : "o"} className="!px-3 !py-1.5" onClick={() => toggle(c)}>{c.accountStatus === "ACTIVE" ? "Bloquer" : "Débloquer"}</Btn> },
      ]} /></Card>
      <Card><h2 className="mb-4 text-lg">Créer un compte du personnel ou un agent</h2>
        <div className="grid gap-x-4 md:grid-cols-2">
          <Field label="Nom affiché"><Input value={f.displayName} onChange={(e: any) => setF({ ...f, displayName: e.target.value })} /></Field>
          <Field label="E-mail"><Input type="email" value={f.email} onChange={(e: any) => setF({ ...f, email: e.target.value })} /></Field>
          <Field label="Nom d’utilisateur" help="3 à 50 caractères."><Input value={f.username} onChange={(e: any) => setF({ ...f, username: e.target.value })} /></Field>
          <Field label="Téléphone"><Input type="tel" value={f.phone} onChange={(e: any) => setF({ ...f, phone: e.target.value })} /></Field>
          <Field label="Mot de passe initial" help="10 caractères minimum."><Input type="password" value={f.password} onChange={(e: any) => setF({ ...f, password: e.target.value })} /></Field>
          <Field label="Rôle"><Select className="w-full" value={f.role} onChange={(e: any) => setF({ ...f, role: e.target.value })}><option value="ANALYST">Analyste fraude</option><option value="ADMIN">Administrateur</option><option value="AGENT">Agent de retrait</option></Select></Field>
        </div>
        <Btn disabled={!ok || busy} onClick={create}>{busy ? "Création…" : "Créer le compte"}</Btn>
      </Card>
    </>
  );
}
