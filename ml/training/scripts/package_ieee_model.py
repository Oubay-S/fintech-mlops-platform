"""Assemble the P6 IEEE-CIS V3 model package + parity fixture (Role 4).

Outputs:
    ml/data/processed/ieee/final_ieee_contract_model.joblib (git-ignored)
    ml/training/package_ieee/
        uncertainty_config.json
        metrics_summary.json
        model_card.md
        parity_cases.json
        feature_list_v1_ieee.md
        MANIFEST.json

Run from the repository root after P5:

    python -m ml.training.scripts.package_ieee_model
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import shutil
import time
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

import joblib
import numpy as np
import pandas as pd
import yaml
from sklearn.pipeline import Pipeline
from xgboost import XGBClassifier

from ml.ieee.artifact_contract import (
    IEEE_DATA_SOURCE,
    IeeeUncertaintyConfig,
    compute_uncertainty_sha256,
    prediction_set,
    suggested_action,
)
from ml.ieee.calibration import (
    IeeeCalibratedModel,
    IeeeProbabilityCalibrator,
    budget_thresholds,
)
from ml.ieee.data import load_ieee
from ml.ieee.paths import DOCS_DIR, ML_DIR, REPO_ROOT
from ml.ieee.preprocessing import (
    build_ieee_features,
    build_ieee_preprocessor,
    contract_frame_from_request,
    temporal_feature_splits,
)
from ml.ieee.schema import FEATURE_COLUMNS

DEFAULT_CONFIG = DOCS_DIR / "uncertainty_config_ieee.json"
DEFAULT_BENCHMARK_CONFIG = ML_DIR / "training" / "configs" / "ieee_benchmark.yaml"
DEFAULT_MODEL = ML_DIR / "data" / "processed" / "ieee" / "final_ieee_contract_model.joblib"
DEFAULT_OUTPUT = ML_DIR / "training" / "package_ieee"
FEATURE_LIST_SRC = DOCS_DIR / "feature_list_v1_ieee.md"
PACKAGE_VERSION = "1.0.0"
SEED = 42


def resolve(path: str | Path) -> Path:
    path = Path(path)
    return path if path.is_absolute() else REPO_ROOT / path


def _clean(value: Any) -> Any:
    if value is None:
        return None
    if isinstance(value, float) and math.isnan(value):
        return None
    try:
        if pd.isna(value):
            return None
    except (TypeError, ValueError):
        pass
    if isinstance(value, (np.integer,)):
        return int(value)
    if isinstance(value, (np.floating,)):
        return float(value)
    return value


def entropy_score(p_fraud: float) -> float:
    eps = 1e-12
    p = min(max(float(p_fraud), eps), 1.0 - eps)
    entropy = -(p * math.log2(p) + (1.0 - p) * math.log2(1.0 - p))
    return float(np.clip(entropy, 0.0, 1.0))


def expected_response(
    features: dict[str, Any],
    model: IeeeCalibratedModel,
    config: IeeeUncertaintyConfig,
) -> dict[str, Any]:
    frame = contract_frame_from_request(features)
    engineered = build_ieee_features(frame)
    p = float(np.clip(model.predict_proba(engineered)[:, 1][0], 0.0, 1.0))
    labels = prediction_set(p, config)
    score = entropy_score(p)
    if not labels:
        score = max(score, 0.85)
    return {
        "fraud_probability": round(p, 6),
        "prediction_set": labels,
        "action": suggested_action(labels),
        "uncertainty_score": round(score, 6),
    }


def row_to_features(row: pd.Series) -> dict[str, Any]:
    hour = int(row["hour_of_day"])
    history = {
        "tx_count": int(row["buyer_tx_count"]),
        "tx_count_24h": int(row["buyer_tx_count_24h"]),
        "tx_count_7d": int(row["buyer_tx_count_7d"]),
        "days_since_prev_tx": _clean(row["days_since_prev_tx"]),
        "mean_amount": _clean(row["mean_amount_before"]),
        "has_history": bool(row["buyer_has_history"]),
    }
    return {
        "amount": float(row["amount"]),
        "product_code": _clean(row["product_code"]),
        "billing_email_domain": _clean(row["billing_email_domain"]),
        "billing_country": _clean(row["billing_country"]),
        "device_type": _clean(row["device_type"]),
        "event_time": f"2027-01-02T{hour:02d}:00:00Z",
        "card_network": _clean(row["card_network"]),
        "card_type": _clean(row["card_type"]),
        "billing_region": _clean(row["billing_region"]),
        "device_info": _clean(row["device_info"]),
        "buyer_history": history,
    }


def _assert_request_reproduces_row(features: dict[str, Any], row: pd.Series) -> None:
    rebuilt = build_ieee_features(contract_frame_from_request(features)).iloc[0]
    for col in FEATURE_COLUMNS:
        a, b = row[col], rebuilt[col]
        if isinstance(a, (float, np.floating)) or isinstance(b, (float, np.floating)):
            if pd.isna(a) and pd.isna(b):
                continue
            if not np.isclose(float(a), float(b), equal_nan=True):
                raise AssertionError(f"Parity mismatch for {col}: {a!r} != {b!r}")
        elif _clean(a) != _clean(b):
            raise AssertionError(f"Parity mismatch for {col}: {a!r} != {b!r}")


def model_card(config: IeeeUncertaintyConfig, generated_at: str) -> str:
    m = config.metrics_summary
    t_low = 1.0 - float(config.q_hat_fraud)
    t_high = float(config.q_hat_legit)

    def num(key: str, digits: int = 4) -> str:
        v = m.get(key)
        return "n/a" if v is None else f"{float(v):.{digits}f}"

    def pct(key: str, digits: int = 2) -> str:
        v = m.get(key)
        return "n/a" if v is None else f"{float(v) * 100:.{digits}f}%"

    confidence_label = (
        "null (budget-constrained risk band; NOT a formal conformal coverage guarantee)"
        if config.confidence_level is None
        else f"{config.confidence_level:.2f}"
    )
    approve_max_p = 1.0 - float(config.q_hat_fraud)
    reject_min_p = float(config.q_hat_legit)
    return f"""# Model Card — `{config.model_name}` (IEEE-CIS V3 E-Commerce Checkout)

**Generated:** {generated_at} · **Owner:** ML Training (Role 4) · **Model family:** `{config.model_family}`
**Algorithm:** {config.algorithm} + Platt probability calibration
**Contract:** feature list `{config.feature_list_version}` · **Dataset:** `{config.dataset_version}`
**Uncertainty method:** `{config.method}` · `confidence_level`: `{confidence_label}` · review budget ≤ {config.review_budget*100:.1f}% · reject budget ≤ {config.reject_budget*100:.1f}%
**Band thresholds:** `approve_max_p = {approve_max_p:.4f}`, `reject_min_p = {reject_min_p:.4f}`

## Intended use

Risk scoring for V3 **`ECOM_PAYMENT`** e-commerce checkouts (hosted payment gateway / shop).
Advisory output only; Risk applies V3 **E1–E5** (no R5 near-drain rule):
E3 `{{fraud}}` → reject; E4 uncertain/ambiguous → review; E5 `{{legit}}` → approve.
**Not validated on real money, real users, or real chargeback labels.**

## Champion selection

- Feature set **`v3_optional`** (18 model inputs): amount, product_code, billing_email_domain,
  billing_country, device_type, card_network, card_type, billing_region, device_info,
  6 base buyer-history aggregates, hour_of_day, log_amount, amount_vs_buyer_mean.
- Algorithm **XGBoost** from P4: RF had slightly higher mean PR-AUC (0.3997 vs 0.3965,
  not significant, Holm p=0.229); XGB had significantly better ROC-AUC (0.8687 vs 0.8598),
  trained on full data (RF capped at 150k) and supports native `pred_contribs` explanations.
- Probability calibration: **{config.calibration_method}** (selected on chronological calibration-eval
  by Brier/ECE; refit on probability-fit+eval), then budget thresholds calibrated on the
  held-out conformal subset.

## Validated metrics (untouched final 20% temporal test, 118,108 rows / 4,064 frauds = 3.44%)

| Metric | Value |
|---|---:|
| ROC-AUC | {num("roc_auc")} |
| PR-AUC | {num("pr_auc")} |
| F1 @0.5 | {num("f1")} |
| Precision @0.5 | {num("precision")} |
| Recall @0.5 | {num("recall")} |
| MCC @0.5 | {num("mcc")} |
| Brier | {num("brier_score", 6)} |
| ECE (10 bins) | {num("ece", 6)} |
| E3 reject rate | {pct("e3_reject_rate")} |
| E4 review rate | {pct("expected_review_rate")} |
| E5 approve rate | {pct("e5_approve_rate")} |
| Frauds caught (E3+E4) | {num("frauds_caught_pct", 2)}% |
| Frauds missed (E5 auto-approve) | {num("frauds_missed_pct", 2)}% |
| Coverage — legit / fraud | {pct("coverage_legit")} / {pct("coverage_fraud")} |
| Inference p95 (base pipeline) | {num("inference_p95_ms", 1)} ms |

## Decision rule (`budget_constrained`)

- E5 approve if calibrated `p ≤ t_low = {t_low:.4f}` (`approve_max_p`)
- E4 review if `t_low < p < t_high = {t_high:.4f}` → prediction set `{{legit, fraud}}`
- E3 reject if `p ≥ t_high` → prediction set `{{fraud}}` (`reject_min_p`)
- Equivalent config fields: `q_hat_legit = {config.q_hat_legit:.6f}`, `q_hat_fraud = {config.q_hat_fraud:.6f}`.
- **This is a budget-constrained risk band, NOT a standard high-confidence conformal coverage guarantee.**
  Standard Mondrian at 0.99 would send 88.94% of checkouts to review (and reject 1,100 legit rows);
  at 0.70 review is 5.16% but 27,830 legit rows are rejected. Backend/Product approved **option 1**
  (conditional on honest labeling): method `budget_constrained`, `confidence_level=null`, thresholds
  `p≤0.0790` approve / `0.0790<p<0.5094` review / `p≥0.5094` reject. Role 4 adopted the acceptable
  fallback for `billing_country`: keep the frozen artifact, document the `country:MISSING` review
  rate (see below), and use **US as the default/reference country** in standard checkout demo
  scenarios (non-US/unset remains selectable for the review-flow demo). Option 3 (richer servable
  velocity/card/device signals + app-specific calibration) is the required path before real-money use.

## Required slices (temporal test, budget policy)

- Cold start (`hasHistory=0`): 823 rows / 38 frauds; E4 6.80%, caught 16/38.
- Country `US`: 105,741 rows / 2,414 frauds; E4 4.87%, caught 516/2,414.
- Country `MISSING` (where unmatched non-US/MA maps): 11,945 rows / 1,613 frauds; E4 **44.10%**, caught 1,241/1,613.
  **Demo note:** keep `US` as the default/reference country in standard checkout scenarios; use
  non-US/unset deliberately to showcase analyst review. No backend/API change; app still sends
  `billingCountry` for analyst evidence only.
- Country `OTHER`: 422 rows / 37 frauds; E4 23.22%.
- Entity-disjoint robustness: PR-AUC 0.1790; budget E4 9.17%, fraud caught 1,388/2,951 (47.0%).

## Limitations (must be read with every result)

1. **Weak temporal model:** temporal test PR-AUC ~0.17 (random CV PR-AUC ~0.40; drift/generalization gap). The budget band misses ~56% of test frauds; not production-grade.
2. **Budget band is not conformal coverage:** it trades fraud coverage (43.7%) for E4 ≤10%; requires product sign-off and monitoring.
3. **Vesta → V3 domain shift:** trained on Vesta card-not-present traffic; the app is a simulated wallet checkout with different user/purchase distributions; no app fraud labels exist for recalibration.
4. **History proxy:** training uses `card1` as the buyer-history key, but `card1` behaves like an issuer/card-range cluster (mean prior count ~1,264, max 14,932 rows); serving `senderId` usually has 0–5 prior purchases. Cold-start/low-history behaviour is a required monitoring slice.
5. **Identity coverage shift:** 76% `DeviceType` / 80% `DeviceInfo` missing in training; the app may collect them more often; `userAgentFamily` is excluded and `DeviceInfo` is normalized to OS families.
6. **Country mapping caveat:** `addr2` is a Vesta numeric code; only US→87 is mapped; unmatched non-US (e.g. MA) → missing/null. The MISSING path has very high review under the budget band; consider dropping `billing_country` from the served feature set if demo calibration is unstable.
7. **No R5:** e-commerce has no near-drain rule; E1 account status/E2 degraded handling are Risk-owned and not simulated here.
8. **No real card data/PAN:** optional card metadata is simulated; only email domain is sent, never full addresses.

## Handoff

- Model artifact: `{config.model_name}` v{PACKAGE_VERSION} (joblib contains `IeeeCalibratedModel`: base pipeline + Platt calibrator, embedded config).
- Companion config: `uncertainty_config.json` (SHA-256 in MANIFEST).
- Serving path: contract request → `ml.ieee.preprocessing.contract_frame_from_request` → `build_ieee_features` → `model.predict_proba` → `prediction_set(config)`.
- Parity fixture: `parity_cases.json`; release asset `ieee-cis-fraud-detector-v1.0.0.zip`.
- PaySim `fraud-detector`, `ml-serving :8000`, `R1–R6` untouched.
"""


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", default=str(DEFAULT_CONFIG))
    parser.add_argument("--benchmark-config", default=str(DEFAULT_BENCHMARK_CONFIG))
    parser.add_argument("--model", default=str(DEFAULT_MODEL))
    parser.add_argument("--output-dir", default=str(DEFAULT_OUTPUT))
    parser.add_argument("--feature-list", default=str(FEATURE_LIST_SRC))
    parser.add_argument("--seed", type=int, default=SEED)
    args = parser.parse_args()

    config = IeeeUncertaintyConfig.load(resolve(args.config))
    config.validate()
    benchmark_config = yaml.safe_load(
        resolve(args.benchmark_config).read_text(encoding="utf-8")
    )
    xgb_params = dict(benchmark_config["models"]["xgb"]["params"])
    xgb_params.pop("n_jobs", None)
    xgb_params["n_jobs"] = -1

    df = load_ieee()
    (X_fit, y_fit), (X_cal, y_cal), (X_test, y_test) = temporal_feature_splits(df)
    n_cal = len(X_cal)
    i_prob = int(n_cal * 0.25)
    i_eval = int(n_cal * 0.35)
    X_prob, y_prob = X_cal.iloc[:i_prob].reset_index(drop=True), y_cal.iloc[:i_prob].reset_index(drop=True)
    X_pe, y_pe = X_cal.iloc[i_prob:i_eval].reset_index(drop=True), y_cal.iloc[i_prob:i_eval].reset_index(drop=True)
    X_conf, y_conf = X_cal.iloc[i_eval:].reset_index(drop=True), y_cal.iloc[i_eval:].reset_index(drop=True)

    estimator = XGBClassifier(**xgb_params, random_state=args.seed)
    pipeline = Pipeline(
        steps=[
            ("preprocessor", build_ieee_preprocessor("v3_optional")),
            ("classifier", estimator),
        ]
    )
    t0 = time.perf_counter()
    pipeline.fit(X_fit, y_fit)
    fit_seconds = time.perf_counter() - t0

    raw_prob = pipeline.predict_proba(X_prob)[:, 1]
    raw_eval = pipeline.predict_proba(X_pe)[:, 1]
    raw_conf = pipeline.predict_proba(X_conf)[:, 1]
    raw_test = pipeline.predict_proba(X_test)[:, 1]
    combined_raw = np.concatenate([raw_prob, raw_eval])
    combined_y = np.concatenate([y_prob.to_numpy(), y_pe.to_numpy()])
    calibrator = IeeeProbabilityCalibrator.fit(
        combined_raw, combined_y, config.calibration_method
    )
    cal_conf = calibrator.transform(raw_conf)
    cal_test = calibrator.transform(raw_test)

    # Verify P5 q-hats are reproducible from the deterministic fit.
    expected_budget = budget_thresholds(
        cal_conf,
        review_budget=config.review_budget,
        reject_budget=config.reject_budget,
    )
    for key in ("q_hat_legit", "q_hat_fraud"):
        if not np.isclose(expected_budget[key], getattr(config, key), atol=1e-5):
            raise AssertionError(
                f"Config {key}={getattr(config, key)} != reproduced {expected_budget[key]}"
            )

    calibrated_model = IeeeCalibratedModel(base_pipeline=pipeline, calibrator=calibrator)
    model_path = resolve(args.model)
    model_path.parent.mkdir(parents=True, exist_ok=True)
    artifact = {
        "model_name": config.model_name,
        "model_family": config.model_family,
        "package_version": PACKAGE_VERSION,
        "model": calibrated_model,
        "pipeline": pipeline,
        "calibrator": calibrator,
        "config": config.to_dict(),
    }
    joblib.dump(artifact, model_path)

    # Reload to verify serialization + parity.
    reloaded = joblib.load(model_path)
    reloaded_model: IeeeCalibratedModel = reloaded["model"]
    reloaded_config = IeeeUncertaintyConfig.from_dict(reloaded["config"])
    if compute_uncertainty_sha256(reloaded_config) != config.sha256():
        raise AssertionError("Embedded config SHA mismatch after reload")
    reloaded_probs = reloaded_model.predict_proba(X_test)
    if not np.allclose(reloaded_probs[:, 1], cal_test, atol=1e-12):
        raise AssertionError("Reloaded calibrated model probabilities differ from P5")

    output_dir = resolve(args.output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    generated_at = datetime.now(UTC).isoformat()

    # 1. Canonical config + metrics summary.
    config_out = output_dir / "uncertainty_config.json"
    config.save(config_out)
    metrics_summary = {
        "generated_at": generated_at,
        "model_name": config.model_name,
        "model_family": config.model_family,
        "package_version": PACKAGE_VERSION,
        "algorithm": config.algorithm,
        "feature_list_version": config.feature_list_version,
        "dataset_version": config.dataset_version,
        "settings": {
            "method": config.method,
            "confidence_level": config.confidence_level,
            "target_review_rate": config.target_review_rate,
            "review_budget": config.review_budget,
            "reject_budget": config.reject_budget,
            "q_hat_legit": config.q_hat_legit,
            "q_hat_fraud": config.q_hat_fraud,
            "t_low": 1.0 - config.q_hat_fraud,
            "t_high": config.q_hat_legit,
            "calibration_method": config.calibration_method,
        },
        "metrics_summary": config.metrics_summary,
        "features": {
            "feature_names": config.feature_names,
            "contract_features": config.contract_features,
            "derived_features": config.derived_features,
            "transformed_feature_names": config.transformed_feature_names,
        },
        "splits": {
            "fit": {"rows": int(len(X_fit)), "frauds": int(y_fit.sum())},
            "calibration": {"rows": int(len(X_cal)), "frauds": int(y_cal.sum())},
            "conformal_cal": {"rows": int(len(X_conf)), "frauds": int(y_conf.sum())},
            "test": {"rows": int(len(X_test)), "frauds": int(y_test.sum())},
        },
        "fit_seconds": float(fit_seconds),
        "eval_population": config.eval_population,
    }
    (output_dir / "metrics_summary.json").write_text(
        json.dumps(metrics_summary, indent=2) + "\n", encoding="utf-8"
    )

    # 2. Model card.
    (output_dir / "model_card.md").write_text(
        model_card(config, generated_at), encoding="utf-8"
    )

    # 3. Feature list copy.
    shutil.copyfile(resolve(args.feature_list), output_dir / "feature_list_v1_ieee.md")

    # 4. Parity cases (9 cases: approve/review/reject, cold start, non-US, nulls, unknown, anomaly, product S coverage).
    t_low, t_high = 1.0 - config.q_hat_fraud, config.q_hat_legit
    base_idx = np.arange(len(X_test))
    probs = cal_test
    y_arr = y_test.to_numpy()
    history = X_test["buyer_tx_count"].to_numpy()
    country = X_test["billing_country"].fillna("MISSING").astype(str).to_numpy()

    def pick(mask: np.ndarray, *, sort_key: np.ndarray | None = None) -> int:
        candidates = base_idx[mask]
        if len(candidates) == 0:
            raise RuntimeError("No test row matches parity-case selection criteria")
        if sort_key is not None:
            candidates = candidates[np.argsort(sort_key[candidates])]
        return int(candidates[0])

    approve_cold_idx = pick(
        (probs <= t_low) & (y_arr == 0) & (history == 0),
        sort_key=probs,
    )
    approve_history_idx = pick(
        (probs <= t_low) & (y_arr == 0) & (history > 0),
        sort_key=probs,
    )
    review_idx = pick(
        (probs > t_low) & (probs < t_high) & (country == "US"),
        sort_key=np.abs(probs - (t_low + t_high) / 2.0),
    )
    reject_idx = pick(
        (probs >= t_high),
        sort_key=-probs,
    )
    non_us_idx = pick(
        (country == "MISSING") & (probs > t_low) & (probs < t_high),
        sort_key=np.abs(probs - (t_low + t_high) / 2.0),
    )

    # Ensure real-row request reconstruction is exact.
    real_cases: list[tuple[str, int]] = [
        ("approve_cold_start_us", approve_cold_idx),
        ("approve_known_history_us", approve_history_idx),
        ("review_mid_risk_us", review_idx),
        ("reject_high_risk", reject_idx),
        ("review_non_us_missing_country", non_us_idx),
    ]
    cases: list[dict[str, Any]] = []
    request_counter = 0
    for name, idx in real_cases:
        row = X_test.iloc[idx]
        features = row_to_features(row)
        _assert_request_reproduces_row(features, row)
        request_counter += 1
        request_id = f"550e8400-e29b-41d4-a716-44665544{request_counter:04d}"
        expected = expected_response(features, calibrated_model, config)
        cases.append(
            {
                "name": name,
                "request": {
                    "schema_version": "1.0",
                    "request_id": request_id,
                    "features": features,
                },
                "expected": expected,
            }
        )

    synthetic_cases = [
        (
            "synthetic_all_optional_nulls",
            {
                "amount": 149.99,
                "product_code": "W",
                "billing_email_domain": "gmail.com",
                "billing_country": None,
                "device_type": None,
                "event_time": "2027-01-02T12:00:00Z",
                "card_network": None,
                "card_type": None,
                "billing_region": None,
                "device_info": None,
                "buyer_history": None,
            },
        ),
        (
            "synthetic_unknown_domain_region",
            {
                "amount": 89.5,
                "product_code": "R",
                "billing_email_domain": "brand-new-domain.example",
                "billing_country": "US",
                "device_type": "desktop",
                "event_time": "2027-01-02T14:00:00Z",
                "card_network": "visa",
                "card_type": "debit",
                "billing_region": "CA",
                "device_info": "Windows",
                "buyer_history": {
                    "tx_count": 0,
                    "tx_count_24h": 0,
                    "tx_count_7d": 0,
                    "days_since_prev_tx": None,
                    "mean_amount": None,
                    "has_history": False,
                },
            },
        ),
        (
            "synthetic_high_history_anomaly",
            {
                "amount": 899.99,
                "product_code": "C",
                "billing_email_domain": "outlook.com",
                "billing_country": "US",
                "device_type": "mobile",
                "event_time": "2027-01-02T03:00:00Z",
                "card_network": "discover",
                "card_type": "credit",
                "billing_region": "299",
                "device_info": "Android",
                "buyer_history": {
                    "tx_count": 5,
                    "tx_count_24h": 2,
                    "tx_count_7d": 5,
                    "days_since_prev_tx": 1.2,
                    "mean_amount": 45.0,
                    "has_history": True,
                },
            },
        ),
        (
            "synthetic_apparel_S",
            {
                "amount": 199.99,
                "product_code": "S",
                "billing_email_domain": "icloud.com",
                "billing_country": "US",
                "device_type": "mobile",
                "event_time": "2027-01-02T18:00:00Z",
                "card_network": "mastercard",
                "card_type": "debit",
                "billing_region": "325",
                "device_info": "iOS",
                "buyer_history": {
                    "tx_count": 0,
                    "tx_count_24h": 0,
                    "tx_count_7d": 0,
                    "days_since_prev_tx": None,
                    "mean_amount": None,
                    "has_history": False,
                },
            },
        ),
    ]
    for name, features in synthetic_cases:
        request_counter += 1
        request_id = f"550e8400-e29b-41d4-a716-44665544{request_counter:04d}"
        cases.append(
            {
                "name": name,
                "request": {
                    "schema_version": "1.0",
                    "request_id": request_id,
                    "features": features,
                },
                "expected": expected_response(features, calibrated_model, config),
            }
        )

    parity_payload = {
        "schema_version": "1.0",
        "model": config.model_name,
        "model_family": config.model_family,
        "package_version": PACKAGE_VERSION,
        "generated_at": generated_at,
        "policy": {
            "method": config.method,
            "t_low": t_low,
            "t_high": t_high,
            "q_hat_legit": config.q_hat_legit,
            "q_hat_fraud": config.q_hat_fraud,
        },
        "cases": cases,
    }
    parity_path = output_dir / "parity_cases.json"
    parity_path.write_text(json.dumps(parity_payload, indent=2) + "\n", encoding="utf-8")

    # Verify parity fixture against the reloaded artifact.
    for case in cases:
        actual = expected_response(case["request"]["features"], reloaded_model, reloaded_config)
        expected = case["expected"]
        if actual["prediction_set"] != expected["prediction_set"]:
            raise AssertionError(f"Parity set mismatch for {case['name']}: {actual} != {expected}")
        if abs(actual["fraud_probability"] - expected["fraud_probability"]) > 1e-6:
            raise AssertionError(f"Parity probability mismatch for {case['name']}: {actual} != {expected}")
        if actual["action"] != expected["action"]:
            raise AssertionError(f"Parity action mismatch for {case['name']}: {actual} != {expected}")

    # 5. Manifest (with hashes).
    def _sha(path: Path) -> str:
        return hashlib.sha256(path.read_bytes()).hexdigest()

    files = [
        "uncertainty_config.json",
        "metrics_summary.json",
        "model_card.md",
        "parity_cases.json",
        "feature_list_v1_ieee.md",
    ]
    manifest = {
        "generated_at": generated_at,
        "model_name": config.model_name,
        "model_family": config.model_family,
        "package_version": PACKAGE_VERSION,
        "model_path": str(model_path.relative_to(REPO_ROOT)),
        "model_sha256": _sha(model_path),
        "uncertainty_config_sha256": _sha(config_out),
        "parity_cases_sha256": _sha(parity_path),
        "files": files,
        "feature_list_version": config.feature_list_version,
        "dataset_version": config.dataset_version,
        "data_source": IEEE_DATA_SOURCE,
        "eval_population": config.eval_population,
        "method": config.method,
        "q_hat_legit": config.q_hat_legit,
        "q_hat_fraud": config.q_hat_fraud,
        "target_review_rate": config.target_review_rate,
        "calibration_method": config.calibration_method,
        "python": "3.11",
        "pins": {
            "numpy": "1.26.4",
            "pandas": "2.2.3",
            "scipy": "1.14.1",
            "scikit-learn": "1.6.1",
            "xgboost": "2.1.4",
            "joblib": "1.4.2",
        },
    }
    (output_dir / "MANIFEST.json").write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
    )
    print(
        json.dumps(
            {
                "model": str(model_path),
                "output_dir": str(output_dir),
                "cases": len(cases),
                "manifest": manifest,
                "parity_cases": [
                    {
                        "name": c["name"],
                        "expected": c["expected"],
                    }
                    for c in cases
                ],
            },
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
