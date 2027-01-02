// Client HTTP : jeton d'accès en mémoire uniquement, refresh silencieux, erreurs RFC 7807.
const BASE = (import.meta as any).env?.VITE_API_BASE || "/api/v1";

let token: string | null = null;
let refreshing: Promise<boolean> | null = null;
let who: { username?: string } = {};
export const getWho = () => who;
export const getToken = () => token;
export const setToken = (t: string | null) => { token = t; };

export class ApiError extends Error {
  constructor(public status: number, public code: string, message: string, public correlationId?: string, public errors: { field: string; message: string }[] = []) { super(message); }
}

const uuid = () => (crypto as any).randomUUID?.() ?? String(Date.now()) + Math.random();
/** Clé d'idempotence : une par soumission de formulaire, réutilisée en cas de nouvel essai. */
export const newIdempotencyKey = uuid;

const raw = (path: string, init: { method?: string; body?: unknown; idem?: string } = {}) =>
  fetch(BASE + path, {
    method: init.method || "GET",
    credentials: "include", // cookie httpOnly du refresh token
    headers: {
      ...(init.body !== undefined ? { "Content-Type": "application/json" } : {}),
      ...(token ? { Authorization: "Bearer " + token } : {}),
      ...(init.idem ? { "Idempotency-Key": init.idem } : {}),
    },
    body: init.body !== undefined ? JSON.stringify(init.body) : undefined,
  });

/** Lit le jeton dans la réponse (le nom exact du champ est à confirmer avec le backend). */
const pickToken = (d: any): string | null => d?.accessToken ?? d?.access_token ?? d?.token ?? null;

export function refresh(): Promise<boolean> {
  if (!refreshing) {
    refreshing = raw("/auth/refresh", { method: "POST" })
      .then(async (r) => { if (!r.ok) return false; const j = await r.json().catch(() => ({})); token = pickToken(j); who = { username: j?.username }; return !!token; })
      .catch(() => false)
      .finally(() => { refreshing = null; });
  }
  return refreshing;
}

export async function api<T = any>(path: string, init: { method?: string; body?: unknown; idem?: string } = {}): Promise<T> {
  let res = await raw(path, init);
  if (res.status === 401 && !path.startsWith("/auth/")) { if (await refresh()) res = await raw(path, init); }
  const cid = res.headers.get("X-Correlation-Id") || undefined;
  if (!res.ok) {
    const p: any = await res.json().catch(() => ({}));
    throw new ApiError(res.status, p.code || "ERROR", p.detail || p.title || "Erreur inattendue.", p.correlationId || cid, p.errors || []);
  }
  return (res.status === 204 ? undefined : await res.json().catch(() => undefined)) as T;
}

export const loginRequest = async (identifier: string, password: string) => {
  const d = await api("/auth/login", { method: "POST", body: { identifier, password } });
  token = pickToken(d);
  who = { username: d?.username };
  return d;
};
// accountKind est obligatoire côté backend (colonne non nulle). Valeurs vues dans AccountKind.java : PERSONAL, MERCHANT.
export const registerRequest = (b: { displayName: string; email: string; username: string; phone: string; password: string }) => api("/auth/register", { method: "POST", body: { ...b, accountKind: "PERSONAL" } });
export const logoutRequest = async () => { try { await api("/auth/logout", { method: "POST" }); } finally { token = null; } };

export type Role = "CUSTOMER" | "ANALYST" | "ADMIN";
export function roleFromToken(t: string | null): { id: string; role: Role } | null {
  if (!t) return null;
  try {
    const p = JSON.parse(atob(t.split(".")[1].replace(/-/g, "+").replace(/_/g, "/")));
    const roles: string[] = (Array.isArray(p.roles) ? p.roles : [p.roles || p.role]).filter(Boolean).map((r: string) => r.replace(/^ROLE_/, ""));
    const role = (["ADMIN", "ANALYST", "CUSTOMER"] as Role[]).find((r) => roles.includes(r));
    return role ? { id: String(p.sub), role } : null;
  } catch { return null; }
}

const MSG: Record<string, string> = {
  INVALID_CREDENTIALS: "Identifiant ou mot de passe incorrect.",
  ACCOUNT_LOCKED: "Trop de tentatives échouées. Réessayez dans quelques minutes.",
  RATE_LIMITED: "Trop de requêtes. Patientez un instant puis réessayez.",
  ACCOUNT_RESTRICTED: "Ce compte est restreint.",
  VALIDATION_FAILED: "Certaines informations sont invalides.",
  EMAIL_ALREADY_EXISTS: "Cet e-mail est déjà utilisé.",
  USERNAME_TAKEN: "Ce nom d’utilisateur est déjà pris.",
  PHONE_ALREADY_EXISTS: "Ce numéro de téléphone est déjà utilisé.",
  UNAUTHORIZED: "Session expirée ou compte désactivé.",
  RECEIVER_NOT_FOUND: "Aucun compte ne correspond à cet e-mail, nom d’utilisateur ou téléphone.",
  NOT_FOUND: "Introuvable.",
  FORBIDDEN: "Accès refusé.",
  UNAUTHENTICATED: "Connexion requise.",
};
export const errorText = (e: any) => (e?.message === "NO_UI" ? "Ce compte n’a pas d’interface web (agent de retrait)." : e instanceof ApiError ? MSG[e.code] || (e.status === 0 ? "Serveur injoignable." : e.message) : "Serveur injoignable. Vérifiez que la passerelle tourne sur le port 8080.");
