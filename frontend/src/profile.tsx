import { useEffect, useState } from "react";
import { Bell, HelpCircle, Lock, User, Wallet } from "lucide-react";
import { useStore } from "./store";
import { useAuth } from "./auth";
import { getMyProfileRetry, Profile as Prof, updateMyName } from "./api/customer";
import { errorText } from "./api/client";
import { Avatar, Btn, Card, Chip, Dialog, Field, Input, money, Switch, cn } from "./ui";

const sections = [["perso", "Informations personnelles", User], ["secu", "Sécurité", Lock], ["notif", "Notifications", Bell], ["compte", "Compte", Wallet], ["aide", "Aide et à propos", HelpCircle]] as const;

export function Profile() {
  const { s, d } = useStore();
  const auth = useAuth();
  const me = s.users[s.me!];
  const [real, setReal] = useState<Prof | null>(null);
  const [loadErr, setLoadErr] = useState("");
  const [edit, setEdit] = useState(false);
  const [name, setName] = useState(me.name);
  const [pw, setPw] = useState(false);
  const [inApp, setInApp] = useState(true);
  const [mail, setMail] = useState(true);
  const [help, setHelp] = useState(false);
  const [act, setAct] = useState("perso");
  const api = auth.mode === "api";
  useEffect(() => { if (api && me.role === "CUSTOMER") getMyProfileRetry().then((p) => { setReal(p); setName(p.displayName); }).catch((e) => setLoadErr(errorText(e))); }, []);
  const KYC: Record<string, string> = { PENDING: "En attente", VERIFIED: "Vérifié", REJECTED: "Refusé" };
  const v = real ? { name: real.displayName, email: real.email, username: real.username, phone: real.phone || "Non renseigné", kyc: KYC[real.kycStatus], status: real.accountStatus === "ACTIVE" ? "ACTIVE" : "BLOCKED", since: real.createdAt.slice(0, 7) } : { name: me.name, email: me.email, username: me.id, phone: "+212 6 00 00 00 00", kyc: me.kyc, status: me.status, since: me.since };
  const canEdit = !api || (me.role === "CUSTOMER" && !!real);
  const save = async () => {
    if (api && real) { try { const p = await updateMyName(name.trim()); setReal(p); d({ t: "SET_NAME", name: p.displayName }); d({ t: "TOAST", text: "Profil mis à jour." }); setEdit(false); } catch (e) { d({ t: "TOAST", text: errorText(e) }); } }
    else { d({ t: "RENAME", name: name.trim() }); setEdit(false); }
  };
  const go = (k: string) => { setAct(k); document.getElementById(k)?.scrollIntoView({ behavior: "smooth", block: "start" }); };
  const role = me.role === "CUSTOMER" ? (me.kind === "AGENT" ? "Agent de retrait" : "Client") : me.role === "ANALYST" ? "Analyste fraude" : "Administrateur";
  const Row = ({ k, v, right, id }: any) => <div id={id} className="flex items-center justify-between gap-4 border-t border-line px-6 py-4 first:border-0"><div className="min-w-0"><p className="text-xs text-mut">{k}</p><div className="text-[15px]">{v}</div></div>{right}</div>;
  return (
    <div className="mx-auto max-w-[1000px]">
      {loadErr && <p className="mb-6 rounded-2xl bg-[#F8E9EA] p-4 text-sm">{loadErr}</p>}
      <div className="mb-10 flex items-center gap-5 border-b border-line pb-8"><Avatar name={v.name} size={80} /><div><div className="flex items-center gap-3"><h1 className="text-[30px]">{v.name}</h1><Chip k={v.status} /></div><p className="text-ink2">@{v.username} · {role}</p></div></div>
      <div className="grid gap-8 md:grid-cols-[260px_1fr]">
        <nav className="h-fit rounded-3xl border border-line bg-white p-3 shadow-[0_1px_2px_rgba(27,30,46,0.04)] md:sticky md:top-24">{sections.map(([k, l, I]) => <button key={k} onClick={() => go(k)} className={cn("flex w-full items-center gap-3 rounded-xl px-4 py-3 text-sm font-medium", act === k ? "bg-tint text-plum" : "text-ink2 hover:bg-mist")}><I className="h-4 w-4" />{l}</button>)}</nav>
        <div className="space-y-6">
          <Card className="!p-0" ><h2 id="perso" className="px-6 py-5 text-lg">Informations personnelles</h2>
            <Row k="Nom affiché" v={edit ? <Input value={name} onChange={(e: any) => setName(e.target.value)} className="mt-1 !py-2" /> : v.name} right={edit ? <div className="flex gap-2"><Btn v="o" className="!px-3 !py-1.5" onClick={() => { setEdit(false); setName(me.name); }}>Annuler</Btn><Btn className="!px-3 !py-1.5" disabled={name.trim().length < 2} onClick={save}>Enregistrer</Btn></div> : canEdit ? <Btn v="o" className="!px-4 !py-1.5" onClick={() => setEdit(true)}>Modifier</Btn> : null} />
            <Row k="E-mail" v={v.email} right={<span className="text-xs text-mut">Vérifié</span>} /><Row k="Nom d’utilisateur" v={"@" + v.username} /><Row k="Téléphone" v={v.phone} /></Card>
          <Card className="!p-0"><h2 id="secu" className="px-6 py-5 text-lg">Sécurité</h2>
            <Row k="Mot de passe" v={<span className="text-sm text-mut">Dernière modification il y a 30 jours</span>} right={<Btn v="o" className="!px-4 !py-1.5" onClick={() => setPw(true)}>Changer</Btn>} />
            <Row k="Historique de connexion" v={<span className="text-sm text-mut">Dernière connexion : aujourd’hui</span>} right={<Btn v="t" className="!text-sm">Voir</Btn>} />
            <Row k="Session" v={<span className="text-sm text-mut">Connecté sur ce navigateur</span>} right={<Btn v="w" className="!px-4 !py-1.5" onClick={() => { auth.logout(); d({ t: "LOGOUT" }); }}>Se déconnecter</Btn>} /></Card>
          <Card className="!p-0"><h2 id="notif" className="px-6 py-5 text-lg">Notifications</h2>
            <Row k="Notifications dans l’application" v={<span className="text-sm text-mut">Transferts, résultats de revue et demandes</span>} right={<Switch on={inApp} set={setInApp} label="Notifications dans l’application" />} />
            <Row k="Notifications par e-mail" v={<span className="text-sm text-mut">Un résumé quand un transfert passe en revue ou se termine</span>} right={<Switch on={mail} set={setMail} label="Notifications par e-mail" />} /></Card>
          <Card className="!p-0"><h2 id="compte" className="px-6 py-5 text-lg">Compte</h2>
            <Row k="Statut du compte" v={<Chip k={v.status} />} /><Row k="Vérification d’identité" v={v.kyc} /><Row k="Membre depuis" v={v.since} />{me.role === "CUSTOMER" && me.kind !== "AGENT" && <Row k="Portefeuille" v={`${money(me.bal - me.held)} MAD disponibles`} />}</Card>
          <Card className="!p-0"><h2 id="aide" className="px-6 py-5 text-lg">Aide et à propos</h2>
            <Row k="Comment fonctionne la revue des transferts" v={help ? <p className="mt-1 max-w-md text-sm text-ink2">Chaque transfert est vérifié. Il est soit terminé, soit refusé, soit mis en vérification : dans ce dernier cas vos fonds sont réservés et un analyste décide, en général sous 24 heures.</p> : null} right={<Btn v="t" className="!text-sm" onClick={() => setHelp(!help)}>{help ? "Masquer" : "Lire"}</Btn>} />
            <Row k="À propos" v="Plateforme simulée. Aucun argent réel n’est utilisé." /></Card>
        </div>
      </div>
      <Dialog open={pw} title="Changer le mot de passe" actions={<><Btn v="o" onClick={() => setPw(false)}>Annuler</Btn><Btn onClick={() => { setPw(false); d({ t: "TOAST", text: "Mot de passe mis à jour (démonstration)." }); }}>Mettre à jour</Btn></>}>
        <Field label="Mot de passe actuel"><Input type="password" /></Field><Field label="Nouveau mot de passe" help="10 caractères minimum."><Input type="password" /></Field>
      </Dialog>
    </div>
  );
}
