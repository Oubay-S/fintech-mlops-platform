import { createContext, ReactNode, useContext, useEffect, useState } from "react";
import { getToken, getWho, loginRequest, logoutRequest, refresh, Role, roleFromToken } from "./api/client";

export const MODE: "demo" | "api" = (import.meta as any).env?.VITE_AUTH_MODE === "api" ? "api" : "demo";
type U = { id: string; role: Role; username?: string } | null;
const Ctx = createContext<{ mode: "demo" | "api"; user: U; ready: boolean; login: (i: string, p: string) => Promise<void>; logout: () => Promise<void> }>(null as any);

export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<U>(null);
  const [ready, setReady] = useState(MODE === "demo");
  // Au chargement : refresh silencieux avant d'afficher quoi que ce soit (pas de flash de l'écran de connexion).
  useEffect(() => { if (MODE === "api") refresh().then((ok) => { if (ok) { const u = roleFromToken(getToken()); setUser(u && { ...u, username: getWho().username }); } setReady(true); }); }, []);
  const login = async (i: string, p: string) => { await loginRequest(i, p); const u = roleFromToken(getToken()); if (!u) throw new Error("NO_UI"); setUser({ ...u, username: getWho().username }); };
  const logout = async () => { if (MODE === "api") await logoutRequest().catch(() => {}); setUser(null); };
  return <Ctx.Provider value={{ mode: MODE, user, ready, login, logout }}>{children}</Ctx.Provider>;
}
export const useAuth = () => useContext(Ctx);
