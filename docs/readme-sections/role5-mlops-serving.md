## ⚙️ MLOps Governance & Real-Time ML Serving (Role 5)

**Scope:** Reproducible MLflow governance pipeline (`ml/pipeline/`), OpenAPI 3.0.3 inference contract ([ml-predict-openapi.yaml](../../docs/api/ml-predict-openapi.yaml)), FastAPI scoring service (`ml/serving/` on port `8000`), and ML observability artifacts ([ml-serving.json](../../k8s/monitoring/dashboards/ml-serving.json), [ml-uncertainty-alert.yaml](../../k8s/monitoring/alert-rules/ml-uncertainty-alert.yaml)).

### 1. Zero-Fallback & Zero-Skew Architecture

- **No heuristic fallbacks or dummy weights:** `ml/pipeline/populate_mlflow.py` refuses to execute unless the real PaySim Champion pipeline (`ml/data/processed/final_contract_model.joblib`, downloaded and SHA-256 verified from GitHub Releases by `ml.pipeline.fetch_model`) and Role 4's real evaluation artifacts are present.
- **Fail-fast readiness:** `ml/serving` returns `HTTP 503 MODEL_NOT_READY` on `/health/ready` and `/predict` until `models:/fraud-detector@production` and its companion `uncertainty_config.json` are loaded from MLflow/MinIO and cryptographically verified against the run's `uncertainty_config_sha256` tag.
- **Single preprocessing implementation:** Both training and serving import `ml.common.preprocessing.build_features()` on the 6 frozen PaySim fields (`type`, `amount`, `sender_old_balance`, `sender_new_balance`, `receiver_old_balance`, `receiver_new_balance`) to compute the 4 derived features (`10` columns $\rightarrow$ `14` transformed columns).

### 2. Reproducible MLOps Pipeline (`@candidate` $\rightarrow$ `@staging` $\rightarrow$ `@production` / `@previous`)

```mermaid
flowchart LR
    A["GitHub Release<br/>(model-v1.1.0 + .sha256)"] -->|fetch_model.py| B["SHA-256 Verified<br/>final_contract_model.joblib"]
    B -->|populate_mlflow.py| C["MLflow Registry<br/>fraud-detector@candidate"]
    C -->|validate_gate.py| D{"Automated Quality Gate<br/>(gate_thresholds.yaml)"}
    D -->|exit 0| E["@staging"]
    E -->|promote_model.py| F["@production<br/>(old -> @previous)"]
```

- **Automated Quality Gate (`validate_gate.py`, exit `0` / `1` / `2`):** Enforces `pr_auc >= 0.90`, `roc_auc >= 0.95`, `f1 >= 0.85`, `recall >= 0.85`, `brier_score <= 0.05`, Mondrian empirical coverage within `0.005` of `0.99`, `expected_review_rate <= 0.05` (`model-v1.1.0`: **`4.399%`** at V2.3 `review_balance_ratio = 0.95`), `inference_p95_ms < 300.0`, Friedman $p < 0.05$ (`2.90e-12`), Wilcoxon-Holm $p < 0.05$ (`0.00061`), SHA-256 coupling, and blocks `data_source=synthetic` from `@production`.
- **One-command rollback:** `python -m ml.pipeline.promote_model --from-alias previous --to-alias production`.

### 3. FastAPI Serving Contract & Verification (`model-v1.1.0`)

- **`POST /predict`:** Validates strict Pydantic v2 payloads (`extra="forbid"`, `allow_inf_nan=False`, `schema_version` `1.x`), echoes `request_id` / `X-Correlation-Id`, computes Mondrian conformal prediction sets (`["legit"]`, `["fraud"]`, `["legit", "fraud"]`, `[]`) + binary entropy $H_2(p)$ uncertainty score (floored at `0.85` on $\emptyset$), and extracts **top-3 native XGBoost TreeSHAP contributions** (`pred_contribs=True`, or `coef_ * x` for linear models).
- **`GET /model-info`:** Exposes active model version/alias, conformal thresholds (`q_hat_fraud`, `q_hat_legit`), and V2.3 validation metrics (`expected_review_rate: 0.043991`, `model_uncertain_rate: 0.009352`, `balance_ratio_high_rate: 0.034639`, `review_balance_ratio: 0.95`, `inference_p95_ms: 8.056`).
- **`GET /viz/{pca,tsne,umap}`:** Serves the **5,000-point** precomputed PaySim embeddings baked into `ml/serving/Dockerfile` (`VIZ_MAX_POINTS=5000`).
- **Single-worker thread pinning:** Runs `--workers 1` per pod for exact `prometheus_client` `/metrics` accuracy, with `OMP_NUM_THREADS=1`, `OPENBLAS_NUM_THREADS=1`, `MKL_NUM_THREADS=1`, and XGBoost `nthread=1` to eliminate thread contention inside containers.
- **Verified Results:** `83/83` pytest tests pass locally (including **`6/6` exact Golden Parity** on `model-v1.1.0` with `max |Δp| = 0.0` and `max |Δscore| = 0.0`), `ruff check` + `ruff format --check` pass (`ruff==0.8.4`), and standalone `ml/serving/Dockerfile` verified on `/health/ready`, `/model-info`, `/viz/*` (`5,000` points), and `/predict`.

### 4. Prometheus & Grafana Observability

- **Metrics (`GET /metrics`):** Route-templated HTTP latency/counters (`ml_http_*`), `ml_ready`, `ml_model_load_seconds`, `ml_model_info`, `ml_inference_duration_seconds`, `ml_predictions_total`, `ml_human_review_requests_total` (`ambiguous_set`, `empty_set`, `high_score`), `ml_prediction_set_size`, and `ml_uncertainty_score`.
- **Grafana Dashboard (`k8s/monitoring/dashboards/ml-serving.json`, `uid: fintech-ml-serving`):** 10 panels tracking readiness, active version/alias, p50/p90/p95/p99 latency vs `300 ms` budget, RPS, decision mix, uncertainty percentiles, and review reasons.
- **Alert Rules (`k8s/monitoring/alert-rules/ml-uncertainty-alert.yaml`):** `HighMLUncertaintyRate` (`HUMAN_REVIEW > 25%` over `5m`), `MLInferenceLatencyHigh` (`p95 > 300 ms`), `MLServingErrorRateHigh` (`5xx > 5%`), and `MLServingModelNotReady` (`ml_ready == 0`).
