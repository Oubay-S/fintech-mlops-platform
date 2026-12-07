// Service client (port 8082) : profil, recherche de destinataire, agents, administration des comptes.
import { api, ApiError } from "./client";

export type Profile = { userId: string; displayName: string; email: string; username: string; phone: string; kycStatus: "PENDING" | "VERIFIED" | "REJECTED"; accountStatus: "ACTIVE" | "BLOCKED" | "SUSPENDED"; accountKind: string; createdAt: string; updatedAt: string };
export type Agent = { userId: string; displayName: string; username: string; phone: string };
// Réponse paginée de Spring (et non l'enveloppe { items, totalItems } du document de conception).
export type Page<T> = { content: T[]; totalElements: number; totalPages: number; number: number };

export const getMyProfile = () => api<Profile>("/customers/me");
export const updateMyName = (displayName: string) => api<Profile>("/customers/me", { method: "PUT", body: { displayName } });
export const lookupReceiver = (identifier: string) => api<{ receiverId: string; maskedName: string }>("/customers/lookup", { method: "POST", body: { identifier } });
export const listAgents = () => api<Agent[]>("/customers/agents");
export const listCustomers = (o: { search?: string; size?: number } = {}) => api<Page<Profile>>("/customers?" + new URLSearchParams({ size: String(o.size ?? 100), ...(o.search ? { search: o.search } : {}) }));
export const setStatus = (id: string, status: Profile["accountStatus"], reason?: string) => api<Profile>(`/customers/${id}/status`, { method: "PATCH", body: { status, reason } });
// Création du personnel ou d'un agent (service d'authentification, rôle ADMIN).
export const createStaff = (b: { email: string; username: string; phone: string; password: string; role: "ANALYST" | "ADMIN" | "AGENT"; displayName: string }) => api("/admin/users", { method: "POST", body: { ...b, accountKind: "PERSONAL" } });

/** Juste après l'inscription, le profil peut renvoyer 404 quelques secondes (création par événement) : on réessaie. */
export async function getMyProfileRetry(tries = 15): Promise<Profile> {
  for (let i = 0; ; i++) {
    try { return await getMyProfile(); }
    catch (e) { if (e instanceof ApiError && e.status === 404 && i < tries) { await new Promise((r) => setTimeout(r, 2000)); continue; } throw e; }
  }
}
