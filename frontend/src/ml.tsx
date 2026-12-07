import { useMemo, useState } from "react";
import { Bar, BarChart, CartesianGrid, Legend, ResponsiveContainer, Scatter, ScatterChart, Tooltip, XAxis, YAxis, ZAxis } from "recharts";
import { Card, Donut, GRow, Group, PageHead, Tabs, label } from "./ui";
import { useStore } from "./store";

// Points d'embeddings fictifs (le vrai JSON est précalculé par ML Training, GET /risk/viz/{method}).
function points(method: string) {
  let x = method.length * 7919;
  const rnd = () => ((x = (x * 16807) % 2147483647) / 2147483647);
  const g = () => rnd() + rnd() + rnd() - 1.5;
  const pts = [] as any[];
  for (let i = 0; i < 280; i++) pts.push({ x: g() * 3, y: g() * 3, k: "legit" });
  for (let i = 0; i < 40; i++) pts.push({ x: 2.2 + g(), y: 1.8 + g(), k: "fraud" });
  for (let i = 0; i < 14; i++) pts.push({ x: 1.2 + g() * 1.4, y: 1 + g() * 1.4, k: "error" });
  return pts;
}
const MONTHS = [["Juin", 120, 8, 3], ["Juil.", 140, 10, 4], ["Août", 132, 7, 5], ["Sept.", 160, 12, 4], ["Oct.", 175, 11, 6], ["Nov.", 150, 9, 3]].map(([m, ok, rev, rej]) => ({ m, Approuvés: ok, "En revue": rev, Refusés: rej }));

export function ML() {
  const { s } = useStore();
  const [tab, setTab] = useState("live");
  const [m, setM] = useState("umap");
  const pts = useMemo(() => points(m), [m]);
  const by = (k: string) => pts.filter((p) => p.k === k);
  const data = ["COMPLETED", "PENDING_REVIEW", "REJECTED"].map((k) => ({ name: label(k), value: s.txs.filter((t) => t.status === k).length }));
  const rate = Math.round((s.cases.length / s.txs.length) * 100);
  const count = (w: string) => s.cases.filter((c) => c.why === w).length;
  return (
    <>
      <PageHead title="Analyses ML" sub="Données par défaut. Les vraies viennent de ML Training." />
      <Card><Tabs v={tab} on={setTab} items={[["live", "Décisions en direct"], ["emb", "Embeddings"], ["model", "Modèle"]]} />
      {tab === "live" && <div className="space-y-10">
        <p className="text-[15px]">{rate} % des transferts sont partis en revue. {count("SERVICE_DEGRADED")} ont été traités en mode dégradé.</p>
        <Donut data={data} center={String(s.txs.length)} sub="transferts" />
        <div><h2 className="mb-3 text-[17px]">Décisions par mois</h2><div className="h-56"><ResponsiveContainer><BarChart data={MONTHS}><CartesianGrid vertical={false} stroke="#E4E6EC" /><XAxis dataKey="m" tickLine={false} axisLine={false} tick={{ fill: "#4A5058", fontSize: 12 }} /><YAxis hide /><Tooltip /><Legend /><Bar dataKey="Approuvés" stackId="a" fill="#5A4FB0" /><Bar dataKey="En revue" stackId="a" fill="#9A92D6" /><Bar dataKey="Refusés" stackId="a" fill="#CFC8EE" /></BarChart></ResponsiveContainer></div></div>
        <div><h2 className="mb-3 text-[17px]">Motifs de revue</h2><Group className="max-w-md"><GRow k="Modèle incertain">{count("MODEL_UNCERTAIN")}</GRow><GRow k="Montant élevé">{count("AMOUNT_HIGH")}</GRow><GRow k="Scoring indisponible">{count("SERVICE_DEGRADED")}</GRow></Group></div>
      </div>}
      {tab === "emb" && <div>
        <div className="mb-3 flex gap-4">{["pca", "tsne", "umap"].map((k) => <button key={k} onClick={() => setM(k)} className={`border-b-2 pb-1 text-sm font-medium ${m === k ? "border-plum text-plum" : "border-transparent text-ink2"}`}>{k === "tsne" ? "t-SNE" : k.toUpperCase()}</button>)}</div>
        <p className="mb-3 text-[15px]">334 points. 40 fraudes. 14 erreurs du modèle.</p>
        <div className="h-[420px]"><ResponsiveContainer><ScatterChart><CartesianGrid stroke="#E4E6EC" /><XAxis type="number" dataKey="x" hide /><YAxis type="number" dataKey="y" hide /><ZAxis range={[28, 28]} /><Tooltip cursor={false} />
          <Scatter name="Légitime" data={by("legit")} fill="#A7ADBE" fillOpacity={0.45} /><Scatter name="Fraude" data={by("fraud")} fill="#B5424B" shape="diamond" /><Scatter name="Erreurs du modèle" data={by("error")} fill="#1B1E2E" shape="triangle" /></ScatterChart></ResponsiveContainer></div>
        <p className="text-xs text-mut">Gris : légitime. Losange rouge : fraude. Triangle noir : erreur du modèle.</p></div>}
      {tab === "model" && <Group className="max-w-xl"><GRow k="Nom du modèle">fraud-xgb</GRow><GRow k="Version">7 (Production)</GRow><GRow k="Méthode d’incertitude">split_conformal</GRow><GRow k="Niveau de confiance">0,95</GRow></Group>}
      </Card>
    </>
  );
}
