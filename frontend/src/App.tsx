import { Navigate, Route, Routes } from "react-router-dom";
import { useEffect } from "react";
import { useStore } from "./store";
import { useAuth } from "./auth";
import Layout from "./Layout";
import Login from "./Login";
import { Profile } from "./profile";
import { ClientDash, Transfer, Requests, TxPage, Notifs } from "./client";
import { Queue, CaseDetail } from "./analyst";
import { Users, Audit, System } from "./admin";
import { ML } from "./ml";

export default function App() {
  const { s, d } = useStore();
  const { mode, user, ready } = useAuth();
  // Mode api : l'identité vient de la vraie connexion ; les données restent simulées tant que les autres services ne sont pas branchés.
  useEffect(() => {
    if (mode !== "api") return;
    if (user && !s.me) { d({ t: "LOGIN", id: user.role === "CUSTOMER" ? "salma" : user.role === "ANALYST" ? "rania" : "admin" }); if (user.username) d({ t: "SET_NAME", name: user.username }); }
    if (!user && s.me) d({ t: "LOGOUT" });
  }, [user, s.me]);
  if (mode === "api" && !ready) return <div className="min-h-screen bg-ivory" />;
  if (!s.me) return <Login />;
  const role = s.users[s.me].role;
  return (
    <Routes>
      <Route element={<Layout />}>
        <Route index element={role === "CUSTOMER" ? <ClientDash /> : <Navigate to={role === "ANALYST" ? "/queue" : "/users"} replace />} />
        {role === "CUSTOMER" && <>
          <Route path="transfer" element={<Transfer />} /><Route path="requests" element={<Requests />} />
          <Route path="tx" element={<TxPage />} /><Route path="notifs" element={<Notifs />} />
        </>}
        {role !== "CUSTOMER" && <><Route path="queue" element={<Queue />} /><Route path="queue/:id" element={<CaseDetail />} /><Route path="ml" element={<ML />} /></>}
        {role === "ADMIN" && <><Route path="users" element={<Users />} /><Route path="audit" element={<Audit />} /><Route path="system" element={<System />} /></>}
        <Route path="profile" element={<Profile />} />
        <Route path="*" element={<Navigate to="/" />} />
      </Route>
    </Routes>
  );
}
