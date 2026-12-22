// État global + règles métier du document de conception (sections 11.2 à 11.8).
// Toutes les données ci-dessous sont des données par défaut fictives.
import { createContext, useContext, useReducer, ReactNode } from "react";

export type Role = "CUSTOMER" | "ANALYST" | "ADMIN";
export type User = { id: string; name: string; masked: string; email: string; role: Role; kind: "CUSTOMER" | "AGENT"; status: "ACTIVE" | "BLOCKED"; bal: number; held: number; kyc: string; since: string; real?: boolean };
export type Tx = { id: number; type: "TRANSFER" | "CASH_OUT"; from: string; to: string; amt: number; status: "COMPLETED" | "REJECTED" | "PENDING_REVIEW"; why: string; at: number };
export type Case = { id: number; tx: number; status: "OPEN" | "CLAIMED" | "APPROVED" | "REJECTED" | "EXPIRED"; prio: "HIGH" | "MEDIUM" | "LOW"; why: string; p: number; u: number; set: string[]; at: number; deadline: number; by?: string; note?: string };
export type Req = { id: number; from: string; to: string; amt: number; note: string; at: number; exp: number; status: "PENDING" | "DECLINED" | "CANCELLED" | "EXPIRED" | "COMPLETED" | "REJECTED" | "PROCESSING" };
export type Notif = { id: number; uid: string; text: string; at: number; read: boolean };
export type AuditEv = { id: number; at: number; actor: string; action: string; detail: string };
export type State = { me: string | null; users: Record<string, User>; txs: Tx[]; cases: Case[]; reqs: Req[]; notifs: Notif[]; audit: AuditEv[]; mlDown: boolean; toast: string; seq: number; tops: number; baseTotal: number };

const H = 3600e3, M = 60e3, now = Date.now();
const mask = (n: string) => n[0] + "*** " + (n.split(" ")[1] || "");
const mu = (id: string, name: string, role: Role, bal: number, o: Partial<User> = {}): User => ({ id, name, masked: mask(name), email: id + "@fintech.ma", role, kind: "CUSTOMER", status: "ACTIVE", bal, held: 0, kyc: "Vérifié", since: "2025-09", ...o });

function seed(): State {
  const users: Record<string, User> = {};
  [
    mu("salma", "Salma B.", "CUSTOMER", 1000000, { held: 50000 }),
    mu("youssef", "Youssef B.", "CUSTOMER", 1400000, { held: 650000 }),
    mu("karim", "Karim M.", "CUSTOMER", 85000, { held: 15000, kyc: "En attente", since: "2026-11" }),
    mu("nadia", "Nadia O.", "CUSTOMER", 230000, { held: 70000 }),
    mu("hamza", "Hamza T.", "CUSTOMER", 150000),
    mu("amine", "Agent Amine", "CUSTOMER", 0, { kind: "AGENT", masked: "Agent A." }),
    mu("rania", "Rania E.", "ANALYST", 0),
    mu("admin", "Admin Système", "ADMIN", 0),
  ].forEach((u) => (users[u.id] = u));
  const tx = (id: number, type: Tx["type"], from: string, to: string, amt: number, status: Tx["status"], why: string, h: number): Tx => ({ id, type, from, to, amt, status, why, at: now - h * H });
  const txs = [
    tx(1, "TRANSFER", "salma", "youssef", 1250.5, "COMPLETED", "", 5),
    tx(2, "TRANSFER", "salma", "karim", 50000, "PENDING_REVIEW", "MODEL_UNCERTAIN", 3),
    tx(3, "TRANSFER", "salma", "nadia", 900000, "REJECTED", "MODEL_HIGH_RISK", 48),
    tx(4, "CASH_OUT", "salma", "amine", 2000, "COMPLETED", "", 26),
    tx(5, "TRANSFER", "youssef", "karim", 650000, "PENDING_REVIEW", "AMOUNT_HIGH", 1),
    tx(6, "TRANSFER", "nadia", "karim", 30000, "PENDING_REVIEW", "MODEL_UNCERTAIN", 5),
    tx(7, "TRANSFER", "hamza", "youssef", 520000, "COMPLETED", "AMOUNT_HIGH", 30),
    tx(8, "TRANSFER", "youssef", "nadia", 700000, "REJECTED", "AMOUNT_HIGH", 50),
    tx(9, "TRANSFER", "karim", "hamza", 15000, "PENDING_REVIEW", "SERVICE_DEGRADED", 0.5),
    tx(10, "TRANSFER", "nadia", "youssef", 40000, "PENDING_REVIEW", "MODEL_UNCERTAIN", 4),
    tx(11, "TRANSFER", "hamza", "salma", 3000, "COMPLETED", "", 20),
    tx(12, "TRANSFER", "salma", "hamza", 12500, "COMPLETED", "", 72),
    tx(13, "TRANSFER", "youssef", "salma", 8000, "COMPLETED", "", 90),
  ];
  const cs = (id: number, t: number, status: Case["status"], prio: Case["prio"], why: string, p: number, u: number, set: string[], h: number, by?: string): Case => ({ id, tx: t, status, prio, why, p, u, set, at: now - h * H, deadline: now - h * H + 24 * H, by });
  const cases = [
    cs(1, 2, "OPEN", "MEDIUM", "MODEL_UNCERTAIN", 0.47, 0.81, ["legit", "fraud"], 3),
    cs(2, 5, "OPEN", "HIGH", "AMOUNT_HIGH", 0.04, 0.12, ["legit"], 1),
    cs(3, 6, "CLAIMED", "MEDIUM", "MODEL_UNCERTAIN", 0.52, 0.77, ["legit", "fraud"], 5, "rania"),
    cs(4, 7, "APPROVED", "HIGH", "AMOUNT_HIGH", 0.03, 0.1, ["legit"], 30, "rania"),
    cs(5, 8, "REJECTED", "HIGH", "AMOUNT_HIGH", 0.06, 0.15, ["legit"], 50, "rania"),
    cs(6, 9, "OPEN", "MEDIUM", "SERVICE_DEGRADED", 0, 1, [], 0.5),
    cs(7, 10, "OPEN", "MEDIUM", "MODEL_UNCERTAIN", 0.44, 0.84, ["legit", "fraud"], 4),
  ];
  const reqs: Req[] = [
    { id: 1, from: "salma", to: "hamza", amt: 200, note: "Cadeau", at: now - 70 * H, exp: now - 70 * H + 2 * M, status: "COMPLETED" },
    { id: 2, from: "youssef", to: "salma", amt: 1500, note: "Courses", at: now - 40 * H, exp: now - 40 * H + 2 * M, status: "DECLINED" },
  ];
  const notifs: Notif[] = [
    { id: 101, uid: "salma", text: "Votre transfert de 50 000,00 MAD est en vérification. Les fonds sont réservés.", at: now - 3 * H, read: false },
    { id: 102, uid: "salma", text: "Transfert de 1 250,50 MAD effectué.", at: now - 5 * H, read: false },
    { id: 103, uid: "salma", text: "Transfert de 900 000,00 MAD refusé pour des raisons de sécurité.", at: now - 48 * H, read: true },
  ];
  const audit: AuditEv[] = [
    { id: 201, at: now - 1 * H, actor: "Youssef B.", action: "TRANSFER_CREATED", detail: "650 000,00 MAD vers K*** M." },
    { id: 202, at: now - 3 * H, actor: "Salma B.", action: "TRANSFER_CREATED", detail: "50 000,00 MAD vers K*** M." },
    { id: 203, at: now - 30 * H, actor: "Rania E.", action: "CASE_DECIDED", detail: "Cas #4 APPROVE" },
  ];
  const baseTotal = Object.values(users).reduce((a, u) => a + u.bal, 0);
  return { me: null, users, txs, cases, reqs, notifs, audit, mlDown: false, toast: "", seq: 1000, tops: 0, baseTotal };
}

const money = (n: number) => n.toLocaleString("fr-FR", { minimumFractionDigits: 2, maximumFractionDigits: 2 });

function reducer(st: State, a: any): State {
  const s: State = structuredClone(st);
  s.toast = "";
  const id = () => ++s.seq;
  const who = () => (s.me ? s.users[s.me].name : "Système");
  const log = (action: string, detail: string) => s.audit.unshift({ id: id(), at: Date.now(), actor: who(), action, detail });
  const notify = (uid: string, text: string) => s.notifs.unshift({ id: id(), uid, text, at: Date.now(), read: false });

  // Politique de décision R1–R6 (section 11.7). Le « modèle » est simulé.
  const score = (from: string, to: string, amt: number) => {
    const f = s.users[from], t = s.users[to];
    if (f.status !== "ACTIVE" || t.status !== "ACTIVE") return { d: "REJECTED", why: "ACCOUNT_RESTRICTED", p: 0, u: 0, set: [] as string[] };
    if (s.mlDown) return { d: "PENDING_REVIEW", why: "SERVICE_DEGRADED", p: 0, u: 1, set: [] as string[] };
    if (amt >= 0.9 * (f.bal - f.held)) return { d: "REJECTED", why: "MODEL_HIGH_RISK", p: 0.93, u: 0.1, set: ["fraud"] };
    if (to === "karim" && amt >= 10000) return { d: "PENDING_REVIEW", why: "MODEL_UNCERTAIN", p: 0.47, u: 0.81, set: ["legit", "fraud"] };
    if (amt >= 500000) return { d: "PENDING_REVIEW", why: "AMOUNT_HIGH", p: 0.04, u: 0.12, set: ["legit"] };
    return { d: "APPROVED", why: "", p: 0.01, u: 0.06, set: ["legit"] };
  };

  const createTx = (type: Tx["type"], from: string, to: string, amt: number): Tx | string => {
    const f = s.users[from], t = s.users[to];
    if (!t || from === to) return "Destinataire invalide.";
    if (!(amt > 0)) return "Montant invalide.";
    if (amt > 10000000) return "Montant supérieur au maximum autorisé.";
    if ((type === "CASH_OUT") !== (t.kind === "AGENT")) return "Type de destinataire incompatible avec l’opération.";
    if (f.status !== "ACTIVE" || t.status !== "ACTIVE") return "Compte restreint.";
    if (amt > f.bal - f.held) return "Solde disponible insuffisant.";
    const d = score(from, to, amt);
    const tx: Tx = { id: id(), type, from, to, amt, status: "PENDING_REVIEW", why: d.why, at: Date.now() };
    f.held += amt;
    if (d.d === "APPROVED") { f.held -= amt; f.bal -= amt; t.bal += amt; tx.status = "COMPLETED"; notify(to, `Vous avez reçu ${money(amt)} MAD de ${f.masked}.`); notify(from, `Transfert de ${money(amt)} MAD effectué.`); s.toast = "Transfert effectué."; }
    else if (d.d === "REJECTED") { f.held -= amt; tx.status = "REJECTED"; notify(from, `Transfert de ${money(amt)} MAD refusé pour des raisons de sécurité.`); s.toast = "Ce transfert a été refusé pour des raisons de sécurité."; }
    else {
      s.cases.unshift({ id: id(), tx: tx.id, status: "OPEN", prio: amt >= 500000 ? "HIGH" : "MEDIUM", why: d.why, p: d.p, u: d.u, set: d.set, at: Date.now(), deadline: Date.now() + 24 * H });
      notify(from, `Votre transfert de ${money(amt)} MAD est en vérification. Les fonds sont réservés.`);
      s.toast = "Votre transfert fait l’objet d’une vérification de sécurité. Les fonds sont réservés.";
    }
    s.txs.unshift(tx);
    log("TRANSFER_CREATED", `${money(amt)} MAD vers ${t.masked} (${tx.status})`);
    return tx;
  };

  const closeCase = (c: Case, yes: boolean, status: Case["status"]) => {
    const tx = s.txs.find((t) => t.id === c.tx)!, f = s.users[tx.from], t = s.users[tx.to];
    f.held -= tx.amt;
    if (yes) { f.bal -= tx.amt; t.bal += tx.amt; tx.status = "COMPLETED"; notify(tx.from, `Transfert de ${money(tx.amt)} MAD approuvé après vérification.`); notify(tx.to, `Vous avez reçu ${money(tx.amt)} MAD de ${f.masked}.`); }
    else { tx.status = "REJECTED"; notify(tx.from, `Transfert de ${money(tx.amt)} MAD refusé après vérification. Les fonds sont libérés.`); }
    c.status = status;
    s.reqs.filter((r) => r.status === "PROCESSING" && r.amt === tx.amt && r.to === tx.from).forEach((r) => (r.status = yes ? "COMPLETED" : "REJECTED"));
  };

  switch (a.t) {
    case "LOGIN": s.me = a.id; return s;
    case "LOGOUT": s.me = null; return s;
    case "RENAME": { const u = s.users[s.me!]; u.name = a.name; if (u.kind !== "AGENT") u.masked = mask(a.name); s.toast = "Profil mis à jour."; return s; }
    case "SET_NAME": { const u = s.users[s.me!]; if (u && a.name) { u.name = a.name; if (u.kind !== "AGENT") u.masked = mask(a.name); } return s; }
    // Destinataire ou agent réel (renvoyé par le backend) : on crée un compte simulé pour que le transfert simulé fonctionne.
    case "ADD_USER": { if (!s.users[a.id]) s.users[a.id] = mu(a.id, a.name, "CUSTOMER", a.kind === "AGENT" ? 0 : 100000, { kind: a.kind === "AGENT" ? "AGENT" : "CUSTOMER", masked: a.name, real: true }); return s; }
    case "TOAST": s.toast = a.text; return s;
    case "CLEAR": return st.toast ? { ...st, toast: "" } : st;
    case "SEND": {
      const r = createTx(a.type, s.me!, a.to, a.amt);
      if (typeof r === "string") s.toast = r;
      return s;
    }
    case "REQ_CREATE": {
      if (!(a.amt > 0)) { s.toast = "Montant invalide."; return s; }
      if (s.reqs.some((r) => r.status === "PENDING" && r.from === s.me && r.to === a.to)) { s.toast = "Une demande est déjà en attente pour ce payeur."; return s; }
      s.reqs.unshift({ id: id(), from: s.me!, to: a.to, amt: a.amt, note: a.note || "", at: Date.now(), exp: Date.now() + 2 * M, status: "PENDING" });
      notify(a.to, `${s.users[s.me!].masked} vous demande ${money(a.amt)} MAD.`);
      log("PAYMENT_REQUEST_CREATED", `${money(a.amt)} MAD à ${s.users[a.to].masked}`);
      s.toast = "Demande envoyée. Elle expire dans 2 minutes.";
      return s;
    }
    case "REQ_SIM": {
      s.reqs.unshift({ id: id(), from: "hamza", to: s.me!, amt: 3500, note: "Part du loyer de novembre", at: Date.now(), exp: Date.now() + 2 * M, status: "PENDING" });
      return s;
    }
    case "REQ_ACCEPT": {
      const r = s.reqs.find((x) => x.id === a.id)!;
      if (r.exp < Date.now()) { r.status = "EXPIRED"; s.toast = "Demande expirée."; return s; }
      const res = createTx("TRANSFER", r.to, r.from, r.amt);
      if (typeof res === "string") s.toast = res;
      else r.status = res.status === "COMPLETED" ? "COMPLETED" : res.status === "REJECTED" ? "REJECTED" : "PROCESSING";
      return s;
    }
    case "REQ_DECLINE": { const r = s.reqs.find((x) => x.id === a.id)!; r.status = "DECLINED"; notify(r.from, `${s.users[r.to].masked} a refusé votre demande de ${money(r.amt)} MAD.`); return s; }
    case "REQ_CANCEL": { s.reqs.find((x) => x.id === a.id)!.status = "CANCELLED"; return s; }
    case "CLAIM": { const c = s.cases.find((x) => x.id === a.id)!; c.status = "CLAIMED"; c.by = s.me!; log("CASE_CLAIMED", `Cas #${c.id}`); return s; }
    case "RELEASE": { const c = s.cases.find((x) => x.id === a.id)!; c.status = "OPEN"; c.by = undefined; return s; }
    case "DECIDE": {
      const c = s.cases.find((x) => x.id === a.id)!;
      if ((a.why || "").trim().length < 10) { s.toast = "Le motif doit contenir au moins 10 caractères."; return s; }
      c.note = a.why.trim(); c.by = s.me!;
      closeCase(c, a.yes, a.yes ? "APPROVED" : "REJECTED");
      log("CASE_VIEWED_DECIDED", `Cas #${c.id} ${a.yes ? "APPROVE" : "REJECT"} : ${c.note}`);
      s.toast = "Décision enregistrée.";
      return s;
    }
    case "TOPUP": { if (!(a.amt > 0)) { s.toast = "Montant invalide."; return s; } s.users[a.uid].bal += a.amt; s.tops += a.amt; log("WALLET_TOPUP", `${money(a.amt)} MAD pour ${s.users[a.uid].name}`); s.toast = "Portefeuille crédité."; return s; }
    case "BLOCK": { const u = s.users[a.uid]; u.status = u.status === "ACTIVE" ? "BLOCKED" : "ACTIVE"; log("ACCOUNT_STATUS_CHANGED", `${u.name} : ${u.status}`); return s; }
    case "STAFF": { const k = a.name.toLowerCase().replace(/\W/g, "") || "staff" + id(); s.users[k] = mu(k, a.name, a.role, 0); log("USER_CREATED_BY_ADMIN", `${a.name} (${a.role})`); s.toast = "Compte créé."; return s; }
    case "READ": s.notifs.forEach((n) => n.uid === s.me && (n.read = true)); return s;
    case "ML": s.mlDown = !s.mlDown; s.toast = s.mlDown ? "ML Serving simulé en panne : tout part en revue (R2)." : "ML Serving rétabli."; return s;
    case "TICK": {
      let ch = false;
      s.reqs.forEach((r) => { if (r.status === "PENDING" && r.exp < Date.now()) { r.status = "EXPIRED"; notify(r.from, "Votre demande de paiement a expiré."); ch = true; } });
      s.cases.forEach((c) => { if ((c.status === "OPEN" || c.status === "CLAIMED") && c.deadline < Date.now()) { closeCase(c, false, "EXPIRED"); s.txs.find((t) => t.id === c.tx)!.why = "REVIEW_EXPIRED"; ch = true; } });
      return ch ? s : st;
    }
  }
  return st;
}

const Ctx = createContext<{ s: State; d: (a: any) => void }>(null as any);
export const StoreProvider = ({ children }: { children: ReactNode }) => {
  const [s, d] = useReducer(reducer, undefined as any, seed);
  return <Ctx.Provider value={{ s, d }}>{children}</Ctx.Provider>;
};
export const useStore = () => useContext(Ctx);
