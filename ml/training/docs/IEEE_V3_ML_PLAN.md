# IEEE-CIS V3 ML Plan — E-Com Checkout Fraud Model (Part 2)

**Owner:** ML Training (Role 4) · **Status:** Backend-approved contract (2 Jan 2027); Role 5 serving acknowledgement pending · **Date:** 2 January 2027
**Application boundary:** `APPLICATION_UPGRADE_PLAN_V3.md` (V3.0 Draft, 2 Jan 2027)
**Feature contract:** `IEEE_FEATURE_CONTRACT_V1.md` (v1.0 approved by Backend 2 Jan 2027)
**Decision trail:** `ROLE1_REPLY_IEEE_FEATURE_CONTRACT_V1.md` · `ROLE4_REPLY_IEEE_FEATURE_CONTRACT_V1.md`
**Historical reference only:** `archive/FEATURE_LIST_V1_IEEE.md`, `archive/DATASET_PROFILE_IEEE_vs_PAYSIM.md`, `archive/ECOMMERCE_PAYMENT_INTEGRATION_BRIEF_IEEE.md`

---

## 0. TL;DR

- Part 2 builds a **separate IEEE-CIS fraud model for V3 `ECOM_PAYMENT`**; PaySim (`TRANSFER`/`CASH_OUT`, `R1–R6`, `fraud-detector`, `ml-serving :8000`, existing releases) stays **100% untouched**.
- V3 owns the app boundary only. ML owns dataset work, features, training, calibration, package, parity fixture, viz, and the serving contract; Role 5 owns the new FastAPI deployment and MLflow registration; Role 1 owns the Risk adapter and `E1–E5`.
- The main gaps between the old archive feature list and V3's provisional payload are: **no card/payment-method fields, no billing region, no buyer-history aggregates, and `userAgentFamily` ≠ Vesta `DeviceInfo`**.
- V3 §10.3 answers — **Backend approved all 10 contract decisions on 2 Jan 2027** (contract v1.0; see §3.6 and `ROLE4_REPLY_IEEE_FEATURE_CONTRACT_V1.md`):
  1. **Feature contract:** V3-core + optional nullable enrichment (`cardNetwork`, `cardType`, `billingRegion`, `deviceInfo`) + point-in-time `buyerHistory` from `risk.decisions` (6 base aggregates; Risk does not compute ratios); per-item `itemsSummary[].productCode` is the single source (no duplicate in checkoutContext); `event_time = transfer.created_at`; `device_info_tx_count` / `region_change_flag` deferred from v1; only `risk.decisions` index addition.
  2. **Serving topology:** **separate FastAPI deployment** `ieee-cis-serving:8001` with own MLflow model `ieee-cis-fraud-detector` / own circuit breaker; PaySim `ml-serving:8000` untouched (approved).
  3. **Conformal/review target:** calibrate probabilities first, then **Mondrian split conformal**; sweep confidence (0.80/0.90/0.95/0.99). Preliminary probe shows naive 99% conformal would send ~90% to review on a weak model — target must be set from the sweep. **E4 review ≤ 10% is approved** (no R5; separate from PaySim ≤5%; alerts scoped per `model_family`); final confidence after sweep.
  4. **Explanations/model-info/viz:** reuse PaySim's nested response schema; explanations = top-k signed XGBoost `pred_contribs`; `/model-info` same shape; `/viz/{method}` same shape, 5,000 points per method in `ml/visualization/data/ieee/`; use **`product_code`** for IEEE `type`/color (pending Role 5/Frontend enum confirmation).
- Delivery timeline: **8-day sprint to the 10 Jan 2027 deadline**; P0 contract approved by Backend, Role 5 serving acknowledgement still pending; phases below.

---

## 1. Scope and guardrails

### 1.1 In scope (Role 4)

- IEEE-CIS dataset loader, Parquet cache, EDA, feature engineering (point-in-time), shared preprocessing module.
- Baseline, five-model benchmark, statistical validation (Friedman + Wilcoxon/Holm), robustness evaluations.
- Probability calibration, Mondrian split conformal, E1–E5 decision-level policy simulation (no R5).
- Model package (model, config, metrics, model card, feature list, parity fixture), MLflow candidate artifacts, parity verification with Role 5.
- 5,000-point PCA/t-SNE/UMAP exports for the IEEE model.
- GitHub release bundle (`model-ieee-v1.0.0`) and handoff documentation.

### 1.2 Out of scope (Role 4)

- V3 backend/frontend implementation (`ECOM_PAYMENT`, checkout sessions, payment gateways, UI, shop, Risk `IeeeCisMlClient`, E1–E5 Java code, migrations).
- New FastAPI serving implementation (`ml/serving_ieee/`), Docker/K8s/CI, MLflow server operation, Grafana panels.
- Any change to PaySim artifacts, `ml/serving/`, `ml/pipeline/` PaySim defaults, PaySim tests, `fraud-detector` release, V2.3 docs/behavior.

### 1.3 Zero-regression rules

- Do not modify `ml/common/{schema,preprocessing,artifact_contract}.py` in a way that changes PaySim signatures/behavior; put IEEE code in a separate package (`ml/ieee/`).
- Do not modify the PaySim model package/release or the existing `ml-serving` config; the IEEE deployment is additive.
- Existing PaySim tests must stay green; new IEEE tests are additive.
- V3 `ECOM_PAYMENT` policy `E1–E5` is authoritative; **no `R5`/`BALANCE_RATIO_HIGH`** for e-commerce.

---

## 2. What we have now (analysis, 2 Jan 2027)

### 2.1 Repo / V3 state

- V3 plan is a **draft application boundary**: backend has not implemented `ECOM_PAYMENT`, checkout sessions, gateways, or `IeeeCisMlClient` on `main` yet (grep found no `ECOM_PAYMENT`/`IeeeCis`/checkout code).
- V3 §10.2 expects an isolated IEEE client (`app.risk.ieee-cis.mode=stub|http`, `base-url` configurable) and an outbound IEEE response with `request_id`, probability, uncertainty/prediction set, model name/version, optional explanations. It explicitly leaves ML data/features/training/calibration to Role 4.
- Existing PaySim Role 4 work is complete (PR #76, model-v1.1.0 latest, V2.3 docs merged in PR #83). Current repo branch for new work should be created from updated `main`: **`feat/role4-ieee-v3`**.
- **Role 1 reply received 2 Jan 2027** (`ROLE1_REPLY_IEEE_FEATURE_CONTRACT_V1.md`): all 10 decisions approved; contract v1.0 frozen with Backend (Role 4 reply at `ROLE4_REPLY_IEEE_FEATURE_CONTRACT_V1.md`). Role 1 will update V3 in one pass (index `(sender_id, subject_type, created_at)`, per-item `productCode` + `digital` category, 4 nullable checkoutContext fields, 6-field `buyerHistory`, `event_time = transfer.created_at`, nested `MlPredictResponse`, `model_family` monitoring split, `/viz` `product_code`). Only Role 5 serving-schema acknowledgement and Frontend/Role 5 viz enum confirmation remain.

### 2.2 Data — verified on disk (2 Jan 2027)

Files at `/home/soulaymane/dev/learning/jee-ml/ieee-fraud-detection/`:
- `train_transaction.csv`: **590,540 rows × 394 cols**; **20,663 frauds = 3.499%**; no duplicate `TransactionID`; `TransactionDT` spans **182 days** (86,400 → 15,811,131 s).
- `train_identity.csv`: 144,233 rows; join coverage **23.84%** `DeviceType`, **20.09%** `DeviceInfo` (overall identity join ~24.4%).
- `test_transaction.csv` / `test_identity.csv`: labels hidden → **not used for training/evaluation**; only train files are labeled.

Measured missingness / cardinality (joined train):
- `TransactionAmt`: 0% missing; mean 135.03, median 68.77, p95 445, p99 1,104, max 31,937.39; **99.83% ≤ 2,500** (matches V3 shop range $19.99–$2,499).
- `ProductCD` 0% missing (5 values): fraud rate **C 11.69%**, S 5.90%, H 4.77%, R 3.78%, W 2.04%.
- `card4` 0.27% missing: discover 7.73%, visa 3.48%, mastercard 3.43%, amex 2.87%.
- `card6` 0.27% missing: credit 6.68%, debit 2.43%.
- `card1` 0% missing, 13,553 unique; max 14,932 rows/card; 25.4% of cards appear once.
- `addr1` 11.13% missing (332 unique); `addr2` 11.13% missing (74 unique; **87 = 520,481 rows**, 60 = 3,084, 96 = 638).
- `P_emaildomain` 15.99% missing (59 unique; gmail 228k, yahoo 101k, hotmail 45k, anonymous 37k).
- `R_emaildomain` 76.75% missing; `dist1` 59.65% missing; `dist2` 93.63% missing.
- `DeviceType` 76.16% missing (desktop 6.52% fraud, mobile 10.17%, missing 2.10%); `DeviceInfo` 79.91% missing (1,786 unique, mostly OS/device strings).
- Identity-presence correlation: fraud **7.96%** when identity present vs **2.10%** when missing — a coverage/missingness shift to handle carefully (the app will likely collect device type for most checkouts).

Temporal fraud rate by chronological quintile (182-day span, first period lower): **2.39% → 4.01% → 3.75% → 3.90% → 3.44%**. Temporal drift exists but is less extreme than PaySim; temporal holdout is still the honest primary evaluation.

### 2.3 Archive review vs V3

`archive/FEATURE_LIST_V1_IEEE.md` proposed:
- Raw: `amount`, `product_code`, `card.id/network/type`, `billing.region/country`, `purchaser_email_domain`, `recipient_email_domain`, `device.type/info`, `dist1`, `event_time`.
- Derived: hour/day, card counts (total/24h/7d), days since prev, amount vs card mean, domain count, has_device_info, device_info count, region change flag.
- Baseline smoke test (17 features, time split): ROC-AUC 0.8331, PR-AUC 0.2196, F1 0.2225; **had mild leakage** (full-data aggregates) — must be rebuilt with strict point-in-time features.

**V3's provisional payload differs** (`APPLICATION_UPGRADE_PLAN_V3.md` §10.1):

| Available in V3 | Missing vs archive | Implication |
|---|---|---|
| `amount` | card.id, card.network, card.type | `cardNetwork`/`cardType` approved as optional simulated metadata; card identity proxy uses `card1`→`senderId` history |
| `itemsSummary` (`sku`, `category`, `unitPrice`, `quantity`) | `billing.region` (`addr1`) | `itemsSummary[].productCode` approved (single source; category map); `billingRegion` approved optional; item quantity/price have no training analogue |
| `checkoutContext.billingEmailDomain` | `buyerHistory` aggregates (application must provide) | PIT history approved: Risk computes 6 base aggregates from `risk.decisions`; ML derives ratio |
| `checkoutContext.billingCountry` (ISO e.g. "MA") | `addr2` is numeric IEEE code | ML maps confirmed ISO→code; unmapped non-US (MA) → `MISSING`/null v1, not high-risk `OTHER`; never 422 |
| `checkoutContext.deviceType` | `DeviceInfo` (userAgentFamily ≠ Vesta DeviceInfo) | `device_type` usable; `deviceInfo` OS enum approved nullable; `userAgentFamily` not directly usable |
| `checkoutContext.clientTimestamp` | `dist1`, recipient email | `event_time` approved as `transfer.created_at` (clientTimestamp audit only); `dist1`/recipient email not in v1 |
| `senderId`, balances, `gatewaySlug`, `checkoutSource`, statuses | no training analogue | Keep for policy/audit only; **no R5** |

### 2.4 Preliminary feasibility probe (quick, untuned — not a benchmark)

A quick chronological 80/20 split with HistGradientBoosting and a subset of V3-compatible features (amount, ProductCD, email domain, country, device type, hour + causal card-history features) gave ROC-AUC ~0.786 / PR-AUC ~0.167; adding card4/card6/addr1/DeviceInfo gave ~0.794 / ~0.171. This is below the archive smoke baseline's 0.2196 PR-AUC (which had more raw fields and mild leakage). Calibration/conformal on that weak probe showed naive 99% conformal would send **~90%** of test rows to review (and ~65% at 95% even after isotonic), because the model is not sharp enough. **Implications:**
1. Feature engineering/tuning matters; the full benchmark must beat the archive baseline properly (no leakage).
2. Conformal operating point cannot be copied from PaySim (99%); we need calibration + confidence sweep + realistic review budget.
3. `V3-core` vs `V3+optional` ablation is important to show Backend the value of adding card/region/device/history fields.

---

## 3. Approved answers to V3 §10.3 open questions (Role 1, 2 Jan 2027)

### 3.1 Exact input feature schema

**Approved contract (v1.0):** see `IEEE_FEATURE_CONTRACT_V1.md`; Role 1 approved all 10 decisions (2 Jan 2027). Summary:
- **Required V3-core:** `amount`, `product_code` (per-item `itemsSummary[].productCode` — single source of truth; validate enum/derive; mixed cart largest line total then alphabetical), `billing_email_domain`, `event_time` (`transfer.created_at`). **Optional/nullable core:** `billing_country` (ISO sent by app; ML maps confirmed codes, unmapped non-US e.g. `MA` → `MISSING`/null for v1), `device_type`.
- **Approved optional enrichment:** nullable `card_network`, `card_type`, `billing_region`, `device_info` (constrained UI; `deviceInfo` OS enum `Windows|macOS|iOS|Android|Other|null`; simulated card metadata only).
- **Approved point-in-time `buyerHistory`:** Risk supplies 6 base aggregates (`txCount`, `txCount24h`, `txCount7d`, `daysSincePrevTx`, `meanAmount`, `hasHistory`) from `risk.decisions`, including **all prior `ECOM_PAYMENT` decisions** (`APPROVED`/`REJECTED`/`PENDING_REVIEW`/`SERVICE_DEGRADED`, excluding stub-mode rows `ml_model_name='stub'`; real NULL degraded rows stay included) with `created_at < transfer.created_at AND subject_id <> currentTransferId`; add index `(sender_id, subject_type, created_at)`. ML computes `amount_vs_buyer_mean`, `log_amount`, `hour_of_day`, `email_domain_frequency`.
- **Deferred from v1:** `device_info_tx_count`, `region_change_flag` (would need JSON scans on hot path; revisit with indexed columns + proven lift).
- **Not used:** balances, currency, gatewaySlug, checkoutSource, statuses, item SKU/name/quantity, shippingCountry, userAgentFamily, `recipient_email_domain`; masked Vesta groups excluded.
- **History proxy:** training `card1` → serving `senderId`; cold-start/low-history and non-US `MISSING` slices must be evaluated and documented; cold start handled with zero/null history.

### 3.2 Serving topology

**Separate FastAPI deployment `ieee-cis-serving:8001`** (folder `ml/serving_ieee/`, owned by Role 5):
- Own MLflow model `ieee-cis-fraud-detector`, own experiment `ieee-cis-fraud-benchmark`, own config/loader, own `VIZ_DATA_DIR` (e.g. `/app/ml/visualization/data/ieee`), own metrics and health.
- PaySim `ml-serving:8000` and its `MODEL_NAME=fraud-detector` stay untouched; no memory/worker coupling. Existing load test already showed PaySim single-worker saturation; sharing a process would risk both models.
- Risk `IeeeCisMlClient` calls `POST http://ieee-cis-serving:8001/predict` (or configured base URL) with its own circuit breaker/timeout/bulkhead; `stub` mode remains for pre-ML app testing.
- Docker Compose/K8s: add optional `ieee-cis-serving` service/deployment; do not change PaySim service.

### 3.3 Conformal / review target

- Use **Mondrian (class-conditional) split conformal** with `legit` iff `p_fraud <= q_hat_legit`, `fraud` iff `1 - p_fraud <= q_hat_fraud`; empty/both → `PENDING_REVIEW` (E4).
- **Calibrate probabilities first** (isotonic/Platt via cross-validation on the fit split), then compute q-hats on a separate held-out calibration split — weak raw scores make conformal sets huge.
- Sweep confidence levels (0.80, 0.90, 0.95, 0.99) on the temporal test split and report class-conditional coverage, avg set size, empty/both rate, E4 review %, frauds caught/missed, legit rejected.
- **Approved target: E4 review ≤ 10%** (no R5; e-commerce review queue SLA 24h; separate from PaySim ≤5%; Role 3/Role 5 review/uncertainty alerts scoped per `model_family`). Final operating point will be the highest confidence meeting the budget; if none gives meaningful coverage, present the trade-off and recommend a lower confidence/risk threshold to Backend/Product.
- `E1–E5` simulation: E1 account status (not modeled in dataset; report separately), E2 degraded (transport/5xx/timeout, not model), E3 `{fraud}` reject, E4 uncertain/empty review, E5 `{legit}` approve; **no R5**.

### 3.4 `explanations`, `/model-info`, `/viz`

- **`explanations`:** reuse `{ "feature": str, "contribution": float }`; top 5 signed XGBoost native contributions (`pred_contribs=True`, TreeSHAP, sub-ms) — optional, analyst evidence only; `null` if unavailable. (PaySim issue #61 remains Role 5's; new IEEE serving should implement this properly.)
- **`/model-info`:** same shape as PaySim `ModelInfoResponse` (`model` metadata, `conformal_config`, `metrics_summary`, `contract_features`, `derived_features`) with IEEE values; `metrics_summary` may include `expected_review_rate`, coverage, etc. Risk proxies `/risk/model-info?modelFamily=IEEE_CIS` (default `PAYSIM`).
- **`/viz/{method}`:** same `EmbeddingVizResponse` shape; 5,000 points each `pca`/`tsne`/`umap` in `ml/visualization/data/ieee/{method}.json`; serving caps at 2,000. Use **`product_code`** (`W/C/R/H/S`) for IEEE `type`/color (Role 1 suggestion accepted; Role 5/Frontend to confirm enum handling).
- **Response schema:** reuse PaySim's nested `/predict` response (`schema_version`, `request_id`, `action`, `fraud_probability`, `uncertainty{}`, `model{}`, `explanations`, `inference_ms`) so Risk's DTO/validator and analyst UI are reused; V3 §10.2's bullet fields map directly.

### 3.5 Naming / registry / release

| Item | Value |
|---|---|
| Model name | `ieee-cis-fraud-detector` |
| Experiment | `ieee-cis-fraud-benchmark` |
| Data source tag | `ieee-cis` (not `synthetic`; allowed by promotion policy) |
| Dataset version | `ieee_cis_v1` |
| Feature list version | `ieee-v1` |
| Package dir | `ml/training/package_ieee/` |
| Model artifact | `ml/data/processed/ieee/final_ieee_contract_model.joblib` (gitignored) |
| Release tag | `model-ieee-v1.0.0` |
| Release asset | `ieee-cis-fraud-detector-v1.0.0.zip` + `.sha256` |
| Release notes | `dist/RELEASE_NOTES_ieee_v1.0.0.md` |
| Viz dir | `ml/visualization/data/ieee/` |
| Gate thresholds | `ml/pipeline/gate_thresholds_ieee.yaml` (Role 5; separate from PaySim's) |

`fetch_model` must gain a family selector (`--model-family paysim|ieee`, default PaySim) so adding `model-ieee-v1.0.0` does not change PaySim's latest-resolution behavior. Role 5 owns that change; Role 4 supplies the bundle.

All naming/release conventions above were **approved by Role 1** on 2 Jan 2027.

### 3.6 Contract freeze notes (Role 1 ↔ Role 4, 2 Jan 2027)

- **Approved:** all 10 questions in contract §6; Role 1's §4 changes accepted (drop `device_info_tx_count`/`region_change_flag`; remove duplicate `checkoutContext.productCode`; `event_time = transfer.created_at`; ML owns derived math; constrained UI values; `subject_type = transfer_type = 'ECOM_PAYMENT'`; `model_family = 'IEEE_CIS'`; alerts scoped per family).
- **History filter:** include all prior `ECOM_PAYMENT` decisions for `senderId` (`APPROVED`, `REJECTED`, `PENDING_REVIEW`, `SERVICE_DEGRADED`), excluding current transfer and requiring `created_at < transfer.created_at`.
- **Low-history/cold-start:** required evaluation slices (`hasHistory=0`, 1, 2–5, 6–20, 21+); report calibration, recall, false rejection, E4 review; include cold-start parity case; document `card1`→`senderId` proxy in model card.
- **Non-US country/region:** backend sends ISO; ML maps only confirmed codes; unmapped non-US (e.g. `MA`) → `MISSING`/null for v1 rather than high-risk `OTHER` (EDA: US 2.40%, MISSING 11.78%, OTHER all non-US 10.22%, rare tail 12.20%); EDA reports per-bucket behavior and may drop country/region from served features if unstable. API never returns 422 for unknown/null.
- **Nullability:** all optional fields and `buyerHistory` are nullable/absent-safe; unrecognized non-null values normalize to unknown/other/null; only malformed required fields yield 422.
- **Backend V3 update (single pass):** index `idx_decisions_sender_subject_created`, per-item `productCode` validation + `digital`/`gift-cards` category, 4 nullable checkoutContext fields, 6-field `buyerHistory`, `event_time = transfer.created_at`, nested `MlPredictResponse`, `model_family='IEEE_CIS'` monitoring split, `/viz` `product_code` note.
- **Still pending:** Role 5 serving-schema acknowledgement (`:8001`, nested response, IEEE `model-info`/`viz`, `fetch_model --model-family ieee`, `gate_thresholds_ieee.yaml`) and Frontend/Role 5 confirmation of `product_code` viz enum.

---

## 4. Data plan

1. **Loader/cache:** read only train transaction + identity files; keep raw CSVs untouched; write Parquet cache under `ml/data/ieee/` (gitignored), e.g. `train_transaction.parquet`, `train_identity.parquet` or one joined cache. Verify shape, dtypes, duplicate IDs, fraud count, join coverage. `test_*` files not used (labels hidden).
2. **EDA script/report (`ml/training/docs/ieee_eda_report.md` + summary JSON + figures):**
   - distributions/missingness/cardinality (already probed; make reproducible);
   - fraud rate by ProductCD, card4/card6, DeviceType, email domain, country, amount bands, hour/day;
   - temporal drift by period/week; card1 repeat behavior/history feasibility;
   - address/country mapping investigation (confirmed ISO→`addr2` only; unmapped non-US → `MISSING`/null v1; report fraud/score/calibration for `US`, known codes, `MISSING`, `OTHER`); `deviceInfo` OS-family normalization (Windows/macOS/iOS/Android/Other); decide day-of-week usage (only if epoch/reference confirmed; otherwise hour only);
   - low-history / cold-start slices (`hasHistory=0`, 1, 2–5, 6–20, 21+): fraud rate, calibration, recall, false reject, E4 review;
   - identity-presence shift analysis; PIT leakage checks;
   - candidate V3-core vs V3+optional feature coverage.
3. **Leakage audit:** no target-derived aggregates; no future rows; no full-data frequency counts; no `TransactionID`; no masked Vesta columns; no `isFraud` in features. Tests assert forbidden columns never enter feature matrix.

---

## 5. Feature engineering plan

Implementation in `ml/ieee/` (new package, PaySim untouched):
- `schema.py`: raw/contract/derived feature names, enums, mapping tables, forbidden columns.
- `preprocessing.py`: `to_contract_frame` (training IEEE columns → contract names), causal PIT feature builder, categorical/frequency encoders fitted on fit split only, `build_ieee_features`, `build_ieee_preprocessor` (reusable for LR/RF/XGB/SVM/MLP; medians + missing indicator for numeric; OHE for low-card; frequency/ordinal for high-card; unknown handling).
- `data.py` / loader: column selection, join, cache.
- Contract tests: training-serving parity (golden rows), determinism, no leakage, cold-start behavior, unknown category handling.

**Point-in-time history construction (training):**
- Sort by `(TransactionDT, TransactionID)`; for each entity `card1` maintain prior count, trailing 24h/7d counts with deque, last timestamp, cumulative amount sum; compute strictly before current row; `days_since_prev_tx`, `mean_amount_before`, `amount_vs_buyer_mean`, `has_history`.
- Never use current row's label/amount for history (current amount only used in ratio numerator, which is known at decision time).
- Serving: Risk supplies the 6 base aggregates from prior `ECOM_PAYMENT` decisions for `senderId` (all decisions, current excluded; see contract §3); shared module computes `amount_vs_buyer_mean`, `log_amount`, `hour_of_day`, `email_domain_frequency`.

**Feature sets / ablations:**
- `v3-core`: amount, product_code, email domain, billing country, device_type, hour, log_amount + buyer-history features (6 base aggregates + derived `amount_vs_buyer_mean`/`buyer_has_history`).
- `v3-optional`: core + card_network, card_type, billing_region, device_info (OS family); all nullable.
- No `device_info_tx_count` / `region_change_flag` in v1; no duplicate `checkoutContext.productCode`.
- `offline-full` (optional, report-only): include masked Vesta groups to quantify headroom; never served, never in package.

---

## 6. Modeling, evaluation & uncertainty plan

### 6.1 Splits and protocols

- **Primary temporal split** (chronological, sorted by `TransactionDT`):
  - first **60%** fit (model training; probability calibration via cross-validation inside fit),
  - next **20%** conformal calibration (held out; compute q-hats),
  - last **20%** test (never used for fitting/calibration; final metrics).
  - Report sizes/fraud rates; check temporal drift.
- **Benchmark CV:** 5-fold stratified CV on the fit+cal period (first 80%) × 3 seeds, same folds/seeds across models; test untouched; paired design for Friedman/Wilcoxon-Holm. SVM uses a documented subsample cap (as PaySim); other models on full fit data or documented sample cap if runtime requires.
- **Entity-disjoint robustness:** GroupShuffleSplit by `card1` 80/20 groups, no overlap; fit/calibrate on group-train, evaluate on unseen cards; report metrics/coverage/review.
- **Temporal robustness:** primary test itself is temporal; additionally report early vs late test cohorts / drift.
- **Required slices:** low-history/cold-start buckets (`hasHistory=0`, 1, 2–5, 6–20, 21+) with calibration/recall/false-reject/E4 review; non-US `MISSING` vs `US`/known country buckets (or country-dropped variant if unstable).
- **Prevalence/covariate note:** IEEE 3.499% fraud; V3 checkout may differ; report score distribution and calibration; no app labels exist → document recalibration/monitoring need.
- **PIT caveat:** causal history features computed once chronologically from all labeled rows are valid for each row (only past used); encoders/scalers fit on fit split only.

### 6.2 Models & metrics

- Models: **Logistic Regression, Random Forest, XGBoost, SVM, MLP** (same five families as PaySim; XGBoost preferred champion for native explanations; benchmark decides).
- Metrics: ROC-AUC, PR-AUC (primary, imbalanced), F1 (threshold 0.5 plus calibrated threshold if reported), precision, recall, MCC, Brier, calibration curve/ECE, confusion matrix, fit time, inference p95 ms.
- Statistical validation: Friedman test across models + pairwise Wilcoxon signed-rank with Holm correction, per protocol (`v3-core`, `v3-optional`), paired folds/seeds; effect sizes/CIs; report `ml/training/docs/ieee_statistical_validation.md` + `ml/training/results/ieee_statistical_validation.json`.
- Baseline: LR and quick HistGradientBoosting/XGBoost on temporal split with full metric suite; report `ieee_baseline_report.md`; compare to archive smoke baseline (0.2196 PR-AUC) with caveat that smoke had leakage.

### 6.3 Calibration + conformal + policy

- Fit final classifier on fit; probability calibration via out-of-fold CV (isotonic or Platt, selected on calibration metrics; Brier/ECE).
- Mondrian split conformal on calibration split (95% etc.): compute `q_hat_legit` (quantile of p_fraud on legit), `q_hat_fraud` (quantile of 1-p_fraud on fraud), finite-sample quantile `ceil((n_c+1)(1-alpha))/n_c`.
- Sweep confidence 0.80/0.90/0.95/0.99; report coverage (legit/fraud), average set size, empty/both counts, E4 review %, frauds caught/missed, legit rejected, R3 reject %, R5 approve % (policy E1–E5; E1 account status not in dataset; E2 degraded not model). Choose highest-confidence operating point meeting the **approved E4 ≤ 10% budget** (no R5); report cold-start/non-US slices; alerts scoped per `model_family`.
- Model card/config include chosen confidence, q-hats, review metrics, and explicit limitations.

### 6.4 Proposed gate thresholds (Role 5 `gate_thresholds_ieee.yaml`, confirm after benchmark)

PaySim gate thresholds (PR-AUC ≥ 0.90, ROC-AUC ≥ 0.95...) are unattainable on realistic IEEE-CIS; a separate file is required. Provisional targets:
- ROC-AUC ≥ 0.80, PR-AUC ≥ 0.25 (must beat archive smoke 0.2196), recall ≥ 0.70, F1 informative, Brier ≤ 0.08;
- inference p95 < 300 ms; empirical conformal coverage within tolerance; max expected E4 review ≤ chosen budget (e.g. 0.10);
- statistical validation required (Friedman p < 0.05, Wilcoxon/Holm significant);
- data source `ieee-cis` allowed (not `synthetic`); required tags same (`algorithm`, `dataset_version`, `git_sha`, `seed`, `data_source`, `uncertainty_config_sha256`; optionally `model_family`).

---

## 7. Deliverables & artifacts

### 7.1 Code / tests (new, additive)
- `ml/ieee/{__init__,schema,preprocessing,artifact_contract,data}.py` + tests under `ml/training/tests/test_ieee_*.py`.
- `ml/training/scripts/`: `build_ieee_cache.py`, `run_ieee_eda.py`, `run_ieee_baseline.py`, `run_ieee_benchmark.py`, `run_ieee_statistics.py`, `run_ieee_conformal.py`, `run_ieee_robustness.py`, `package_ieee_model.py`.
- `ml/visualization/export_ieee_embeddings.py`.
- No edits to PaySim `ml/common` signatures or `ml/serving` behavior.

### 7.2 Documents / reports
- `ml/training/docs/ieee_eda_report.md`, `ieee_baseline_report.md`, `ieee_benchmark_report.md`, `ieee_statistical_validation.md`, `ieee_conformal_decision_report.md`, `ieee_robustness_report.md`, `feature_list_v1_ieee.md`, `ieee_serving_handoff.md`.
- Root copies where project convention expects them; README ML section for IEEE model + analytics switcher note; demo script update (IEEE beats); checklist/context log update.

### 7.3 Model package (`ml/training/package_ieee/`)
- `final_ieee_contract_model.joblib` (pipeline + embedded IEEE config), `uncertainty_config.json`, `metrics_summary.json`, `model_card.md`, `parity_cases.json` (6–10 cases: approve, reject, review/ambiguous, empty set, cold-start, unknown category), `feature_list_v1_ieee.md`, `MANIFEST.json`, `model_sha256`.
- Model card must document: Vesta→V3 domain shift, card/region/history proxy, optional-field fallback, no app labels, chargeback label timing, identity missingness shift, review/conformal trade-off.

### 7.4 Viz
- `ml/visualization/data/ieee/{pca,tsne,umap}.json`: 5,000 points each, same shape as PaySim (`x`, `y`, `true_label`, `predicted_label`, `uncertain`, `error`, `type`, `amount`, `balance_drain_ratio`); IEEE `type` = **`product_code`** (`W/C/R/H/S`) per Role 1 recommendation (Role 5/Frontend to confirm enum handling).

### 7.5 Release / MLflow
- Local verification: `populate`/`validate_gate`/`promote` in temp MLflow or team registry; logged model tag `data_source=ieee-cis`, `uncertainty_config_sha256` matches.
- `model-ieee-v1.0.0` release bundle + SHA-256 + release notes; `fetch_model --model-family ieee` verification; keep PaySim latest resolution unchanged.

---

## 8. Phased implementation schedule (8-day sprint)

| Phase | Dates (2027) | Work | Deliverable | Dependencies |
|---|---|---|---|---|
| **P0 Contract & approvals** | **2 Jan** | Contract v1.0 approved by Backend (all 10 decisions; Role 4 reply sent); Role 5 serving-schema ack still pending; create branch `feat/role4-ieee-v3` when starting P1 | `IEEE_V3_ML_PLAN.md`, `IEEE_FEATURE_CONTRACT_V1.md`, replies, updated checklist/context | **Done for Backend; Role 5 ack pending** |
| **P1 Data cache + EDA** | 3 Jan | Loader, Parquet cache, EDA report/figures, mapping investigation, drift/missingness | `ml/ieee` loader; `ieee_eda_report.md`; cache | P0 |
| **P2 Preprocessing + splits + tests** | 3–4 Jan | `ml/ieee/schema.py`, `preprocessing.py`, artifact contract; PIT builder; encoders; splits; leakage/parity tests | Modules + tests green | P1 |
| **P3 Baseline** | 4 Jan | LR + quick XGB/HistGB baseline, V3-core vs V3+optional ablation, calibration diagnostics | `ieee_baseline_report.md` | P2 |
| **P4 Benchmark + stats** | 4–6 Jan | 5 models × protocols × 5 folds × 3 seeds; Friedman/Wilcoxon-Holm; reports | `ieee_benchmark_report.md`, `ieee_statistical_validation.md`, results CSV/JSON | P3 |
| **P5 Calibration + conformal + robustness** | 6 Jan | Calibration, Mondrian sweep, E1–E5 simulation, temporal/entity-disjoint robustness; choose operating point | `ieee_conformal_decision_report.md`, `ieee_robustness_report.md`, configs | P4 |
| **P6 Package + parity + viz + release prep** | 6–8 Jan | Final model; package; parity fixture; 5k viz; temp/team MLflow candidate/gate; release zip | `package_ieee/`, parity pass, viz JSON, ZIP + notes | P5; Role 5 serving/registry |
| **P7 Serving handoff + integration + docs** | 8–9 Jan | IEEE serving parity, `/model-info`/`/viz` check, docs/README/demo/checklist; publish release after merge | Handoff verified; docs; release `model-ieee-v1.0.0` | Role 5; Role 3 infra |
| **Buffer / final delivery** | **10 Jan** | Final verification, PR merge, deadline | Complete | All |

Timeboxing: benchmark uses existing PaySim harness patterns; if SVM/MLP runtime threatens schedule, cap their sample size (documented) rather than reducing folds; offline Vesta-feature ablation is optional and dropped first if time is short.

---

## 9. Risks and mitigations

| Risk | Impact | Mitigation |
|---|---|---|
| Optional fields remain null / history query cost / cold-start shift | Lower performance; hot-path JSON cost; false rejects/review for new or non-US buyers | All optional fields approved nullable; history uses only 6 indexed aggregates (no JSON scans); EDA/cold-start/non-US slices; fallback to V3-core/no-history or drop unstable country feature documented |
| Point-in-time leakage (archive smoke had it) | Inflated metrics | Causal feature builder; fit-only encoders; leakage tests; chronological test |
| Conformal review blow-up | Most checkouts go to review; queue overload | Probability calibration; sweep confidence; ≥10% review budget candidate; report coverage/review trade-off; sign-off with Backend/Product |
| Domain shift Vesta → wallet checkout | Scores/calibration shift; identity missingness differs | Restrict to servable features; evaluate missingness/feature-presence sensitivity; no app labels → document monitoring/recalibration need |
| `card1`→`senderId` history proxy | Distribution mismatch | Document proxy; cold-start behavior; test subset without history; compare history vs no-history |
| Serving coupling / PaySim regression | Breaks V2.3 | Separate `ieee-cis-serving:8001`, separate package/config/model; PaySim tests untouched; zero-regression check |
| Gate thresholds / release collision | Promotion fails or PaySim fetch picks wrong model | Separate `gate_thresholds_ieee.yaml`; release tag/asset + `fetch_model --model-family`; team sign-off |
| 8-day deadline | Incomplete integration | Phase timeboxes; model package/release is independent of app Phase 6; parallelize docs/handoff; drop optional ablation first |
| Class imbalance / noisy labels | Metric interpretation | PR-AUC primary; calibration/Brier; report per-class coverage; no accuracy-only claims |

---

## 10. Handoff requirements (what others need to do)

### Backend / Role 1 (contract approved 2 Jan 2027)
1. Implement per approved v1.0 contract: per-item `itemsSummary[].productCode` validation + `digital`/`gift-cards` category (single source; mixed-cart tie-break largest line total then alphabetical), 4 nullable `checkoutContext` fields with constrained values, `buyerHistory` 6 base aggregates from `risk.decisions`, `event_time = transfer.created_at`, nested `MlPredictResponse`, `subject_type=transfer_type='ECOM_PAYMENT'`, `model_family='IEEE_CIS'`.
2. Add index `idx_decisions_sender_subject_created` on `(sender_id, subject_type, created_at)`; compute prior aggregates over all prior `ECOM_PAYMENT` decisions (including `REJECTED`/`SERVICE_DEGRADED`), excluding current transfer and requiring `created_at < transfer.created_at`.
3. Continue V3 Phases 1–5 with `stub` mode; switch `app.risk.ieee-cis.mode=http` after ML delivery.
4. Implement `IeeeCisMlClient` with isolated circuit breaker/timeout/bulkhead and `E1–E5` (no R5); add `modelFamily` query param on `/risk/model-info` and `/risk/viz/{method}` (default `PAYSIM`); never expose scores to customers/shop; update `APPLICATION_UPGRADE_PLAN_V3.md` in one pass per Role 1 reply §6.

### Role 5 / ML Serving + MLOps
1. Build **separate** FastAPI deployment `ml/serving_ieee/` on `:8001`: `/predict`, `/model-info`, `/viz/{method}`, health, metrics, auth; load `ieee-cis-fraud-detector@production` + IEEE config from MLflow; support IEEE feature schema, nullable optional fields and cold-start/unknown handling (never 422 for null optional fields); confirm `product_code` viz type handling.
2. Add `gate_thresholds_ieee.yaml` (separate from PaySim thresholds; E4 ≤10%, no R5); extend MLflow seeding/`fetch_model` with `--model-family ieee` (default PaySim unchanged); add IEEE model registration/promotion flow; scope review/uncertainty alerts per `model_family`.
3. Implement top-k XGBoost `pred_contribs` explanations properly (analyst evidence only); keep PaySim issue #61 separate.
4. Add Compose/K8s manifests/seed job for `ieee-cis-serving`; no change to PaySim `ml-serving` config/image behavior.
5. Verify parity: 6+ golden cases, max |Δ| = 0.0; `/model-info` and `/viz` shapes match contract.

### Role 3 / DevOps
1. Deploy/additive infra for `ieee-cis-serving` (Compose optional profile, K8s Deployment/Service, MLflow seed job), monitoring panels by `model_family`.
2. No changes to PaySim service/release; keep CI green.

---

## 11. Definition of done (part 2)

- [ ] Contract agreed; EDA/preprocessing/tests pass; no leakage.
- [ ] Baseline + 5-model benchmark + statistical validation reports complete.
- [ ] Calibration + Mondrian conformal sweep + E1–E5 simulation + robustness complete; operating point approved.
- [ ] Final IEEE model package + model card + feature list + parity fixture; MLflow candidate/gate verified.
- [ ] IEEE serving parity (Role 5) and `/model-info`/`/viz` verified; separate deployment works.
- [ ] 5,000-point viz exported; `model-ieee-v1.0.0` release published; `fetch_model --model-family ieee` verified.
- [ ] Docs/demo/README/checklist/context updated; PaySim regression suite green.
- [ ] V3 Phase 6 integration handoff complete (stub → http when app ready).

---

## 12. Decision register (statuses)

| Decision | ML recommendation | Owner / status |
|---|---|---|
| Feature contract v1.0 (per-item productCode, 4 optional fields, 6-base buyerHistory, event_time, no 2 deferred features) | Approved by Role 1; no further backend changes | **Approved (Role 1, 2 Jan 2027)** |
| History source/filter | Risk computes from `risk.decisions`; include all prior `ECOM_PAYMENT` decisions incl. rejected/degraded; current excluded | **Approved (Role 1)**; index `(sender_id, subject_type, created_at)` |
| Serving topology | Separate `ieee-cis-serving:8001` | **Approved (Role 1)**; pending Role 5/DevOps ack |
| Model/experiment/release naming + fetch selector | `ieee-cis-fraud-detector` / `ieee-cis-fraud-benchmark` / `model-ieee-v1.0.0` / `--model-family` | **Approved (Role 1)**; Role 5 implements |
| Conformal confidence and E4 review budget | Sweep; target ≤10% E4, no R5 | **Approved (Role 1)**; final confidence after P5 |
| Response shape | Nested PaySim-compatible | **Approved (Role 1)**; Role 5 ack pending |
| `/viz` IEEE `type` field | `product_code` (`W/C/R/H/S`) | **Recommended + Role 1 approved**; Role 5/Frontend confirm enum |
| Gate thresholds | Separate `gate_thresholds_ieee.yaml` with realistic IEEE thresholds | Role 5, P6 |
| Contract freeze | v1.0 approved by Backend | **Frozen with Role 1**; Role 5 serving ack pending |
