# Role 4 → Role 5 — IEEE-CIS V3 P6 Handoff & Runtime Answers

**From:** Role 4 (ML Training) · **To:** Role 5 (MLOps & ML Serving) — CC: Role 1, Role 3  
**Date:** 2 January 2027 · **Status:** P6 package ready; **release NOT published yet** (STOP until `fetch_model` family fix is on `main`).  
**Branch:** `feat/role4-ieee-v3` (commits through P6; merge this branch first so Role 5 can read package/docs/code).  
**Companion docs (now copied into repo `ml/training/docs/` after merge):** `IEEE_FEATURE_CONTRACT_V1.md`, `IEEE_V3_ML_PLAN.md`, `feature_list_v1_ieee.md`, `ROLE1_REPLY_IEEE_FEATURE_CONTRACT_V1.md`, `ROLE4_REPLY_IEEE_FEATURE_CONTRACT_V1.md`, `ROLE4_NOTICE_ROLE5_IEEE_V3.md`, `ROLE4_P5_DECISION_NEEDED_IEEE_CONFORMAL.md`.

---

## 1. Merge / release order (critical)

1. **Merge Role 4 branch `feat/role4-ieee-v3` into `main` first** (no release yet). This exposes `ml/ieee/`, `ml/training/package_ieee/`, `ml/visualization/data/ieee/`, tests, and the copied docs. It does **not** affect PaySim.
2. **Role 5 merges the `fetch_model.py` family/regex fix (and `--model-family` plumbing) into `main` before any IEEE release.** With the current `fetch_model`, a new `model-ieee-v1.0.0` release would be selected as latest, then fail looking for `fraud-detector-*.zip` and break the PaySim K8s seed job. **Do NOT publish `model-ieee-v1.0.0` until this fix is verified on `main`.**
3. Once Role 5 confirms the fix is on `main`, **Role 4 publishes** the prepared release assets:
   - `dist/ieee-cis-fraud-detector-v1.0.0.zip`
   - `dist/ieee-cis-fraud-detector-v1.0.0.zip.sha256`
   - `dist/RELEASE_NOTES_ieee_v1.0.0.md`
   - tag: `model-ieee-v1.0.0`, target `main` (announce when published).
4. Role 5 then runs the Phase 3 commands (`fetch_model --model-family ieee`, `populate_mlflow`, `validate_gate`, `promote_model`) and serving parity.
5. **Important:** release zip is local in `dist/` (gitignored); it is not on `main`. Role 4 must publish it after the fix merge. Do not expect `fetch_model --model-family ieee` to succeed before the release exists.

---

## 2. Answers to Role 5 §3.1 runtime questions

### 2.1 Exact release bundle structure & checksums

- Zip root folder: `ieee-cis-fraud-detector-v1.0.0/`
- Model inside zip: **`ieee-cis-fraud-detector-v1.0.0/model/final_ieee_contract_model.joblib`**
  - Model SHA-256: `1322cc2da34f78335b17f6ee42b25c864a763ec5777ef281de73d94f52b5e7e2`
  - `fetch_model --model-family ieee` should extract it to **`ml/data/processed/ieee/final_ieee_contract_model.joblib`** and validate against **`ml/training/package_ieee/uncertainty_config.json`** (correct path: `ml/training/package_ieee/uncertainty_config.json` — see config SHA below).
- Config inside zip: `ieee-cis-fraud-detector-v1.0.0/uncertainty_config.json`
  - SHA-256 (raw bytes): `f4960fac279c697c9c0bad88521e1e517aadda4ba2bac3eded19604e898d27d6`
- `SHA256SUMS` inside zip root: lines `<sha256>  <relative path from bundle root>`, including `model/final_ieee_contract_model.joblib`, `uncertainty_config.json`, `parity_cases.json`, all package/code files.
- External checksum file: `ieee-cis-fraud-detector-v1.0.0.zip.sha256` contains:
  `99f95710e113786fbd461315c3aa6ee5fea5e71aeb621f4b4ef7ab37a1512061  ieee-cis-fraud-detector-v1.0.0.zip`
- Zip size: 475,670 bytes; contains 23 files (model, package docs/config, metric JSONs, `ml/ieee/` code, `predict_example.py`, requirements, README, `MANIFEST.json`, `SHA256SUMS`).
- `parity_cases.json`: **9 cases** (approve cold-start, approve history, review mid-risk, reject high-risk, non-US/missing country, all-optional-nulls, unknown domain/region, high-history anomaly, product S; covers W/C/R/H/S and all 3 outcomes).

### 2.2 Artifact dict inside `.joblib` — IMPORTANT for predictor/loader

The joblib contains:
```python
artifact = {
    "model_name": "ieee-cis-fraud-detector",
    "model_family": "IEEE_CIS",
    "package_version": "1.0.0",
    "model": IeeeCalibratedModel,   # <-- USE THIS for calibrated predict_proba
    "pipeline": Pipeline,           # base preprocessor + XGBClassifier (UNCALIBRATED)
    "calibrator": IeeeProbabilityCalibrator,  # Platt
    "config": dict,                 # IeeeUncertaintyConfig.to_dict()
}
```
- **Use `artifact["model"].predict_proba(engineered_features)[:, 1]`** to obtain calibrated probabilities; the P5 q-hats/thresholds are on these calibrated probabilities.
- Do **not** use `artifact["pipeline"].predict_proba` directly for `prediction_set` (raw XGB probabilities mismatch Platt calibration). Use `artifact["pipeline"].named_steps["preprocessor"]` for `transform`/explanations and `artifact["pipeline"].named_steps["classifier"].get_booster()` for `pred_contribs`.
- `IeeeCalibratedModel.named_steps` also proxies the base pipeline steps.

### 2.3 `ml/ieee/artifact_contract.py` strictness

- **Updated to reject missing AND unknown keys in `IeeeUncertaintyConfig.from_dict`** — zero defaults filled; package config contains all 27 keys; `transformed_feature_names` must be non-empty; `IeeeUncertaintyConfig.validate()` checks feature lists/signature/budgets.
- Dedicated SHA functions: `compute_uncertainty_sha256(config)` and `verify_uncertainty_sha256(expected_sha256, config, raw_bytes, raw_dict)` (IEEE module only; PaySim `ml/common/artifact_contract.py` untouched).
- Config `method = "budget_constrained"`, `confidence_level = 0.90` (nominal), `target_review_rate = 0.10`, `review_budget = 0.10`, `reject_budget = 0.005`, `calibration_method = "platt"`, `model_family = "IEEE_CIS"`.
- **`budget_constrained` is not standard Mondrian coverage**; set `conformal_validation.require_empirical_coverage: false` for IEEE (see §3). `prediction_set` formula is unchanged: `legit` iff `p <= q_hat_legit`, `fraud` iff `1-p <= q_hat_fraud`. Here q_hat_legit=0.509398 (t_high), q_hat_fraud=0.920999 (1-t_low); thus `{legit}` approve, `{legit,fraud}` review, `{fraud}` reject.

### 2.4 Benchmark-justified gate thresholds & metrics schema

Proposed values are in **`ml/training/configs/gate_thresholds_ieee.proposed.yaml`** (copy/adapt to `ml/pipeline/gate_thresholds_ieee.yaml`). Summary:

```yaml
schema_version: "1.0"
model_name: "ieee-cis-fraud-detector"
experiment_name: "ieee-cis-fraud-benchmark"
performance_metrics:
  min_pr_auc: 0.15
  min_roc_auc: 0.75
  min_f1: 0.08
  min_recall: 0.05
  max_brier_score: 0.05
operational_budgets:
  max_expected_review_rate: 0.10
  max_inference_p95_ms: 300.0
conformal_validation:
  require_empirical_coverage: false
  finite_sample_tolerance: 0.005
statistical_validation:
  required: true
  artifact_name: "statistical_validation.json"
  max_friedman_p_value: 0.05
  require_wilcoxon_holm_superiority: true
  max_wilcoxon_holm_p_value: 0.05
promotion_policy:
  forbidden_production_data_sources: ["synthetic"]
  required_run_tags:
    - "algorithm"
    - "dataset_version"
    - "git_sha"
    - "seed"
    - "data_source"
    - "uncertainty_config_sha256"
    - "model_family"
```
- Justification: package champion temporal test metrics are `roc_auc=0.7891`, `pr_auc=0.1725`, `f1@0.5=0.0952`, `recall@0.5=0.0544`, `brier=0.0311`, `ece=0.0046`, `expected_review_rate=0.0890`, `inference_p95_ms≈5.0 ms`. Thresholds are honest temporal regression floors below those (not PaySim-style; never apply PaySim's 0.90/0.95 thresholds). P4 random-CV means are higher (XGB PR-AUC 0.3965, ROC 0.8687); statistical validation passes.
- `populate_mlflow --model-family ieee` should log champion metrics from `ml/training/package_ieee/uncertainty_config.json` (`metrics_summary`) — same pattern as PaySim `populate_mlflow` — and separately log P4 benchmark rows from `ml/training/results/ieee_benchmark_runs.csv` (150 rows; protocols `v3_core`/`v3_optional`; no `population` column).
- `metrics_summary` keys: `roc_auc`, `pr_auc`, `f1`, `precision`, `recall`, `mcc`, `brier_score`, `ece`, `expected_review_rate`, `e3_reject_rate`, `e5_approve_rate`, `frauds_caught_pct`, `frauds_missed_pct`, `coverage_legit`, `coverage_fraud`, `inference_p95_ms`, `review_budget`, `reject_budget` (all finite numbers).
- `statistical_validation.json` (`ml/training/results/ieee_statistical_validation.json`): same gate-compatible schema as PaySim **plus** top-level `friedman_p` (min = 2.9008631203404573e-12), `min_holm_p` (6.103515625e-4), `wilcoxon_holm_significant: true`, and `findings` list (`protocol`, `metric`, `blocks=15`, `models`, `friedman_p`, `pairs` with `holm_p`). Artifact name `statistical_validation.json` (copy/symlink into package/run as needed).
- **`expected_review_rate` for IEEE = E4 rate = fraction with prediction_set size != 1** (here all ambiguity is `{legit,fraud}`; no empty set because q_hat_legit+q_hat_fraud>1). Package test E4 = 0.089037 (≤0.10). In `conformal_eval`, use `IeeeUncertaintyConfig` and do **not** call `UncertaintyConfigContract`/PaySim validator; verify config SHA and E4/review metric only (coverage check disabled as above). Do not recalibrate.

### 2.5 Other runtime confirmations requested

- **Email-domain frequency table:** embedded in the `.joblib` preprocessor (`FrequencyEncoder` fit on the fit split; 59 domains in trained encoder). Unknown/absent domains map to frequency **0.0** in the fitted encoder; no serving-side imputation. Same for `billing_region` frequency.
- **`event_time`:** Serving should require a **timezone-aware UTC** ISO-8601 string (`Z`/offset); missing/naive/invalid → `422`. Backend sends `transfer.created_at` UTC. `ml/ieee/preprocessing.py` converts to UTC hour; `clientTimestamp` is audit-only. (Role 5 owns API validation; our parity requests are `...Z`.)
- **`billing_email_domain`:** **Optional/nullable** (relaxed from earlier draft wording; contract copy updated). Missing/null → accepted, no 422; domain only (normalized lowercase). Required fields remain `amount`, `product_code`, `event_time`, `request_id`, `schema_version`; invalid/missing mandatory fields → 422. `buyer_history` optional/partial; cold-start defaults; all optional fields (`billing_country`, `device_type`, `card_network`, `card_type`, `billing_region`, `device_info`, `billing_email_domain`) nullable.
- **`action`:** derive **only** from `prediction_set` (`{fraud}`→BLOCK/reject; `{legit,fraud}` or `[]`→HUMAN_REVIEW; `{legit}`→ALLOW). Do **not** apply PaySim `high_uncertainty_score_threshold` override for action; `high_uncertainty_score_threshold` remains in config only for schema compatibility; `uncertainty.score` is informative entropy (empty-set floor 0.85 if ever empty). Parity expected uses `suggested_action` only.
- **Explanations (`?explain=true`):** compute TreeSHAP only when requested, analyst-only. Use `preprocessor = pipeline.named_steps["preprocessor"]`, `Xt = preprocessor.transform(engineered_features)`, `booster = pipeline.named_steps["classifier"].get_booster()`, `contribs = booster.predict(xgboost.DMatrix(Xt), pred_contribs=True)[0][:-1]`; feature names = `config.transformed_feature_names` (42 names) or `preprocessor.get_feature_names_out()`; return top-k `{feature, contribution}`. Do not compute by default; no SHAP Python package needed.
- **Package directory note:** `ml/training/package_ieee/` contains config/metrics/model card/parity/feature list/MANIFEST (no joblib, same pattern as PaySim). The joblib is git-ignored at `ml/data/processed/ieee/final_ieee_contract_model.joblib`; release zip contains it under `model/`. `fetch_model --model-family ieee` should write to that local path and compare against `ml/training/package_ieee/uncertainty_config.json`.
- **P5 decision:** Backend/Product did not respond; Role 4 adopted recommended option 1 (`budget_constrained` risk band) with explicit limitations in model card/README. Option 3 (better servable features/model) recommended before production. Role 5 serving should not enforce standard conformal coverage.

---

## 2.6 Role 1 P5 decision alignment (2 Jan 2027)

Role 1 approved **option 1** with conditions:
- `method = "budget_constrained"`, **`confidence_level = null`** (now enforced by `IeeeUncertaintyConfig.validate()`; package config updated; SHA above);
- model card/final report honestly document PR-AUC ~0.17, 43.7% caught / 56.3% missed, 99.71% legit coverage / 331 legit false rejects, and that this is **not** a finite-sample Mondrian guarantee;
- **`billing_country` decision — acceptable fallback chosen:** keep current P5 artifact frozen (no refit); document `country:MISSING` E4 44.10% vs US 4.87%; use **US as default/reference country** in standard demo checkout scenarios; non-US/unset remains selectable for analyst-review demo; app still sends `billingCountry` for analyst evidence only (zero API/backend change);
- Role 5 `/model-info` should expose `method`, `confidence_level=null`, `approve_max_p = 1 - q_hat_fraud = 0.0790`, `reject_min_p = q_hat_legit = 0.5094`; Frontend shows the budget-band badge instead of a confidence percentage;
- alerts remain scoped per `model_family` (PaySim ≤5%, IEEE ≤10%); customer/shop privacy unchanged.

Role 4 reply: `ml/training/docs/ROLE4_REPLY_ROLE1_P5_DECISION.md`.

---

## 2.7 Backend V3.1 conception alignment (2 Jan 2027)

Role 1 confirmed he will fold these into `APPLICATION_UPGRADE_PLAN_V3.md` — all are compatible with Role 4 and require **no ML retraining / config / package changes**:
1. **Stub guardrail:** `app.risk.ieee-cis.mode=stub` dev/local only, disabled in demo/prod (fail-fast); stub decisions tagged `ml_model_name='stub'` and excluded from real metrics and `buyerHistory` (`AND (ml_model_name IS NULL OR ml_model_name <> 'stub')`; real `SERVICE_DEGRADED` rows with `NULL` remain included per contract v1.0). Documented in `IEEE_FEATURE_CONTRACT_V1.md`.
2. **`billing_email_domain`:** confirmed **nullable** (`Optional[str] = None`; never 422 for null; 422 only on invalid non-string type). Matches contract v1.0 §2 and §2.5 above; Role 5 can freeze `ml/serving_ieee/schemas.py`.
3. **Naming mapping:** `--model-family ieee` (pipeline CLI) · `IEEE_CIS` (risk `model_family`) · `ieee-cis` (MLflow `data_source` / `ieee-cis-serving:8001` service name) · `ieee-cis-fraud-detector` (registered model name) — matches our artifact/config/handoff.
4. **Release timing:** `model-ieee-v1.0.0` remains **on hold** until Role 5's `fetch_model.py` tag-filter fix lands on `main`; PaySim seed continues resolving `model-v1.1.0`.

---

## 3. What Role 5 can start now vs after merge

**Can start now (on Role 5 branch, no model release needed):** `fetch_model` regex/family fix, multi-family `--model-family` plumbing, tests; `ml/serving_ieee` skeleton/schemas/parity harness; docs/OpenAPI; do not publish/seed MLflow IEEE until release exists.

**After Role 4 branch merged:** read package/config/parity/viz and docs from `ml/training/...`; run local parity against `ml/data/processed/ieee/final_ieee_contract_model.joblib` if built (or wait for release fetch).

**After `fetch_model` fix merged to main + Role 4 publishes `model-ieee-v1.0.0`:** fetch -> populate MLflow -> gate -> promote -> parity in `ieee-cis-serving` -> PaySim 6/6 regression check.
