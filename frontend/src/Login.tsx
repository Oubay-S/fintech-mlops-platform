import { useState } from "react";
import { ArrowDown, ArrowUp, Banknote, Plus, Minus } from "lucide-react";
import { useStore } from "./store";
import { Avatar, Banner, Btn, Card, Chip, Field, IconWell, Input } from "./ui";
import { useAuth } from "./auth";
import { errorText, registerRequest } from "./api/client";
import { Logo, Mark } from "./logo";
import { Footer } from "./Layout";

const demo = [
  { id: "salma", name: "Salma B.", title: "Espace client", sub: "Envoyer, demander, retirer de l’argent" },
  { id: "rania", name: "Rania E.", title: "Analyste fraude", sub: "File de revue et décisions" },
  { id: "admin", name: "Admin Système", title: "Administrateur", sub: "Comptes, crédits, audit, système" },
];
const faq: [string, string][] = [["Est-ce de l’argent réel ?", "Non. Les soldes sont simulés."], ["Que se passe-t-il quand un transfert est en vérification ?", "Vos fonds sont réservés et vous êtes notifié quand un analyste décide."], ["Combien de temps dure une demande de paiement ?", "2 minutes à partir de son envoi."], ["Pourquoi mon transfert a-t-il été refusé ?", "Pour des raisons de sécurité dont nous ne partageons pas le détail."]];

export default function Public() {
  const { d } = useStore();
  const auth = useAuth();
  const [view, setView] = useState<"landing" | "login" | "register">("landing");
  const [id, setId] = useState(""); const [pw, setPw] = useState(""); const [busy, setBusy] = useState(false); const [err, setErr] = useState(""); const [note, setNote] = useState("");
  const [f, setF] = useState({ displayName: "", email: "", username: "", phone: "", password: "" });
  const doLogin = async () => { setBusy(true); setErr(""); try { await auth.login(id.trim(), pw); } catch (e) { setErr(errorText(e)); } setBusy(false); };
  const doRegister = async () => { setBusy(true); setErr(""); try { await registerRequest(f); setNote("Compte créé. Connectez-vous pour continuer."); setId(f.username); setView("login"); } catch (e: any) { setErr(e?.errors?.length ? e.errors.map((x: any) => x.message).join(" ") : errorText(e)); } setBusy(false); };
  const [open, setOpen] = useState<number | null>(0);
  if (view === "login" || view === "register") return (
    <div className="min-h-screen bg-mist">
      <div className="mx-auto max-w-[1120px] px-6 py-6"><button onClick={() => setView("landing")}><Logo /></button></div>
      <div className="mx-auto mt-6 max-w-[440px] px-6">
        <Card className="!p-8">
          {auth.mode === "demo" && view === "login" ? (<>
            <h1 className="mb-1 text-[30px]">Choisir un compte</h1>
            <p className="mb-6 text-[15px] text-ink2">Mode démonstration avec données par défaut.</p>
            <div className="space-y-3">{demo.map((x) => (
              <button key={x.id} onClick={() => d({ t: "LOGIN", id: x.id })} className="flex w-full items-center gap-4 rounded-2xl border border-line p-4 text-left transition hover:border-strong hover:bg-mist"><Avatar name={x.name} /><span><span className="block font-semibold">{x.title}</span><span className="block text-sm text-mut">{x.sub}</span></span></button>))}</div>
          </>) : view === "login" ? (<form onSubmit={(e) => { e.preventDefault(); doLogin(); }}>
            <h1 className="mb-6 text-[30px]">Se connecter</h1>
            {note && <Banner>{note}</Banner>}{err && <Banner tone="error">{err}</Banner>}
            <Field label="E-mail ou nom d’utilisateur"><Input value={id} onChange={(e: any) => setId(e.target.value)} autoComplete="username" /></Field>
            <Field label="Mot de passe"><Input type="password" value={pw} onChange={(e: any) => setPw(e.target.value)} autoComplete="current-password" /></Field>
            <Btn disabled={busy || !id || !pw} className="w-full !py-3">{busy ? "Connexion…" : "Se connecter"}</Btn>
            <p className="mt-5 text-sm text-ink2">Nouveau ici ? <Btn v="t" type="button" onClick={() => { setErr(""); setView("register"); }}>Créer un compte</Btn></p>
          </form>) : (<form onSubmit={(e) => { e.preventDefault(); doRegister(); }}>
            <h1 className="mb-6 text-[30px]">Créer votre compte</h1>
            {err && <Banner tone="error">{err}</Banner>}
            <Field label="Nom affiché"><Input value={f.displayName} onChange={(e: any) => setF({ ...f, displayName: e.target.value })} autoComplete="name" /></Field>
            <Field label="E-mail"><Input type="email" value={f.email} onChange={(e: any) => setF({ ...f, email: e.target.value })} autoComplete="email" /></Field>
            <Field label="Nom d’utilisateur" help="3 à 50 caractères."><Input value={f.username} onChange={(e: any) => setF({ ...f, username: e.target.value })} autoComplete="username" /></Field>
            <Field label="Téléphone"><Input type="tel" value={f.phone} onChange={(e: any) => setF({ ...f, phone: e.target.value })} autoComplete="tel" /></Field>
            <Field label="Mot de passe" help={f.password.length >= 10 ? "✓ 10 caractères minimum" : "10 caractères minimum"}><Input type="password" value={f.password} onChange={(e: any) => setF({ ...f, password: e.target.value })} autoComplete="new-password" /></Field>
            <Btn disabled={busy || f.password.length < 10 || !/^\S+@\S+\.\S+$/.test(f.email) || f.username.length < 3 || f.username.length > 50 || !f.displayName || !f.phone} className="w-full !py-3">{busy ? "Création…" : "Créer le compte"}</Btn>
            <p className="mt-5 text-sm text-ink2">Déjà un compte ? <Btn v="t" type="button" onClick={() => { setErr(""); setView("login"); }}>Se connecter</Btn></p>
          </form>)}
          <p className="mt-6 text-xs text-mut">Fonds simulés. Aucun argent réel n’est utilisé.</p>
        </Card>
      </div>
    </div>
  );
  return (
    <div>
      <header className="sticky top-0 z-20 border-b border-line bg-ivory/80 backdrop-blur"><div className="mx-auto flex h-16 max-w-[1120px] items-center gap-8 px-6">
        <Logo /><nav className="mx-auto hidden gap-8 text-sm text-ink2 md:flex"><span>Plateforme</span><span>Comment ça marche</span><span>Revue de sécurité</span><span>FAQ</span></nav>
        <div className="ml-auto flex items-center gap-4"><Btn v="t" onClick={() => setView("login")}>Se connecter</Btn><Btn onClick={() => setView("login")} className="!py-2">Commencer</Btn></div></div></header>
      <section className="mx-auto max-w-[1120px] px-6 pb-24 pt-20 text-center">
        <h1 className="mx-auto max-w-3xl text-[44px] font-bold leading-[1.05] tracking-[-0.03em] md:text-[72px]">Envoyez de l’argent en toute confiance.</h1>
        <p className="mx-auto mt-6 max-w-xl text-[19px] leading-relaxed text-ink2">Fintech vérifie chaque transfert en temps réel. Quand un doute subsiste, une personne regarde de plus près avant que l’argent ne bouge.</p>
        <div className="mt-8 flex justify-center gap-3"><Btn onClick={() => setView("login")} className="!px-6 !py-3">Commencer</Btn><Btn v="o" onClick={() => setView("login")} className="!px-6 !py-3">Se connecter</Btn></div>
        <p className="mt-5 text-xs text-mut">Plateforme simulée. Aucun argent réel n’est utilisé.</p>
        <div className="relative mx-auto mt-16 max-w-3xl text-left">
          <Card className="!p-0 overflow-hidden"><div className="flex items-center gap-1.5 border-b border-line bg-mist px-4 py-3">{[0, 1, 2].map((i) => <i key={i} className="h-2.5 w-2.5 rounded-full bg-strong" />)}<span className="mx-auto text-xs text-mut">File de revue</span></div>
            <div className="p-6"><div className="mb-4 flex justify-between"><b className="font-display text-lg">Cas ouverts et pris en charge</b><span className="text-xs text-mut">12 ouverts</span></div>
              {[["50 000,00", "Amara K*** → Moussa D***", "Quasi-vidage"], ["1 250,50", "Amara K*** → Moussa D***", "Modèle incertain"], ["8 750,00", "Tariq M*** → Amina L***", "Scoring indisponible"]].map(([a, p, r]) => <div key={a} className="grid grid-cols-[110px_1fr_1fr] gap-3 border-t border-line py-3 text-sm"><b className="font-medium text-plum">{a}</b><span>{p}</span><span className="hidden sm:block">{r}</span></div>)}</div></Card>
          <Card className="absolute -bottom-8 right-0 hidden w-60 !p-4 md:block"><div className="rounded-2xl bg-gradient-to-br from-white to-[#EAE7F6] p-4"><p className="text-xs text-mut">Solde</p><p className="font-display text-xl font-bold">1 000 000,00 <span className="text-xs font-normal text-mut">MAD</span></p></div><div className="mt-3 flex items-center gap-3"><IconWell><ArrowUp className="h-4 w-4" /></IconWell><div className="text-sm"><p className="font-medium">Moussa D***</p><Chip k="PENDING_REVIEW" /></div><b className="ml-auto text-sm">−50 000,00</b></div></Card>
        </div>
      </section>
      <section className="bg-mist py-24"><div className="mx-auto max-w-[1120px] px-6">
        <h2 className="mb-10 max-w-lg text-[40px] font-bold leading-tight tracking-[-0.02em]">Tout ce qu’il faut pour déplacer de l’argent.</h2>
        <div className="grid gap-5 md:grid-cols-3">{[[ArrowUp, "Envoyer", "Trouvez quelqu’un par e-mail, nom d’utilisateur ou téléphone, confirmez qui c’est, envoyez."], [ArrowDown, "Demander", "Demandez de l’argent et obtenez une réponse en 2 minutes."], [Banknote, "Retirer", "Remettez de l’argent à un agent de retrait depuis votre portefeuille."]].map(([I, t, x]: any) => <Card key={t}><IconWell><I className="h-5 w-5" /></IconWell><h3 className="mb-2 mt-4 text-xl">{t}</h3><p className="text-[15px] text-ink2">{x}</p></Card>)}</div></div></section>
      <section className="mx-auto max-w-[1120px] px-6 py-24"><h2 className="mb-2 text-[40px] font-bold tracking-[-0.02em]">Chaque transfert est vérifié.</h2><p className="mb-10 text-lg text-ink2">Trois issues possibles, toujours claires.</p>
        <div className="grid gap-8 md:grid-cols-3">{[["COMPLETED", "Terminé", "Le transfert semble légitime et passe automatiquement."], ["PENDING_REVIEW", "En vérification", "Si la vérification est incertaine, vos fonds sont réservés et un analyste décide, en général sous 24 heures."], ["REJECTED", "Refusé", "S’il semble frauduleux, le transfert est arrêté pour des raisons de sécurité."]].map(([k, t, x]) => <div key={k}><Chip k={k} text={t} /><p className="mt-3 text-[15px] text-ink2">{x}</p></div>)}</div></section>
      <section className="bg-mist py-24"><div className="mx-auto max-w-[1120px] px-6"><h2 className="mb-10 text-[40px] font-bold tracking-[-0.02em]">Comment ça marche</h2>
        <ol className="grid gap-5 md:grid-cols-3">{["Créez votre compte. Vous démarrez avec un solde simulé.", "Envoyez ou demandez de l’argent.", "Suivez chaque étape grâce aux notifications et à l’historique."].map((x, i) => <li key={i}><Card><p className="font-display text-3xl font-bold text-lilac">{i + 1}</p><p className="mt-3 text-[15px]">{x}</p></Card></li>)}</ol></div></section>
      <section className="mx-auto max-w-[760px] px-6 py-24"><h2 className="mb-8 text-[40px] font-bold tracking-[-0.02em]">Questions fréquentes</h2>
        {faq.map(([q, a], i) => <div key={q} className="border-t border-line"><button onClick={() => setOpen(open === i ? null : i)} className="flex w-full items-center justify-between py-5 text-left text-[17px] font-medium" aria-expanded={open === i}>{q}{open === i ? <Minus className="h-4 w-4" /> : <Plus className="h-4 w-4" />}</button>{open === i && <p className="pb-5 text-[15px] text-ink2">{a}</p>}</div>)}</section>
      <section className="bg-mist py-20 text-center"><Mark size={40} /><h2 className="mb-6 mt-4 text-[34px] font-bold">Créez votre compte en une minute.</h2><Btn onClick={() => setView("login")} className="!px-6 !py-3">Commencer</Btn></section>
      <Footer />
    </div>
  );
}
