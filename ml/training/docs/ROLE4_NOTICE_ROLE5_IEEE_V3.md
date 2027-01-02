# Role 4 → Role 5 (ML Serving / MLOps) — IEEE-CIS V3 Handoff Notice

**From:** Role 4 (ML Training) · **To:** Role 5 (ML Serving) — CC: Role 1, Frontend, Role 3  
**Date:** 2 January 2027  
**Status:** Informational + minimal confirmation requests. ML contract v1.0 is already approved by Role 1; Role 4 owns ML/data decisions. Role 5 owns the IEEE serving implementation, so we need implementation acknowledgement/blockers — not re-approval of the ML contract.

**References:** `IEEE_FEATURE_CONTRACT_V1.md` (v1.0) · `IEEE_V3_ML_PLAN.md` · `ROLE1_REPLY_IEEE_FEATURE_CONTRACT_V1.md` · `ROLE4_REPLY_IEEE_FEATURE_CONTRACT_V1.md`

---

## 1. Decisions already made — no approval needed, just implement/flag blockers

| Area | Decision |
|---|---|
| Serving | Separate FastAPI deployment **`ieee-cis-serving:8001`**; PaySim `ml-serving:8000` untouched. |
| Model / experiment | `ieee-cis-fraud-detector` / `ieee-cis-fraud-benchmark`; data source tag `ieee-cis`; dataset `ieee_cis_v1`, feature list `ieee-v1`. |
| Release | Tag `model-ieee-v1.0.0`; asset `ieee-cis-fraud-detector-v1.0.0.zip` + `.sha256`; `fetch_model --model-family ieee` (PaySim default unchanged). |
| `/predict` response | Reuse nested PaySim-compatible `MlPredictResponse` shape; `request_id` echoed; no second Risk DTO. |
| Feature request | V3 approved contract: `amount`, `product_code`, nullable `billing_email_domain`, `event_time`, nullable `billing_country`, `device_type`, optional `card_network`, `card_type`, `billing_region`, `device_info`, 6-base `buyer_history`; derived math (`amount_vs_buyer_mean`, `log_amount`, `hour_of_day`, `email_domain_frequency`) computed inside `ml/ieee/preprocessing.py`. |
| Nullability | All optional fields/history nullable/absent-safe; **never 422 for null/unknown optional fields**; cold-start supported. |
| Conformal / policy | Mondrian split conformal; **E4 review ≤ 10%** approved by Backend (no R5; separate from PaySim ≤5%); final confidence after sweep. |
| Explanations | Optional top-k signed XGBoost `pred_contribs` (analyst-only), same `{feature, contribution}` shape. |
| `/model-info` | Same payload shape as PaySim `ModelInfoResponse` with IEEE values. |
| `/viz/{method}` | Same `EmbeddingVizResponse` shape; 5,000 points/method under `ml/visualization/data/ieee/`; use **`product_code`** (`W/C/R/H/S`) for IEEE `type`/color (Role 1 suggestion; Frontend/Role 5 confirm enum handling). |
| Package | Role 4 delivers `ml/training/package_ieee/` (model joblib, IEEE `uncertainty_config.json`, metrics, model card, feature list, parity cases, MANIFEST), plus `ml/ieee/artifact_contract.py` for shared config/feature-signature logic. |

## 2. Small list needing Role 5 confirmation / implementation

1. **Serving implementation feasibility + timeline:** can Role 5 deliver the separate `ml/serving_ieee/` on `:8001` (with `/predict`, `/model-info`, `/viz/{method}`, health, metrics, auth, null-safe IEEE schema, IEEE config/model load from MLflow, `pred_contribs` explanations) before the P6/P7 window ? Flag any blocker now.
2. **`/viz` `product_code` enum handling:** existing PaySim `EmbeddingPoint.type` is the `TransactionType` enum. Please confirm with Frontend how IEEE values `W/C/R/H/S` are typed/displayed (new schema/field or enum extension); ML will export `type` = `product_code`.
3. **MLOps plumbing (Role 5-owned):**
   - `gate_thresholds_ieee.yaml` separate from PaySim thresholds (ML proposes realistic IEEE thresholds; E4 ≤10%; confirm values in P6);
   - `fetch_model --model-family ieee` (default PaySim unchanged);
   - MLflow seeding/promotion for `ieee-cis-fraud-detector` with `data_source=ieee-cis`;
   - Compose/K8s `ieee-cis-serving` service + seed job (with Role 3);
   - review/uncertainty alerts scoped per `model_family`.
4. **IEEE config contract:** ack that Role 5 will import `ml/ieee/artifact_contract.py` rather than reuse PaySim's PaySim-specific `UncertaintyConfig` validation; Role 4 will freeze the exact IEEE config keys in the package before P6.
5. **Parity handoff:** Role 4 provides 6–10 parity cases; Role 5 runs parity in the IEEE serving container at P6 and confirms `max |Δ| = 0.0`. No pre-approval needed before then.

## 3. No confirmation needed — informational only

- Feature semantics/history filter (`all prior ECOM_PAYMENT decisions`, current excluded), non-US mapping (`MA` → `MISSING`/null v1, not `OTHER`), cold-start/low-history slices, model card, benchmark/statistics reports, and release bundle contents.
- PaySim serving/release remains frozen; no changes to `ml-serving :8000` or `fraud-detector`.

