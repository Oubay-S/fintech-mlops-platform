# Team Decisions — Role 4 Final Status (V2.3)

**Date:** 1 January 2027 · **Owner:** ML Training (Role 4)
**Status:** All Role 4 decisions are resolved or documented. Full-drain
current decision: **option 1** — keep R3 reject for whole-balance drains and
document the limitation; the legitimate-user UX is deferred.

## 1. Final decision register

| Topic | Final state | Evidence / owner |
|---|---|---|
| **R5 policy** | **Near-drain ratio ≥ 0.95** (`BALANCE_RATIO_HIGH`), validated on the app-valid test split. 0.80 gave 15.6% review (3× the 5% target); 0.95 gives 4.399% with all 1,634 frauds caught. | `conformal_decision_report.md`; backend default updated in `services/risk-service/src/main/resources/application.yml`; V2.3/conventions updated |
| **Full-drain policy** | **Option 1:** keep R3 reject for a whole-balance drain and document the limitation; R5 covers 95–99% of balance at 0.95. Legitimate-user UX deferred to a future product iteration. | V2.3 §11.7; team decision 1 Jan 2027 |
| **Amount serialization** | JSON **numbers** with at most 2 decimals (BigDecimal in Java; no float). V2.3 §11.1 resolved the earlier string/number conflict. | V2.3 §11.1, conventions §4 |
| **Request ID** | Nested `request_id` in request and response, echoed unchanged. | V2.3 §17.1/§17.2, conventions §4, OpenAPI |
| **`/predict` shape** | Nested `schema_version`, `request_id`, `features{}` → nested `action`, `uncertainty{}`, `model{}`, `explanations[]`, `inference_ms`. | V2.3 §17, conventions §4, `docs/api/ml-predict-openapi.yaml` |
| **Model name** | `fraud-detector`. | V2.3 §17.2, OpenAPI, registry |
| **`CASH_OUT` / types** | `TRANSFER` + `CASH_OUT` are core MUST; ML Serving accepts all five PaySim types; the served model uses **14 features** (5 one-hot categories). | V2.3 §17.1; conventions §3/§4 |
| **Scale** | Initial balance **1,000,000**; max transfer **10,000,000**; no rescale. | V2.3 §11.2; conventions §3 |
| **Uncertainty score** | Normalized binary entropy; empty-set floor **0.85**; action threshold **0.50**. Role 5 owns the API definition; Role 4 owns calibration/q-hats. | `docs/mlflow-artifact-contract.md`; package fixture |
| **Reason codes / alerts** | `MODEL_UNCERTAIN` for R4; `BALANCE_RATIO_HIGH` for R5; `MODEL_HIGH_RISK` for R3; alert only on `MODEL_UNCERTAIN`. | conventions §5/§6 |
| **MLflow ownership** | Role 3 hosts the MLflow server (Postgres + S3); Role 5 owns model registration/loading and the FastAPI service; Role 4 supplies/validates the artifact. Training logs `@candidate`; `validate_gate.py` + `promote_model.py` promote `@staging` → `@production`. | `docs/mlops-serving-runbook.md` |
| **Viz** | 5,000 points per method (`pca`, `tsne`, `umap`) matching V2.3; serving downsamples to its 2,000-point default. | `ml/visualization/data/` |
| **Feature contract** | v1.2 frozen (29 Oct); V2.3 companion; no feature change. | `feature_list_v1.md` |
| **Model release** | `model-v1.0.0` and **`model-v1.1.0`** (V2.3 R5-aligned, latest) published; `fetch_model` resolves v1.1.0. | https://github.com/Oubay-S/fintech-mlops-platform/releases/tag/model-v1.1.0 |
| **Feature freeze** | 20 Dec 2026; contract frozen since v1.2. | team |

## 2. R5 validation (V2.3 §24.2)

| Ratio | Total review | MODEL_UNCERTAIN | BALANCE_RATIO_HIGH | Missed frauds |
|---:|---:|---:|---:|---:|
| 0.80 (previous default) | 15.574% | 0.935% | 14.638% | 0 |
| 0.90 | 8.076% | 0.935% | 7.141% | 0 |
| 0.94 | 5.128% | 0.935% | 4.193% | 0 |
| **0.95 (chosen)** | **4.399%** | **0.935%** | **3.464%** | **0** |
| 0.96 | 3.700% | 0.935% | 2.765% | 0 |
| 0.99 | 1.570% | 0.935% | 0.635% | 0 |

Test split: 56,352 rows / 1,634 frauds, app-valid, serving-consistent.
R5 caught **zero frauds** (all frauds were R3/R4); it is rule-driven queue
shaping. 0.95 is the highest ratio that keeps total review under the 5% target
with margin.

## 3. Still open

1. **Feature freeze:** v1.2 frozen 29 Oct; team freeze 20 Dec (V2.3 dates updated).
2. **Uncertainty-score ownership wording** in V2.3 (ML Serving owns the
   definition) vs `mlflow-artifact-contract.md` (Role 4 owns calibration,
   Role 5 serializes). The implemented formula is documented and agreed in
   practice; update the wording at the next conception edit.
3. **Load-test K8s/gateway re-run:** first local-compose run found ML Serving
   single-worker saturation (83.5% degraded); rerun after Role 5 sizing and
   gateway/HPA deployment. Report: `docs/load-test-report.md`.

No other Role 4 decision is open.
