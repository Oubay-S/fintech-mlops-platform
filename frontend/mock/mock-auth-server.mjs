// Faux backend (auth + client) pour tester le frontend sans Spring. Port 8080.
// Lancer : npm run mock-auth    puis, dans .env.local : VITE_GATEWAY=http://localhost:8080
import http from "node:http";
const b64 = (o) => Buffer.from(JSON.stringify(o)).toString("base64url");
const jwt = (sub, role) => `${b64({ alg: "none" })}.${b64({ sub, roles: [role], exp: Math.floor(Date.now() / 1000) + 900 })}.x`;
const mask = (n) => n.trim().split(/\s+/).map((w) => (w.length <= 1 ? w : w[0] + "*".repeat(w.length - 1))).join(" ");
const users = {}, profiles = {};
const add = (username, displayName, role = "CUSTOMER", kind = "PERSONAL", pw = "motdepasse123") => {
  users[username] = { pw, role };
  profiles[username] = { userId: username, displayName, email: username + "@fintech.ma", username, phone: "06" + String(Math.abs([...username].reduce((a, c) => a * 31 + c.charCodeAt(0), 7))).padEnd(8, "0").slice(0, 8), kycStatus: "PENDING", accountStatus: "ACTIVE", accountKind: kind, createdAt: new Date().toISOString(), updatedAt: new Date().toISOString() };
};
add("salma", "Salma Benali"); add("youssef", "Youssef Bakri"); add("karim", "Karim Mansouri"); add("nadia", "Nadia Ouali"); add("amine", "Agent Amine", "CUSTOMER", "AGENT");
add("rania", "Rania Elkhatib", "ANALYST"); add("admin", "Admin Système", "ADMIN");
const sessions = new Map();
http.createServer((req, res) => {
  let body = ""; req.on("data", (c) => (body += c));
  req.on("end", () => {
    const send = (st, o, h = {}) => { res.writeHead(st, { "Content-Type": "application/json", ...h }); res.end(o === null ? "" : JSON.stringify(o)); };
    const err = (st, code, detail, errors) => send(st, { code, detail, status: st, errors });
    const j = body ? JSON.parse(body) : {};
    const u = new URL(req.url, "http://x"); const path = u.pathname.replace(/^\/api(\/v1)?/, ""); const m = req.method;
    const sid = /refresh_token=([^;]+)/.exec(req.headers.cookie || "")?.[1];
    let me = null;
    try { const t = (req.headers.authorization || "").slice(7); if (t) { const p = JSON.parse(Buffer.from(t.split(".")[1], "base64url")); me = { id: p.sub, role: p.roles[0] }; } } catch {}
    // --- auth ---
    if (path === "/auth/register" && m === "POST") {
      if (!j.email || !j.accountKind) return err(400, "VALIDATION_FAILED", "Champs requis", [{ field: "accountKind", message: "obligatoire" }]);
      if (users[j.username]) return err(409, "USERNAME_TAKEN", "Username is already taken");
      if (Object.values(profiles).some((p) => p.email === j.email)) return err(409, "EMAIL_ALREADY_EXISTS", "Email is already registered");
      add(j.username, j.displayName || j.username, "CUSTOMER", j.accountKind, j.password); profiles[j.username].email = j.email; profiles[j.username].phone = j.phone;
      return send(201, null);
    }
    if (path === "/auth/login" && m === "POST") {
      const x = users[j.identifier]; if (!x || x.pw !== j.password) return err(401, "INVALID_CREDENTIALS", "Invalid identifier or password");
      const id = Math.random().toString(36).slice(2); sessions.set(id, j.identifier);
      return send(200, { accessToken: jwt(j.identifier, x.role), tokenType: "Bearer", expiresIn: 900, userId: j.identifier, username: j.identifier, roles: [x.role] }, { "Set-Cookie": `refresh_token=${id}; HttpOnly; Path=/; SameSite=Strict` });
    }
    if (path === "/auth/refresh" && m === "POST") { const s = sessions.get(sid); if (!s) return err(401, "UNAUTHORIZED", "Refresh token is missing"); const x = users[s]; return send(200, { accessToken: jwt(s, x.role), tokenType: "Bearer", expiresIn: 900, userId: s, username: s, roles: [x.role] }); }
    if (path === "/auth/logout" && m === "POST") { sessions.delete(sid); return send(200, null, { "Set-Cookie": "refresh_token=; Max-Age=0; Path=/" }); }
    // --- customer ---
    if (!me) return err(401, "UNAUTHENTICATED", "No token");
    if (path === "/customers/me") { if (me.role !== "CUSTOMER") return err(403, "FORBIDDEN", "Access denied"); if (m === "GET") return send(200, profiles[me.id]); if (m === "PUT") { const n = (j.displayName || "").trim(); if (n.length < 2) return err(400, "VALIDATION_FAILED", "Display name must be between 2 and 100 characters"); profiles[me.id].displayName = n; return send(200, profiles[me.id]); } }
    if (path === "/customers/lookup" && m === "POST") { const k = String(j.identifier || "").trim().toLowerCase(); const r = Object.values(profiles).find((p) => [p.email.toLowerCase(), p.username.toLowerCase(), p.phone].includes(k)); if (!r || r.userId === me.id || r.accountKind === "AGENT" || r.accountStatus !== "ACTIVE") return err(404, "RECEIVER_NOT_FOUND", "Target receiver not found"); return send(200, { receiverId: r.userId, maskedName: mask(r.displayName) }); }
    if (path === "/customers/agents") return send(200, Object.values(profiles).filter((p) => p.accountKind === "AGENT" && p.accountStatus === "ACTIVE").map((p) => ({ userId: p.userId, displayName: p.displayName, username: p.username, phone: p.phone })));
    if (path === "/customers" && m === "GET") { if (me.role !== "ADMIN") return err(403, "FORBIDDEN", "Access denied"); const s = (u.searchParams.get("search") || "").toLowerCase(); const c = Object.values(profiles).filter((p) => !s || (p.email + p.username + p.displayName).toLowerCase().includes(s)); return send(200, { content: c, totalElements: c.length, totalPages: 1, number: 0, size: 100 }); }
    const st = /^\/customers\/([^/]+)\/status$/.exec(path); if (st && m === "PATCH") { if (me.role !== "ADMIN") return err(403, "FORBIDDEN", "Access denied"); const p = profiles[st[1]]; if (!p) return err(404, "NOT_FOUND", "Customer not found"); p.accountStatus = j.status; return send(200, p); }
    if (path === "/admin/users" && m === "POST") { if (me.role !== "ADMIN") return err(403, "FORBIDDEN", "Access denied"); if (users[j.username]) return err(409, "USERNAME_TAKEN", "Username is already taken"); add(j.username, j.displayName || j.username, j.role === "AGENT" ? "CUSTOMER" : j.role, j.role === "AGENT" ? "AGENT" : "PERSONAL", j.password); return send(201, { userId: j.username, username: j.username, role: j.role }); }
    err(404, "NOT_FOUND", "Inconnu");
  });
}).listen(8080, () => console.log("Faux backend sur http://localhost:8080 (comptes : salma, rania, admin ; mot de passe : motdepasse123)"));
