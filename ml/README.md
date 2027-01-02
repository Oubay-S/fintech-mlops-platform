# ML — PaySim fraud detection (Role 4)

This folder contains the ML Training deliverables. **Role 4 owns `ml/common/`, `ml/training/`, `ml/visualization/`, `ml/load-tests/`.** Role 5 owns `ml/serving/` and `ml/pipeline/`.

## Structure

```
ml/
├── common/            # shared preprocessing + loading (used by training AND serving)
│   ├── paths.py       # dataset path resolution (PAYSIM_PATH override)
│   ├── schema.py      # column/contract definitions + validation
│   ├── loading.py     # Parquet loader
│   └── preprocessing.py  # contract mapping, derived features, temporal split
├── training/
│   ├── eda/           # exploratory analysis scripts
│   ├── docs/          # EDA report, figures, dataset decision, feature list v1.2
│   └── tests/         # pytest for the shared module (drift guard)
├── visualization/     # PCA / t-SNE / UMAP exports (Role 4)
├── load-tests/        # Locust scenarios (Role 4)
├── serving/           # Role 5
├── pipeline/          # Role 5
├── data/              # LOCAL ONLY, git-ignored
│   └── paysim/        # paysim.parquet, sample, raw/
└── requirements.txt
```

## Data

The data is **local and git-ignored** (`data/`, `*.csv`, `*.parquet` in the root `.gitignore`).

- `ml/data/paysim/paysim.parquet` — full dataset (6,362,620 rows, ~210 MB)
- `ml/data/paysim/paysim_sample_200k.parquet` — 200k stratified sample (258 frauds)
- `ml/data/paysim/raw/PS_20174392719_1491204439457_log.csv` — original file

To use a different location, set `PAYSIM_PATH=/path/to/paysim.parquet` (full) or `PAYSIM_DATA_DIR` (folder containing both Parquet files).

## Commands

Use the Python 3.11 serving-compatible venv (`source ml/.venv/bin/activate`). From the repository root:

```bash
# first EDA pass: stats + figures + report
python -m ml.training.eda.eda_profile

# build splits + fit the shared preprocessor (full data)
python -m ml.training.scripts.prepare_data

# baseline (full) + optional ablation preview
python -m ml.training.scripts.run_baseline --ablation

# build the cached benchmark populations (app-valid, in-scope, 1M samples)
python -m ml.training.scripts.build_populations

# Phase 4 benchmark — reproduce the committed 225-row, three-protocol run
for protocol in contract restricted rule_blind; do
  python -m ml.training.scripts.run_benchmark \
    --population app_valid --protocol "$protocol" \
    --models lr,rf,xgb,svm,mlp --folds 5 --seeds 42,43,44 --append
done

# smoke test on the 100k app-valid sample (2 folds, 1 seed)
python -m ml.training.scripts.run_benchmark --population app_valid_sample_100k --models lr --quick

# temporal + destination-disjoint robustness
python -m ml.training.scripts.run_robustness

# Mondrian conformal + R1–R6 decision mix (--log-mlflow registers @candidate; the gate promotes)
python -m ml.training.scripts.run_conformal --model xgb --confidence 0.99 --r5-ratio 0.95 --r5-ratio-alt 0.96

# export PCA / t-SNE / UMAP JSON for GET /viz/{method}
python -m ml.visualization.export_embeddings

# statistical validation JSON for the MLOps gate (run before --log-mlflow)
python -m ml.training.scripts.run_statistics

# assemble the serving handoff package (model card, metrics, parity cases)
python -m ml.training.scripts.package_model

# same on the 200k sample
python -m ml.training.scripts.prepare_data --sample
python -m ml.training.scripts.run_baseline --sample

# tests for the shared module and preprocessing
pytest ml/training/tests -q
```

## Contract

The frozen `/predict` feature contract is `ml/training/docs/feature_list_v1.md` (v1.2, 29 Oct; V2.3 R5 near-drain ratio 0.95). It defines the six app fields, the four derived features, the call timing (one score at transfer creation; no preview/fingerprint), and the evaluation protocol.

## MLflow artifact contract (Role 4 → Role 5)

- Implementation: `ml/common/artifact_contract.py` — `UncertaintyConfig`, `prediction_set`, `suggested_action`, `log_pipeline`.
- The registered `sklearn.pipeline.Pipeline` starts at `build_preprocessor()` and expects the **10-column** frame. Serving calls `ml.common.preprocessing.build_features(raw_six_fields)` (or the `build_serving_features` alias): `to_contract_frame` is idempotent and accepts both PaySim and contract-named frames.
- The companion `uncertainty_config.json` carries `confidence_level`, `q_hat_fraud`, `q_hat_legit`, `target_review_rate`, the feature lists, the metrics summary, and `eval_population`.
- Example: `ml/training/docs/uncertainty_config.example.json` mirrors the final contract; the final values are in `ml/training/docs/uncertainty_config.json` (Phase 6).
- The written contract is `docs/mlflow-artifact-contract.md` on `origin/feat/role5-mlops` (serving-authored); the handoff checklist is `ml/training/docs/serving_handoff.md`, the open product decisions are in `ml/training/docs/team_decisions_role4.md`, and the V2.2/conventions/role5 drift is in `ml/training/docs/team_docs_drift_report.md`.

## Evaluation protocols

- **Primary:** stratified random 80/20 split (seed 42) — used for the benchmark and the statistics. Report **in-scope** (`TRANSFER` + `CASH_OUT`) and **app-valid** (`amount > 0`, `amount <= sender_old_balance`) metrics; the app-valid population is the serving estimate (2.899% overall; 2.903% in the baseline test split).
- **Robustness:** temporal holdout (later 20% of rows by `step`, no hour overlap) and a **destination-disjoint** holdout (group split by `nameDest`); sender-disjoint is trivial on PaySim (99.85% unique senders).
- **Calibration:** 20% of the primary training set (stratified), reserved for **class-conditional (Mondrian)** conformal prediction on the in-scope/app-valid population.
- **Baseline evidence:** the report includes the rule baseline, the rule-negative hard subset, and the serving-consistent balance variant; the headline ROC-AUC is a dataset property.

JupyterLab is installed on the workstation. From the repository root:

```bash
jupyter lab
# open: ml/training/eda/01_eda.ipynb
```

The notebook imports the same `ml.common` modules as the pipeline, so data loading and contract definitions cannot drift. It is for exploration; the reproducible report and figures are generated by `eda_profile.py`.

## Rules

- Never commit datasets or model binaries; use the Parquet cache and MLflow artifacts.
- The shared preprocessing module (`ml/common/preprocessing.py`) is the single implementation used by training and serving — keep it in sync.
- Contract features are the six fields from `ml/training/docs/feature_list_v1.md` (v1.2); `isFlaggedFraud`, `step`, and account IDs are never features.
- Feature work must be computable at decision time from the contract fields.

---

## Part 2 — IEEE-CIS / V3 E-Com Checkout (active, branch `feat/role4-ieee-v3`)

This branch adds the separate IEEE-CIS e-commerce checkout model (`ECOM_PAYMENT`) for `APPLICATION_UPGRADE_PLAN_V3.md`; **PaySim (`ml/common/`, `fraud-detector`, `ml-serving :8000`) stays untouched**. The new package is `ml/ieee/` (contract v1.0 in `../IEEE_FEATURE_CONTRACT_V1.md` at the project root; plan in `../IEEE_V3_ML_PLAN.md`).

- Data: raw IEEE-CIS CSVs live outside the repo (`../ieee-fraud-detection/` by default; override with `IEEE_RAW_DIR`). Parquet caches are git-ignored under `ml/data/ieee/` (`IEEE_CACHE_DIR` override).
- Modules: `ml/ieee/schema.py` (contract/derived/forbidden features, mappings), `ml/ieee/preprocessing.py` (raw→contract mapping, strict point-in-time `card1` history, temporal/entity-disjoint splits, deterministic preprocessor), `ml/ieee/artifact_contract.py` (`IeeeUncertaintyConfig`, model family `IEEE_CIS`, prediction sets), `ml/ieee/data.py` (cache/loader).
- P1/P2 artifacts: `ml/training/docs/ieee_eda_report.md`, `ml/training/results/ieee_eda_summary.json`, `ml/training/docs/figures/ieee_*.png`, interactive notebook `ml/training/eda/01_ieee_eda.ipynb`, and tests `ml/training/tests/test_ieee_*.py`.
- P3 artifacts: `ml/training/docs/ieee_baseline_report.md`, `ml/training/results/ieee_baseline_metrics.json`, `ml/training/docs/figures/ieee_baseline_*.png` (LR + HistGB + XGB; `v3_core` vs `v3_optional`; cold-start/non-US slices).
- P4 artifacts: `ml/training/configs/ieee_benchmark.yaml`, `ml/training/results/ieee_benchmark_runs.csv` (150 paired rows), `ml/training/results/ieee_benchmark_runs.summary.json`, `ml/training/docs/ieee_benchmark_report.md`, `ml/training/results/ieee_statistical_validation.json`, `ml/training/docs/ieee_statistical_validation.md` (LR/RF/XGB/SVM/MLP × v3_core/v3_optional × 5 folds × 3 seeds; Friedman/Wilcoxon-Holm).
- P5 artifacts: `ml/training/docs/ieee_conformal_decision_report.md`, `ml/training/results/ieee_conformal_metrics.json`, `ml/training/docs/uncertainty_config_ieee.json` (draft method `budget_constrained`), `ml/training/docs/ieee_robustness_report.md`, `ml/training/results/ieee_robustness_metrics.json`, `ml/training/docs/figures/ieee_conformal_*.png` (calibration, Mondrian sweep 0.50–0.99, E1–E5, temporal + entity-disjoint robustness, cold-start/non-US slices).
- P6 artifacts: `ml/training/package_ieee/` (config, metrics, model card, 9-case parity fixture, feature list, MANIFEST), model joblib `ml/data/processed/ieee/final_ieee_contract_model.joblib` (git-ignored), `ml/visualization/data/ieee/{pca,tsne,umap}.json` (5,000 points each), `ml/visualization/export_ieee_embeddings.py`, `ml/training/scripts/package_ieee_model.py`, `ml/training/scripts/build_ieee_release_bundle.py`; local release bundle `dist/ieee-cis-fraud-detector-v1.0.0.zip` + SHA-256 + `dist/RELEASE_NOTES_ieee_v1.0.0.md` (not published; pending Role 5/merge).

Commands (from repo root, using `ml/.venv`):

```bash
# build git-ignored IEEE Parquet caches
python -m ml.training.scripts.build_ieee_cache

# regenerate IEEE EDA report + summary + figures
python -m ml.training.scripts.run_ieee_eda

# P3 baseline (LR/HistGB/XGB, v3_core vs v3_optional, slices)
python -m ml.training.scripts.run_ieee_baseline

# P4 five-model paired benchmark + statistical validation
python -m ml.training.scripts.run_ieee_benchmark
python -m ml.training.scripts.run_ieee_statistics

# P5 calibration, Mondrian conformal sweep, E1-E5 decision simulation, robustness
python -m ml.training.scripts.run_ieee_conformal
python -m ml.training.scripts.run_ieee_robustness

# P6 package + parity + 5k viz + release bundle
python -m ml.training.scripts.package_ieee_model
python -m ml.visualization.export_ieee_embeddings
python -m ml.training.scripts.build_ieee_release_bundle

# quick benchmark smoke (2 folds, 1 seed; use --append only for exploration)
python -m ml.training.scripts.run_ieee_benchmark --quick --models lr,xgb --protocol v3_core

# IEEE tests + full ML suite
pytest ml/training/tests/test_ieee_*.py -q
pytest ml/ -q
```

V3 contract summary: 15 contract features + 3 row-wise derived features (18 model inputs); `event_time` (`transfer.created_at`) is consumed for `hour_of_day`; six base `buyerHistory` aggregates come from `risk.decisions`; frequency encoding of email domain/region fits inside the preprocessor on the fit split. Masked Vesta columns and wallet balances are forbidden; no R5 for e-commerce (E1–E5; target E4 ≤10%).

