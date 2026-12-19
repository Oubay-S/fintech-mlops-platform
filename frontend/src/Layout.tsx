import { NavLink, Outlet, useNavigate } from "react-router-dom";
import { useEffect, useState } from "react";
import { Bell, ChevronDown } from "lucide-react";
import { useStore } from "./store";
import { Avatar, Btn, Chip, clock, cn, Dialog, money, useNow } from "./ui";
import { Logo } from "./logo";
import { useAuth } from "./auth";

const topLink = ({ isActive }: { isActive: boolean }) => cn("relative px-1 py-5 text-sm font-medium", isActive ? "text-plum after:absolute after:inset-x-0 after:bottom-0 after:h-0.5 after:bg-plum" : "text-ink2 hover:text-ink");
const sideLink = ({ isActive }: { isActive: boolean }) => cn("flex h-10 items-center justify-between rounded-xl px-3.5 text-sm font-medium", isActive ? "bg-tint text-plum" : "text-ink2 hover:bg-mist hover:text-ink");

export function Footer() {
  const cols: [string, string[]][] = [["Plateforme", ["Comment ça marche", "Revue de sécurité", "FAQ"]], ["Compte", ["Se connecter", "Créer un compte", "Profil"]], ["À propos de cette démo", ["Fonds simulés", "Revue des fraudes"]]];
  return (
    <footer className="mt-16 border-t border-line bg-mist">
      <div className="mx-auto grid max-w-[1120px] gap-8 px-6 py-10 text-xs text-ink2 sm:grid-cols-4">
        {cols.map(([t, l]) => <div key={t}><p className="mb-3 font-semibold text-ink">{t}</p><ul className="space-y-2">{l.map((x) => <li key={x}>{x}</li>)}</ul></div>)}
        <div><Logo size={20} /><p className="mt-3">Un portefeuille simulé avec de vraies protections.</p></div>
      </div>
      <p className="mx-auto max-w-[1120px] border-t border-line px-6 py-5 text-xs text-mut">© 2026 Fintech. Fonds simulés. Aucun argent réel n’est utilisé.</p>
    </footer>
  );
}

export default function Layout() {
  const { s, d } = useStore();
  const auth = useAuth();
  const nav = useNavigate();
  const me = s.users[s.me!];
  const now = useNow();
  const [off, setOff] = useState<string | null>(null);
  const [menu, setMenu] = useState(false);
  useEffect(() => { const i = setInterval(() => d({ t: "TICK" }), 3000); return () => clearInterval(i); }, []);
  useEffect(() => { if (s.toast) { const i = setTimeout(() => d({ t: "CLEAR" }), 4500); return () => clearTimeout(i); } }, [s.toast]);

  const customer = me.role === "CUSTOMER";
  const unread = s.notifs.filter((n) => n.uid === me.id && !n.read).length;
  const pend = s.reqs.filter((r) => r.to === me.id && r.status === "PENDING" && r.exp > now);
  const open = s.cases.filter((c) => c.status === "OPEN" || c.status === "CLAIMED").length;
  const pop = customer ? pend[0] : undefined;
  const logout = () => { auth.logout(); d({ t: "LOGOUT" }); nav("/"); };
  const staff: [string, string, number?][] = me.role === "ANALYST" ? [["/queue", "File de revue", open], ["/ml", "Analyses ML"]] : [["/users", "Utilisateurs"], ["/audit", "Journal d’audit"], ["/queue", "File de revue", open], ["/ml", "Analyses ML"], ["/system", "Système"]];

  const bell = (
    <button onClick={() => nav("/notifs")} className="relative rounded-xl p-2 text-ink2 hover:bg-mist" aria-label={`Notifications${unread ? `, ${unread} non lues` : ""}`}><Bell className="h-5 w-5" />{unread > 0 && <i className="absolute -right-0.5 -top-0.5 grid h-4 min-w-4 place-items-center rounded-[5px] bg-plum px-1 text-[10px] font-semibold not-italic text-white">{unread > 9 ? "9+" : unread}</i>}</button>
  );
  const account = (
    <div className="relative">
      <button onClick={() => setMenu(!menu)} className="flex items-center gap-1 rounded-full bg-tint py-1 pl-1 pr-2.5 text-xs font-semibold text-plum" aria-haspopup="menu" aria-expanded={menu}><Avatar name={me.name} size={28} /><ChevronDown className="h-3.5 w-3.5" /></button>
      {menu && <div role="menu" className="absolute right-0 z-30 mt-2 w-52 rounded-2xl bg-white p-1.5 shadow-[0_12px_32px_rgba(27,30,46,0.14)] ring-1 ring-line">
        <button role="menuitem" onClick={() => { setMenu(false); nav("/profile"); }} className="w-full rounded-xl px-3 py-2 text-left text-sm hover:bg-mist">Profil</button>
        <button role="menuitem" onClick={logout} className="w-full rounded-xl px-3 py-2 text-left text-sm hover:bg-mist">Changer de compte</button></div>}
    </div>
  );

  return (
    <div className={cn("min-h-screen", !customer && "md:flex")}>
      {!customer && (
        <aside className="sticky top-0 hidden h-screen w-[232px] shrink-0 flex-col border-r border-line bg-white p-4 md:flex">
          <div className="px-2 pb-8 pt-2"><Logo /></div>
          <nav className="flex flex-col gap-1">{staff.map(([to, l, n]) => <NavLink key={to} to={to} className={sideLink}>{l}{!!n && <span className="text-xs text-mut">{n}</span>}</NavLink>)}</nav>
          <button onClick={() => nav("/profile")} className="mt-auto flex items-center gap-3 border-t border-line px-1 pt-4 text-left"><Avatar name={me.name} size={36} /><span><span className="block text-sm font-semibold">{me.name}</span><span className="block text-xs text-mut">{me.role === "ANALYST" ? "Analyste fraude" : "Administrateur"}</span></span></button>
          <Btn v="t" className="mt-2 self-start !px-1 text-xs" onClick={logout}>Changer de compte</Btn>
        </aside>
      )}
      <div className="min-w-0 flex-1">
        {customer ? (
          <header className="sticky top-0 z-20 border-b border-line bg-ivory/80 backdrop-blur">
            <div className="mx-auto flex max-w-[1120px] items-center gap-8 px-6">
              <Logo />
              <nav className="mx-auto flex gap-6"><NavLink to="/" end className={topLink}>Accueil</NavLink><NavLink to="/tx" className={topLink}>Transactions</NavLink><NavLink to="/requests" className={topLink}>Demandes{pend.length > 0 && <span className="ml-1.5 text-xs text-mut">{pend.length}</span>}</NavLink></nav>
              <div className="flex items-center gap-2">
                {pop && off === String(pop.id) && <button onClick={() => setOff(null)} className="mr-2 text-xs font-semibold text-plum hover:underline">Demande en attente, {clock(pop.exp - now, false)}</button>}
                <Btn onClick={() => nav("/transfer")} className="!rounded-xl !py-2">Envoyer de l’argent</Btn>{bell}{account}
              </div>
            </div>
          </header>
        ) : (
          <header className="flex h-14 items-center justify-between border-b border-line bg-white px-6 md:px-8"><nav className="flex gap-1 md:hidden">{staff.map(([to, l]) => <NavLink key={to} to={to} className={sideLink}>{l}</NavLink>)}</nav><div className="ml-auto flex items-center gap-4"><Chip k={s.mlDown ? "REJECTED" : "COMPLETED"} text={s.mlDown ? "ML dégradé" : "ML opérationnel"} />{bell}{account}</div></header>
        )}
        <main className={cn("p-6 md:p-10", customer ? "mx-auto max-w-[1120px]" : "max-w-[1440px]")}><Outlet /></main>
        {customer && <Footer />}
      </div>
      {s.toast && <div role="status" className="fixed bottom-6 left-6 z-[60] max-w-sm rounded-2xl bg-ink px-5 py-3.5 text-sm text-white shadow-xl">{s.toast}</div>}
      <Dialog open={!!pop && off !== String(pop?.id)} title="Demande de paiement"
        actions={pop && <><Btn v="t" className="mr-auto" onClick={() => setOff(String(pop.id))}>Pas maintenant</Btn><Btn v="o" onClick={() => d({ t: "REQ_DECLINE", id: pop.id })}>Refuser</Btn><Btn onClick={() => d({ t: "REQ_ACCEPT", id: pop.id })}>Accepter</Btn></>}>
        {pop && <div><div className="flex items-center gap-3"><Avatar name={s.users[pop.from].masked} /><div><p className="font-semibold text-ink">{s.users[pop.from].masked}</p><p className="text-sm">« {pop.note} »</p></div></div>
          <p className="my-5 font-display text-[40px] font-bold leading-none tracking-[-0.02em] text-ink">{money(pop.amt)} <span className="text-base font-normal text-mut">MAD</span></p>
          <p>Expire dans <b className={cn("font-semibold", pop.exp - now < 20000 ? "text-warn" : "text-ink")}>{clock(pop.exp - now, false)}</b></p>
          <div className="mt-3 h-1 rounded-full bg-line"><div className={cn("h-1 rounded-full", pop.exp - now < 20000 ? "bg-warn" : "bg-mut")} style={{ width: `${Math.max(0, ((pop.exp - now) / 120000) * 100)}%` }} /></div></div>}
      </Dialog>
    </div>
  );
}
