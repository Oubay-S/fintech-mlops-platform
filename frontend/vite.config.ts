import { defineConfig, loadEnv } from "vite";
import react from "@vitejs/plugin-react";

// Le navigateur appelle /api/... sur localhost:3000. Vite renvoie vers le bon service et retire /api (et /v1).
//  - Avec la passerelle : mettre VITE_GATEWAY=http://localhost:8080 (tout passe par elle).
//  - Sans passerelle : chaque préfixe va directement à son service (auth 8081, customer 8082).
//  - Si le backend expose réellement /api/v1/..., mettre VITE_STRIP_PREFIX=false.
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), "");
  const rewrite = env.VITE_STRIP_PREFIX === "false" ? {} : { rewrite: (p: string) => p.replace(/^\/api(\/v1)?/, "") };
  const to = (target: string) => ({ target, changeOrigin: true, ...rewrite });
  const auth = env.VITE_AUTH_URL || "http://localhost:8081";
  const customer = env.VITE_CUSTOMER_URL || "http://localhost:8082";
  const proxy = env.VITE_GATEWAY
    ? { "/api": to(env.VITE_GATEWAY) }
    : { "/api/auth": to(auth), "/api/admin/users": to(auth), "/api/customers": to(customer) };
  return { plugins: [react()], server: { port: 3000, proxy } };
});
