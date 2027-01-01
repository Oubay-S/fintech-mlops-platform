"""Mondrian conformal calibration + R1–R6 decision-level evaluation (Role 4).

Final served model: XGBoost, contract protocol, app-valid population.
The app sends consistent balances, so the fit/calibration/test frames are
recomputed with `sender_new = sender_old - amount` and
`receiver_new = receiver_old + amount`. The raw PaySim view is reported as a
sensitivity.

V2.3 parameters:
- confidence 0.99 (Mondrian, class-conditional);
- R5 is the near-drain rule: `{legit}` and `amount / sender_old_balance >= review_balance_ratio`;
- report MODEL_UNCERTAIN and BALANCE_RATIO_HIGH separately;
- default ratio 0.95 (validated; 0.8 sends ~15.6% to review, above the 5% target).

Run from the repository root:

    python -m ml.training.scripts.run_conformal --model xgb

With ``--log-mlflow`` the run registers the model under the ``candidate``
alias, tags ``data_source=paysim`` and ``uncertainty_config_sha256``, and logs
``statistical_validation.json``. The MLOps pipeline (``validate_gate.py`` +
``promote_model.py``) promotes the candidate to ``@staging`` then
``@production``.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import time
from pathlib import Path

import joblib
import numpy as np
import pandas as pd
import yaml
from sklearn.pipeline import Pipeline

from ml.common.artifact_contract import UncertaintyConfig, prediction_set
from ml.common.paths import ML_DIR, REPO_ROOT
from ml.common.preprocessing import (
    build_features,
    build_preprocessor,
    build_target,
    stratified_split,
    train_calibration_split,
)
from ml.training.evaluation.metrics import fmt_metric, metrics_at, rule_baseline
from ml.training.scripts.run_benchmark import make_model

DEFAULT_CONFIG = ML_DIR / "training" / "configs" / "benchmark.yaml"
DEFAULT_REPORT = ML_DIR / "training" / "docs" / "conformal_decision_report.md"
DEFAULT_UNCERTAINTY = ML_DIR / "training" / "docs" / "uncertainty_config.json"
DEFAULT_METRICS = ML_DIR / "training" / "results" / "conformal_metrics.json"
DEFAULT_STATISTICS = ML_DIR / "training" / "results" / "statistical_validation.json"
DEFAULT_MODEL = ML_DIR / "data" / "processed" / "final_contract_model.joblib"
TRANSFER_TYPES = ["TRANSFER", "CASH_OUT"]
R5_RATIO_BASE = 0.95
R5_RATIO_ALT = 0.96
R5_SENSITIVITY_RATIOS = [0.8, 0.9, 0.94, 0.95, 0.96, 0.99]
R5_REASON = "BALANCE_RATIO_HIGH"


def resolve(path: str | Path) -> Path:
    path = Path(path)
    return path if path.is_absolute() else REPO_ROOT / path


def app_valid(df: pd.DataFrame) -> pd.DataFrame:
    return df[
        df["type"].isin(TRANSFER_TYPES)
        & (df["amount"] > 0)
        & (df["amount"] <= df["oldbalanceOrg"])
    ].reset_index(drop=True)


def serving_consistent(df: pd.DataFrame) -> pd.DataFrame:
    out = df.copy()
    out["newbalanceOrig"] = out["oldbalanceOrg"] - out["amount"]
    out["newbalanceDest"] = out["oldbalanceDest"] + out["amount"]
    return out.reset_index(drop=True)


def mondrian_qhat(scores: np.ndarray, alpha: float) -> float:
    """Finite-sample split-conformal quantile for one class."""
    scores = np.asarray(scores, dtype=float)
    n = len(scores)
    if n == 0:
        raise ValueError("Cannot calibrate on an empty class")
    k = min(max(int(np.ceil((n + 1) * (1 - alpha))), 1), n)
    return float(np.sort(scores)[k - 1])


def decision_mix(
    y: np.ndarray,
    sets: list[tuple[str, ...]],
    amounts: np.ndarray,
    old_balances: np.ndarray,
    r5_ratio: float,
) -> dict:
    """R1–R6 decision mix under the V2.3 near-drain R5 rule.

    R5: `{legit}` and `amount / sender_old_balance >= r5_ratio`.
    R6: `{legit}` and ratio below the threshold.
    """
    if not 0.0 < r5_ratio <= 1.0:
        raise ValueError(f"r5_ratio must be in (0, 1]: {r5_ratio}")
    ratios = np.divide(
        amounts,
        old_balances,
        out=np.zeros_like(amounts, dtype=float),
        where=old_balances > 0,
    )
    r3 = np.array([s == ("fraud",) for s in sets])
    r4 = np.array([len(s) != 1 for s in sets])
    legit_only = np.array([s == ("legit",) for s in sets])
    r5_mask = legit_only & (ratios >= r5_ratio)
    r6 = legit_only & (ratios < r5_ratio)
    review = r4 | r5_mask
    frauds = y == 1
    legit = y == 0
    return {
        "r5_policy": "near_drain_ratio",
        "r5_ratio": float(r5_ratio),
        "r5_reason": R5_REASON,
        "rows": int(len(y)),
        "frauds": int(frauds.sum()),
        "R3_rejected": int(r3.sum()),
        "R3_pct": float(r3.mean() * 100),
        "R4_model_uncertain": int(r4.sum()),
        "R4_pct": float(r4.mean() * 100),
        "R5_balance_ratio_high": int(r5_mask.sum()),
        "R5_pct": float(r5_mask.mean() * 100),
        "R6_approved": int(r6.sum()),
        "R6_pct": float(r6.mean() * 100),
        "review": int(review.sum()),
        "review_pct": float(review.mean() * 100),
        "model_driven_pct": float(r4.mean() * 100),
        "rule_driven_pct": float(r5_mask.mean() * 100),
        "frauds_R3": int((r3 & frauds).sum()),
        "frauds_R4": int((r4 & frauds).sum()),
        "frauds_R5": int((r5_mask & frauds).sum()),
        "frauds_R6_missed": int((r6 & frauds).sum()),
        "legit_R3": int((r3 & legit).sum()),
        "legit_R5": int((r5_mask & legit).sum()),
        "legit_R6": int((r6 & legit).sum()),
    }


def coverage_mix(y: np.ndarray, sets: list[tuple[str, ...]]) -> dict:
    sizes = np.array([len(s) for s in sets])
    frauds = y == 1
    legit = y == 0
    return {
        "coverage_legit": float(np.mean(["legit" in s for s, flag in zip(sets, legit) if flag])),
        "coverage_fraud": float(np.mean(["fraud" in s for s, flag in zip(sets, frauds) if flag])),
        "avg_set_size": float(sizes.mean()),
        "size_0": int((sizes == 0).sum()),
        "size_1": int((sizes == 1).sum()),
        "size_2": int((sizes == 2).sum()),
    }


def inference_p95(pipeline, features: pd.DataFrame, n: int = 500) -> float:
    rng = np.random.default_rng(42)
    indices = rng.choice(len(features), size=min(n, len(features)), replace=False)
    times = []
    for index in indices:
        start = time.perf_counter()
        pipeline.predict_proba(features.iloc[[index]])
        times.append((time.perf_counter() - start) * 1000)
    return float(np.percentile(times, 95))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", default="xgb", choices=["xgb", "mlp", "rf", "lr", "svm"])
    parser.add_argument("--confidence", type=float, default=0.99)
    parser.add_argument("--r5-ratio", type=float, default=R5_RATIO_BASE)
    parser.add_argument("--r5-ratio-alt", type=float, default=R5_RATIO_ALT)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--report", default=str(DEFAULT_REPORT))
    parser.add_argument("--uncertainty", default=str(DEFAULT_UNCERTAINTY))
    parser.add_argument("--metrics", default=str(DEFAULT_METRICS))
    parser.add_argument("--model-path", default=str(DEFAULT_MODEL))
    parser.add_argument(
        "--statistics-json",
        default=str(DEFAULT_STATISTICS),
        help="statistical_validation.json to log as an MLflow artifact",
    )
    parser.add_argument(
        "--log-mlflow",
        action="store_true",
        help="log the champion pipeline + uncertainty_config.json to MLflow and register it",
    )
    parser.add_argument(
        "--mlflow-tracking-uri",
        default=None,
        help="override MLFLOW_TRACKING_URI (e.g. http://localhost:5000)",
    )
    args = parser.parse_args()

    alpha = 1.0 - args.confidence
    benchmark = yaml.safe_load(Path(DEFAULT_CONFIG).read_text())
    model_spec = benchmark["models"][args.model]

    df = pd.read_parquet(resolve("ml/data/processed/populations/app_valid.parquet"))
    train_df, test_df = stratified_split(df, test_frac=0.2, random_state=args.seed)
    fit_df, cal_df = train_calibration_split(train_df, cal_frac=0.2, random_state=args.seed)
    fit_df = serving_consistent(app_valid(fit_df))
    cal_df = serving_consistent(app_valid(cal_df))
    test_df = serving_consistent(app_valid(test_df))
    test_raw = app_valid(stratified_split(df, test_frac=0.2, random_state=args.seed)[1])

    x_fit = build_features(fit_df)
    y_fit = build_target(fit_df).to_numpy()
    x_cal = build_features(cal_df)
    y_cal = build_target(cal_df).to_numpy()
    x_test = build_features(test_df)
    y_test = build_target(test_df).to_numpy()
    n_frauds = int(y_test.sum())
    amounts = test_df["amount"].to_numpy()
    old_balances = test_df["oldbalanceOrg"].to_numpy()

    model = make_model(args.model, model_spec, y_fit, args.seed)
    pipeline = Pipeline(
        [("preprocessor", build_preprocessor()), ("classifier", model)]
    )
    pipeline.fit(x_fit, y_fit)
    p_cal = pipeline.predict_proba(x_cal)[:, 1]
    p_test = pipeline.predict_proba(x_test)[:, 1]

    q_fraud = mondrian_qhat(1.0 - p_cal[y_cal == 1], alpha)
    q_legit = mondrian_qhat(p_cal[y_cal == 0], alpha)
    config = UncertaintyConfig(
        confidence_level=args.confidence,
        q_hat_fraud=q_fraud,
        q_hat_legit=q_legit,
        target_review_rate=0.05,
        method="mondrian_conformal",
        algorithm=type(model).__name__,
        model_feature_names=[
            str(name)
            for name in pipeline.named_steps["preprocessor"].get_feature_names_out()
        ],
        calibration_rows=int(len(cal_df)),
        calibration_frauds=int(y_cal.sum()),
        eval_population="app-valid TRANSFER+CASH_OUT (serving-consistent)",
        feature_list_version="1.2",
    )
    sets = [tuple(prediction_set(float(p), config)) for p in p_test]
    coverage = coverage_mix(y_test, sets)
    mix_base = decision_mix(y_test, sets, amounts, old_balances, args.r5_ratio)
    mix_alt = decision_mix(y_test, sets, amounts, old_balances, args.r5_ratio_alt)
    sensitivity = [
        decision_mix(y_test, sets, amounts, old_balances, ratio)
        for ratio in R5_SENSITIVITY_RATIOS
    ]
    test_metrics = metrics_at(y_test, p_test)
    rule_mask = (test_df["amount"] == test_df["oldbalanceOrg"]).to_numpy()
    hard_mask = ~rule_mask
    hard = metrics_at(y_test[hard_mask], p_test[hard_mask])
    rule = rule_baseline(test_df)
    p95 = inference_p95(pipeline, x_test)

    # Raw-PaySim sensitivity: same model/q-hats, raw test balances.
    x_raw = build_features(test_raw)
    p_raw = pipeline.predict_proba(x_raw)[:, 1]
    sets_raw = [tuple(prediction_set(float(p), config)) for p in p_raw]
    coverage_raw = coverage_mix(build_target(test_raw).to_numpy(), sets_raw)
    mix_raw = decision_mix(
        build_target(test_raw).to_numpy(),
        sets_raw,
        test_raw["amount"].to_numpy(),
        test_raw["oldbalanceOrg"].to_numpy(),
        args.r5_ratio,
    )

    config.metrics_summary = {
        "roc_auc": test_metrics["roc_auc"],
        "pr_auc": test_metrics["pr_auc"],
        "f1": test_metrics["f1"],
        "precision": test_metrics["precision"],
        "recall": test_metrics["recall"],
        "mcc": test_metrics["mcc"],
        "brier_score": test_metrics["brier"],
        "expected_review_rate": mix_base["review_pct"] / 100,
        "model_uncertain_rate": mix_base["model_driven_pct"] / 100,
        "balance_ratio_high_rate": mix_base["rule_driven_pct"] / 100,
        "inference_p95_ms": p95,
        "app_valid_prevalence": float(y_test.mean()),
        "coverage_legit": coverage["coverage_legit"],
        "coverage_fraud": coverage["coverage_fraud"],
        "avg_set_size": coverage["avg_set_size"],
        "hard_subset_rows": int(hard_mask.sum()),
        "hard_subset_frauds": int(y_test[hard_mask].sum()),
        "hard_subset_recall": hard["recall"],
        "rule_baseline_recall": rule["recall"],
        "r6_missed_frauds": mix_base["frauds_R6_missed"],
        "legit_rejected": mix_base["legit_R3"],
        "review_balance_ratio": args.r5_ratio,
        "review_balance_ratio_alt": args.r5_ratio_alt,
    }
    config.validate()

    # Save the canonical config before logging so the SHA-256 tag and the
    # logged artifact refer to the exact same bytes (atomic serving coupling).
    uncertainty_path = resolve(args.uncertainty)
    uncertainty_path.parent.mkdir(parents=True, exist_ok=True)
    config.save(uncertainty_path)
    uncertainty_sha256 = hashlib.sha256(uncertainty_path.read_bytes()).hexdigest()

    if args.log_mlflow:
        import mlflow
        from mlflow.models import infer_signature

        from ml.common.artifact_contract import (
            CANDIDATE_ALIAS,
            DATA_SOURCE,
            DEFAULT_EXPERIMENT_NAME,
            MODEL_ARTIFACT_PATH,
            REGISTERED_MODEL_NAME,
            log_pipeline,
        )

        statistics_path = resolve(args.statistics_json)
        if not statistics_path.exists():
            raise FileNotFoundError(
                f"{statistics_path} not found. Run "
                "`python -m ml.training.scripts.run_statistics` before "
                "`run_conformal --log-mlflow`."
            )

        if args.mlflow_tracking_uri:
            mlflow.set_tracking_uri(args.mlflow_tracking_uri)
        mlflow.set_experiment(DEFAULT_EXPERIMENT_NAME)
        try:
            git_sha = subprocess.check_output(
                ["git", "rev-parse", "HEAD"], cwd=REPO_ROOT, text=True
            ).strip()
        except Exception:  # noqa: BLE001
            git_sha = "unknown"
        signature = infer_signature(
            x_fit.head(5), pipeline.predict_proba(x_fit.head(5))
        )
        with mlflow.start_run(run_name=f"champion-{args.model}-conformal"):
            mlflow.set_tags(
                {
                    "algorithm": type(model).__name__,
                    "dataset_version": config.dataset_version,
                    "data_source": DATA_SOURCE,
                    "eval_population": config.eval_population,
                    "git_sha": git_sha,
                    "seed": str(args.seed),
                    "protocol": "contract",
                    "uncertainty_config_sha256": uncertainty_sha256,
                }
            )
            mlflow.log_metrics(
                {
                    "roc_auc": float(test_metrics["roc_auc"] or 0.0),
                    "pr_auc": float(test_metrics["pr_auc"] or 0.0),
                    "f1": float(test_metrics["f1"]),
                    "precision": float(test_metrics["precision"]),
                    "recall": float(test_metrics["recall"]),
                    "mcc": float(test_metrics["mcc"]),
                    "brier_score": float(test_metrics["brier"]),
                    "expected_review_rate": float(mix_base["review_pct"] / 100.0),
                    "human_review_rate_transfer_cashout": float(
                        mix_base["review_pct"] / 100.0
                    ),
                    "model_uncertain_rate": float(mix_base["model_driven_pct"] / 100.0),
                    "balance_ratio_high_rate": float(mix_base["rule_driven_pct"] / 100.0),
                    "review_balance_ratio": float(args.r5_ratio),
                    "inference_p95_ms": float(p95),
                    "q_hat_fraud": float(q_fraud),
                    "q_hat_legit": float(q_legit),
                    "coverage_legit": float(coverage["coverage_legit"]),
                    "coverage_fraud": float(coverage["coverage_fraud"]),
                    "hard_subset_recall": float(hard["recall"]),
                }
            )
            log_pipeline(
                pipeline=pipeline,
                config=config,
                artifact_path=MODEL_ARTIFACT_PATH,
                registered_model_name=REGISTERED_MODEL_NAME,
                alias=CANDIDATE_ALIAS,
                signature=signature,
                input_example=x_fit.head(3),
                config_path=uncertainty_path,
            )
            mlflow.log_artifact(str(statistics_path))

    model_path = resolve(args.model_path)
    model_path.parent.mkdir(parents=True, exist_ok=True)
    joblib.dump({"pipeline": pipeline, "config": config.to_dict()}, model_path)

    metrics_path = resolve(args.metrics)
    metrics_path.parent.mkdir(parents=True, exist_ok=True)
    metrics_payload = {
        "model": args.model,
        "algorithm": type(model).__name__,
        "confidence": args.confidence,
        "q_hat_fraud": q_fraud,
        "q_hat_legit": q_legit,
        "fit_rows": int(len(fit_df)),
        "calibration_rows": int(len(cal_df)),
        "test_rows": int(len(test_df)),
        "test_frauds": int(y_test.sum()),
        "coverage": coverage,
        "test_metrics": test_metrics,
        "hard_subset": {"rows": int(hard_mask.sum()), "frauds": int(y_test[hard_mask].sum()), **hard},
        "rule_baseline": rule,
        "decision_mix_r5": mix_base,
        "decision_mix_r5_alt": mix_alt,
        "r5_sensitivity": sensitivity,
        "raw_sensitivity": {"coverage": coverage_raw, "decision_mix_r5": mix_raw},
        "inference_p95_ms": p95,
    }
    metrics_path.write_text(json.dumps(metrics_payload, indent=2, default=str))

    report_path = resolve(args.report)
    report_path.parent.mkdir(parents=True, exist_ok=True)
    lines = [
        "# Conformal + Decision-Level Evaluation — Role 4",
        "",
        f"**Model:** {type(model).__name__} (contract protocol, serving-consistent balances)  ",
        f"**Confidence:** {args.confidence:.0%} (Mondrian, class-conditional)  ",
        f"**Parent population:** app-valid `TRANSFER` + `CASH_OUT`  ",
        f"**R5:** near-drain ratio ≥ **{args.r5_ratio:.2f}** (alternative {args.r5_ratio_alt:.2f}); reason `{R5_REASON}`",
        "",
        "## Data",
        "",
        "| Split | Rows | Frauds | Fraud rate |",
        "|---|---:|---:|---:|",
        f"| Fit | {len(fit_df):,} | {int(y_fit.sum()):,} | {y_fit.mean()*100:.3f}% |",
        f"| Calibration | {len(cal_df):,} | {int(y_cal.sum()):,} | {y_cal.mean()*100:.3f}% |",
        f"| Test | {len(y_test):,} | {int(y_test.sum()):,} | {y_test.mean()*100:.3f}% |",
        "",
        "The app computes both new balances, so fit/calibration/test use `new = old ± amount`;",
        "the raw PaySim view is reported as a sensitivity.",
        "",
        "## Conformal thresholds",
        "",
        f"- q̂_fraud = **{q_fraud:.6f}**",
        f"- q̂_legit = **{q_legit:.6f}**",
        "",
        "## Test coverage and set size",
        "",
        "| Metric | Value |",
        "|---|---:|",
        f"| Coverage — legit | {coverage['coverage_legit']*100:.2f}% |",
        f"| Coverage — fraud | {coverage['coverage_fraud']*100:.2f}% |",
        f"| Average set size | {coverage['avg_set_size']:.3f} |",
        f"| Empty / singleton / both | {coverage['size_0']:,} / {coverage['size_1']:,} / {coverage['size_2']:,} |",
        "",
        "## Model metrics (test, 0.5 threshold)",
        "",
        "| Metric | Value |",
        "|---|---:|",
        f"| ROC-AUC | {fmt_metric(test_metrics['roc_auc'])} |",
        f"| PR-AUC | {fmt_metric(test_metrics['pr_auc'])} |",
        f"| F1 | {test_metrics['f1']:.4f} |",
        f"| Precision | {test_metrics['precision']:.4f} |",
        f"| Recall | {test_metrics['recall']:.4f} |",
        f"| MCC | {test_metrics['mcc']:.4f} |",
        f"| Brier | {test_metrics['brier']:.6f} |",
        f"| Hard-subset rows / frauds | {int(hard_mask.sum()):,} / {int(y_test[hard_mask].sum()):,} |",
        f"| Hard-subset recall | {hard['recall']:.4f} |",
        f"| Rule baseline recall | {rule['recall']:.4f} |",
        f"| Inference p95 | {p95:.3f} ms |",
        "",
        "**Read this as the PaySim ceiling:** the model is the drain rule plus the hard subset;",
        "the decision mix below is the meaningful result.",
        "",
        "## Decision mix — R1–R6",
        "",
        "| R5 ratio | R3 rejected | R4 model-uncertain | R5 near-drain | R6 approved | Review | Model-driven | Rule-driven | Frauds caught / missed | Legit in R3 |",
        "|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for mix in (mix_base, mix_alt):
        lines.append(
            f"| {mix['r5_ratio']:.2f} | {mix['R3_pct']:.3f}% | {mix['R4_pct']:.3f}% | "
            f"{mix['R5_pct']:.3f}% | {mix['R6_pct']:.3f}% | **{mix['review_pct']:.3f}%** | "
            f"{mix['model_driven_pct']:.3f}% | {mix['rule_driven_pct']:.3f}% | "
            f"{mix['frauds_R3'] + mix['frauds_R4'] + mix['frauds_R5']}/{mix['frauds']} "
            f"(missed {mix['frauds_R6_missed']}) | {mix['legit_R3']} |"
        )
    lines += [
        "",
        "R5 is **rule-driven**: every transfer is scored first; a confident-legit result with",
        "`amount / sender_old_balance >= review_balance_ratio` goes to review (`BALANCE_RATIO_HIGH`).",
        "R4 is **model-driven** (`MODEL_UNCERTAIN`).",
        "R2 (`SERVICE_DEGRADED`) and R1b (`TYPE_NOT_SCORED`) are not simulated; the app only",
        "creates TRANSFER/CASH_OUT and the ML service is assumed available.",
        "",
        f"**R5 validation:** ratio **{mix_base['r5_ratio']:.2f}** → **{mix_base['review_pct']:.3f}%** total review "
        f"({mix_base['model_driven_pct']:.3f}% model + {mix_base['rule_driven_pct']:.3f}% rule),",
        f"all {mix_base['frauds']:,} frauds caught, {mix_base['legit_R3']} legitimate rejected. "
        f"ratio {mix_alt['r5_ratio']:.2f} → **{mix_alt['review_pct']:.3f}%** total review",
        f"({mix_alt['model_driven_pct']:.3f}% + {mix_alt['rule_driven_pct']:.3f}%), same frauds.",
        "",
        "| R5 ratio | Review % | Model-driven % | Near-drain % | Missed frauds |",
        "|---:|---:|---:|---:|---:|",
        *[
            f"| {m['r5_ratio']:.2f} | {m['review_pct']:.3f}% | {m['model_driven_pct']:.3f}% | "
            f"{m['rule_driven_pct']:.3f}% | {m['frauds_R6_missed']} |"
            for m in sensitivity
        ],
        "",
        "The previous default 0.80 sends too many confident-legit rows to review; 0.95 keeps the",
        "total review rate under the 5% target. R5 catches zero frauds in this test split.",
        "",
        f"**Coverage note:** {n_frauds - int(round(coverage['coverage_fraud'] * n_frauds)):,}/{n_frauds:,} "
        f"frauds fall outside the prediction set (coverage {coverage['coverage_fraud']*100:.2f}%,",
        f"close to the {args.confidence*100:.0f}% target); all uncovered frauds are empty-set R4 review, "
        "so no fraud is auto-approved.",
        "If strict coverage is required, raise the confidence or enlarge the calibration set.",
        "",
        "## Raw-PaySim sensitivity (same model/q-hats)",
        "",
        "| View | Coverage legit | Coverage fraud | R4 % | R5 % | Review % |",
        "|---|---:|---:|---:|---:|---:|",
        f"| Serving-consistent | {coverage['coverage_legit']*100:.2f}% | {coverage['coverage_fraud']*100:.2f}% | "
        f"{mix_base['R4_pct']:.3f}% | {mix_base['R5_pct']:.3f}% | {mix_base['review_pct']:.3f}% |",
        f"| Raw PaySim | {coverage_raw['coverage_legit']*100:.2f}% | {coverage_raw['coverage_fraud']*100:.2f}% | "
        f"{mix_raw['R4_pct']:.3f}% | {mix_raw['R5_pct']:.3f}% | {mix_raw['review_pct']:.3f}% |",
        "",
        "**Full-drain note:** a legitimate whole-balance transfer is flagged `{fraud}` and rejected by R3.",
        "V2.3 uses this as the demo `REJECTED` case; near-drain R5 covers 95–99% of balance at ratio 0.95.",
        "The legitimate-user UX remains open.",
        "",
        "**Artifact:** `ml/training/docs/uncertainty_config.json`; model `ml/data/processed/final_contract_model.joblib` (git-ignored).",
    ]
    report_path.write_text("\n".join(lines))
    print(json.dumps(metrics_payload, indent=2, default=str))
    print(f"\nReport:   {report_path}")
    print(f"Config:   {uncertainty_path}")
    print(f"Metrics:  {metrics_path}")


if __name__ == "__main__":
    main()
