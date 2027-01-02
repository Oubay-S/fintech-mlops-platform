"""P5 IEEE-CIS robustness: temporal + entity-disjoint conformal/policy (Role 4).

Evaluates the champion (`v3_optional` / XGBoost) on:
1. **Temporal** chronological 60/20/20 split (same protocol as P5 conformal).
2. **Entity-disjoint** 60/20/20 split by `card1` groups (no card overlap).

Both use probability calibration (isotonic/Platt selected on calibration-eval),
standard Mondrian conformal at 0.95/0.99 for reference, and the budget-
constrained risk band (E4 review budget <=10%, E3 reject budget <=0.5%, no R5).
Slices cover cold-start/history buckets and country buckets (`US`/`MISSING`/
`OTHER`/non-US) on the test split.

Outputs:
    ml/training/docs/ieee_robustness_report.md
    ml/training/results/ieee_robustness_metrics.json

Run from the repository root:

    python -m ml.training.scripts.run_ieee_robustness
"""
from __future__ import annotations

import argparse
import json
import time
from datetime import UTC, datetime
from pathlib import Path

import numpy as np
import pandas as pd
import yaml
from sklearn.pipeline import Pipeline
from xgboost import XGBClassifier

from ml.ieee.calibration import (
    IeeeProbabilityCalibrator,
    budget_thresholds,
    decision_mix,
    fit_calibrator_candidates,
    mondrian_q_hats,
)
from ml.ieee.data import load_ieee
from ml.ieee.evaluation import binary_metrics, expected_calibration_error
from ml.ieee.paths import DOCS_DIR, ML_DIR, REPO_ROOT, RESULTS_DIR
from ml.ieee.preprocessing import (
    build_ieee_features,
    build_ieee_preprocessor,
    history_bucket,
    temporal_feature_splits,
)
from ml.training.scripts.run_ieee_conformal import decision_slices

DEFAULT_CONFIG = ML_DIR / "training" / "configs" / "ieee_benchmark.yaml"
REPORT_PATH = DOCS_DIR / "ieee_robustness_report.md"
METRICS_PATH = RESULTS_DIR / "ieee_robustness_metrics.json"
REVIEW_BUDGET = 0.10
REJECT_BUDGET = 0.005


def resolve(path: str | Path) -> Path:
    path = Path(path)
    return path if path.is_absolute() else REPO_ROOT / path


def _fmt_pct(v: float) -> str:
    return f"{float(v):.2f}%"


def _md_table(rows: list[dict], columns: list[str], headers: list[str]) -> str:
    lines = [
        "| " + " | ".join(headers) + " |",
        "|" + "|".join(["---"] * len(headers)) + "|",
    ]
    for row in rows:
        cells = []
        for col in columns:
            value = row.get(col)
            if value is None:
                cells.append("n/a")
            elif isinstance(value, int):
                cells.append(f"{value:,}")
            elif isinstance(value, float):
                if col.endswith("_pct") or col.endswith("_rate"):
                    cells.append(f"{value:.2f}%")
                else:
                    cells.append(f"{value:.4f}")
            else:
                cells.append(str(value))
        lines.append("| " + " | ".join(cells) + " |")
    return "\n".join(lines)


def split_calibration(
    X_cal: pd.DataFrame, y_cal: pd.Series
) -> tuple[
    tuple[pd.DataFrame, pd.Series],
    tuple[pd.DataFrame, pd.Series],
    tuple[pd.DataFrame, pd.Series],
]:
    n = len(X_cal)
    i1 = int(n * 0.25)
    i2 = int(n * 0.35)
    return (
        (X_cal.iloc[:i1].reset_index(drop=True), y_cal.iloc[:i1].reset_index(drop=True)),
        (X_cal.iloc[i1:i2].reset_index(drop=True), y_cal.iloc[i1:i2].reset_index(drop=True)),
        (X_cal.iloc[i2:].reset_index(drop=True), y_cal.iloc[i2:].reset_index(drop=True)),
    )


def evaluate_split(
    *,
    split_name: str,
    X_fit: pd.DataFrame,
    y_fit: pd.Series,
    X_cal: pd.DataFrame,
    y_cal: pd.Series,
    X_test: pd.DataFrame,
    y_test: pd.Series,
    xgb_params: dict,
    seed: int,
) -> dict:
    (X_prob, y_prob), (X_pe, y_pe), (X_conf, y_conf) = split_calibration(X_cal, y_cal)

    estimator = XGBClassifier(**xgb_params, random_state=seed)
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

    best_method, candidates = fit_calibrator_candidates(
        raw_prob, y_prob.to_numpy(), raw_eval, y_pe.to_numpy()
    )
    combined_raw = np.concatenate([raw_prob, raw_eval])
    combined_y = np.concatenate([y_prob.to_numpy(), y_pe.to_numpy()])
    calibrator = IeeeProbabilityCalibrator.fit(combined_raw, combined_y, best_method)
    cal_conf = calibrator.transform(raw_conf)
    cal_test = calibrator.transform(raw_test)

    base_raw = binary_metrics(y_test.to_numpy(), raw_test)
    base_cal = binary_metrics(y_test.to_numpy(), cal_test)
    base_raw["ece"] = expected_calibration_error(y_test.to_numpy(), raw_test)
    base_cal["ece"] = expected_calibration_error(y_test.to_numpy(), cal_test)

    conformal_ref: dict[str, dict] = {}
    for confidence in (0.95, 0.99):
        q = mondrian_q_hats(y_conf.to_numpy(), cal_conf, confidence)
        mix = decision_mix(
            y_test.to_numpy(), cal_test, q["q_hat_legit"], q["q_hat_fraud"]
        )
        conformal_ref[str(confidence)] = {**q, **mix}

    budget = budget_thresholds(
        cal_conf, review_budget=REVIEW_BUDGET, reject_budget=REJECT_BUDGET
    )
    budget_test = decision_mix(
        y_test.to_numpy(), cal_test, budget["q_hat_legit"], budget["q_hat_fraud"]
    )
    slices_test = decision_slices(
        X_test,
        y_test.to_numpy(),
        cal_test,
        budget["q_hat_legit"],
        budget["q_hat_fraud"],
    )
    return {
        "split": split_name,
        "rows": {
            "fit": int(len(X_fit)),
            "calibration": int(len(X_cal)),
            "prob_fit": int(len(X_prob)),
            "prob_eval": int(len(X_pe)),
            "conformal_cal": int(len(X_conf)),
            "test": int(len(X_test)),
        },
        "fraud_rate": {
            "fit": float(y_fit.mean()),
            "calibration": float(y_cal.mean()),
            "test": float(y_test.mean()),
        },
        "fit_seconds": float(fit_seconds),
        "calibration_method": best_method,
        "calibration_candidates": {
            m: {"brier": v["brier"], "ece": v["ece"]}
            for m, v in candidates.items()
        },
        "base_test": {
            "raw": {
                "roc_auc": base_raw["roc_auc"],
                "pr_auc": base_raw["pr_auc"],
                "f1": base_raw["f1"],
                "precision": base_raw["precision"],
                "recall": base_raw["recall"],
                "mcc": base_raw["mcc"],
                "brier": base_raw["brier"],
                "ece": base_raw["ece"],
            },
            "calibrated": {
                "roc_auc": base_cal["roc_auc"],
                "pr_auc": base_cal["pr_auc"],
                "f1": base_cal["f1"],
                "precision": base_cal["precision"],
                "recall": base_cal["recall"],
                "mcc": base_cal["mcc"],
                "brier": base_cal["brier"],
                "ece": base_cal["ece"],
            },
        },
        "conformal_reference": conformal_ref,
        "budget": {
            **budget,
            "review_budget": REVIEW_BUDGET,
            "reject_budget": REJECT_BUDGET,
            "test": budget_test,
            "slices_test": slices_test,
        },
    }


def entity_disjoint_data(df: pd.DataFrame, seed: int):
    """Global causal PIT features then 60/20/20 split by card1 groups."""
    ordered = df.sort_values(["TransactionDT", "TransactionID"], kind="mergesort").reset_index(drop=True)
    features = build_ieee_features(ordered)
    groups = ordered["card1"].astype("string").fillna("__missing__").to_numpy()
    unique_groups = np.unique(groups)
    rng = np.random.default_rng(seed)
    rng.shuffle(unique_groups)
    n = len(unique_groups)
    fit_groups = set(unique_groups[: int(n * 0.6)].tolist())
    cal_groups = set(unique_groups[int(n * 0.6) : int(n * 0.8)].tolist())
    test_groups = set(unique_groups[int(n * 0.8) :].tolist())
    mask_fit = np.isin(groups, list(fit_groups))
    mask_cal = np.isin(groups, list(cal_groups))
    mask_test = np.isin(groups, list(test_groups))
    if (mask_fit & mask_cal).any() or (mask_fit & mask_test).any() or (mask_cal & mask_test).any():
        raise AssertionError("Entity groups overlap across splits")
    X_fit = features[mask_fit].reset_index(drop=True)
    y_fit = ordered.loc[mask_fit, "isFraud"].reset_index(drop=True)
    X_cal = features[mask_cal].reset_index(drop=True)
    y_cal = ordered.loc[mask_cal, "isFraud"].reset_index(drop=True)
    X_test = features[mask_test].reset_index(drop=True)
    y_test = ordered.loc[mask_test, "isFraud"].reset_index(drop=True)
    coverage = {
        "unique_card1_groups": int(n),
        "fit_groups": int(len(fit_groups)),
        "cal_groups": int(len(cal_groups)),
        "test_groups": int(len(test_groups)),
        "overlap_fit_cal": 0,
        "overlap_fit_test": 0,
        "overlap_cal_test": 0,
    }
    return (X_fit, y_fit), (X_cal, y_cal), (X_test, y_test), coverage


def render_report(summary: dict) -> str:
    temporal = summary["temporal"]
    entity = summary["entity_disjoint"]
    lines = [
        "# IEEE-CIS P5 Robustness Report — Temporal + Entity-Disjoint",
        "",
        f"**Generated:** {summary['generated_at']} · **Champion:** `v3_optional` / XGBoost · **Role 4, Part 2**",
        "",
        "## 1. Protocols",
        "",
        "- **Temporal:** chronological 60% fit / 20% calibration / 20% test (same as P5 conformal); calibration split further chronologically split 25/10/65 for probability-fit/eval/conformal.",
        "- **Entity-disjoint:** global causal PIT features, then 60/20/20 split by `card1` groups; no card1 overlap across fit/calibration/test. Calibration rows split chronologically 25/10/65.",
        "- Both use the same XGBoost config and calibration selection (Brier then ECE); standard Mondrian reference at 0.95/0.99 plus budget-constrained risk band (E4 ≤10%, E3 ≤0.5%, no R5).",
        "",
        "### Split sizes",
        "",
        "| Split | Fit rows | Cal rows | Test rows | Fit fraud | Cal fraud | Test fraud |",
        "|---|---:|---:|---:|---:|---:|---:|",
    ]
    for name, data in (("temporal", temporal), ("entity_disjoint", entity)):
        r = data["rows"]
        fr = data["fraud_rate"]
        lines.append(
            f"| {name} | {r['fit']:,} | {r['calibration']:,} | {r['test']:,} | "
            f"{_fmt_pct(fr['fit']*100)} | {_fmt_pct(fr['calibration']*100)} | {_fmt_pct(fr['test']*100)} |"
        )
    cov = summary.get("entity_coverage", {})
    lines += [
        "",
        f"Entity-disjoint groups: **{cov.get('unique_card1_groups', 0):,}** unique `card1`; fit/cal/test groups {cov.get('fit_groups', 0):,}/{cov.get('cal_groups', 0):,}/{cov.get('test_groups', 0):,}; overlap **0 / 0 / 0**.",
        "",
        "## 2. Base test performance",
        "",
        "| Split | Calibrator | ROC-AUC | PR-AUC | F1@0.5 | Precision | Recall | MCC | Brier | ECE |",
        "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for name, data in (("temporal", temporal), ("entity_disjoint", entity)):
        m = data["base_test"]["calibrated"]
        lines.append(
            f"| {name} | {data['calibration_method']} | {m['roc_auc']:.4f} | {m['pr_auc']:.4f} | "
            f"{m['f1']:.4f} | {m['precision']:.4f} | {m['recall']:.4f} | {m['mcc']:.4f} | "
            f"{m['brier']:.4f} | {m['ece']:.4f} |"
        )
    lines += [
        "",
        "## 3. Decision-level metrics — standard conformal reference vs budget risk band",
        "",
        "| Split | Policy | E3 reject | E4 review | E5 approve | Fraud caught | Fraud missed | Legit E3 rejected | Coverage legit | Coverage fraud |",
        "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for name, data in (("temporal", temporal), ("entity_disjoint", entity)):
        for conf in ("0.95", "0.99"):
            m = data["conformal_reference"][conf]
            lines.append(
                f"| {name} | conformal {conf} | {_fmt_pct(m['E3_pct'])} | {_fmt_pct(m['E4_pct'])} | "
                f"{_fmt_pct(m['E5_pct'])} | {m['frauds_caught']:,}/{m['frauds']:,} | "
                f"{m['frauds_E5_missed']:,} | {m['legit_E3_rejected']:,} | "
                f"{_fmt_pct(m['coverage_legit']*100)} | {_fmt_pct(m['coverage_fraud']*100)} |"
            )
        b = data["budget"]["test"]
        lines.append(
            f"| {name} | budget risk band | {_fmt_pct(b['E3_pct'])} | {_fmt_pct(b['E4_pct'])} | "
            f"{_fmt_pct(b['E5_pct'])} | {b['frauds_caught']:,}/{b['frauds']:,} | "
            f"{b['frauds_E5_missed']:,} | {b['legit_E3_rejected']:,} | "
            f"{_fmt_pct(b['coverage_legit']*100)} | {_fmt_pct(b['coverage_fraud']*100)} |"
        )
    lines += [
        "",
        "## 4. Budget risk-band slices (test) — cold-start/history and country",
        "",
    ]
    for name, data in (("temporal", temporal), ("entity_disjoint", entity)):
        lines += [
            f"### `{name}`",
            "",
            "| Slice | Rows | Frauds | Fraud rate | E3 reject | E4 review | E5 approve | Fraud caught | Missed fraud | Legit false reject | Coverage fraud |",
            "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
        ]
        for row in data["budget"]["slices_test"]:
            lines.append(
                f"| {row['name']} | {row['rows']:,} | {row['frauds']:,} | {_fmt_pct(row['fraud_rate_pct'])} | "
                f"{_fmt_pct(row['E3_reject_pct'])} | {_fmt_pct(row['E4_review_pct'])} | {_fmt_pct(row['E5_approve_pct'])} | "
                f"{row['frauds_caught']:,}/{row['frauds']:,} | {row['frauds_missed']:,} | {row['legit_false_reject']:,} | "
                f"{_fmt_pct(row['coverage_fraud_pct'])} |"
            )
        lines.append("")
    lines += [
        "## 5. Observations and limitations",
        "",
        "- **Temporal** is the realistic drift check (fraud rate differs across periods); **entity-disjoint** measures generalization to unseen card1 clusters (no card overlap).",
        "- Model strength remains the dominant limitation: temporal test PR-AUC ~0.17; standard conformal at high confidence yields huge E4 review rates; the budget risk band keeps E4 ≤10% but misses a large share of frauds (documented in P5 conformal report).",
        "- `card1` is an issuer/card-range cluster, not a single buyer; serving `senderId` has low history. Cold-start/history slices are reported above and must be re-checked in model monitoring.",
        "- Non-US/MISSING country path (e.g. MA) has elevated review/reject under the current feature; if demo calibration is unstable, drop `billing_country` from the served feature set (API unchanged) and document.",
        "- No R5 rule; V3 E1–E5 only. PaySim R1–R6 untouched.",
        "",
        "## 6. Artifacts",
        "",
        "- Metrics: `ml/training/results/ieee_robustness_metrics.json`.",
        "- Reproduce: `python -m ml.training.scripts.run_ieee_robustness`.",
        "",
    ]
    return "\n".join(lines)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", default=str(DEFAULT_CONFIG))
    parser.add_argument("--report", default=str(REPORT_PATH))
    parser.add_argument("--metrics", default=str(METRICS_PATH))
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()

    config = yaml.safe_load(Path(args.config).read_text(encoding="utf-8"))
    xgb_params = dict(config["models"]["xgb"]["params"])
    xgb_params.pop("n_jobs", None)
    xgb_params["n_jobs"] = -1

    df = load_ieee()
    print("evaluating temporal split...", flush=True)
    (Xf, yf), (Xc, yc), (Xt, yt) = temporal_feature_splits(df)
    temporal = evaluate_split(
        split_name="temporal",
        X_fit=Xf,
        y_fit=yf,
        X_cal=Xc,
        y_cal=yc,
        X_test=Xt,
        y_test=yt,
        xgb_params=xgb_params,
        seed=args.seed,
    )
    print(
        f"temporal test PR-AUC={temporal['base_test']['calibrated']['pr_auc']:.4f} "
        f"budget E4={temporal['budget']['test']['E4_pct']:.2f}%",
        flush=True,
    )

    print("evaluating entity-disjoint split...", flush=True)
    (Xf_e, yf_e), (Xc_e, yc_e), (Xt_e, yt_e), cov = entity_disjoint_data(df, args.seed)
    entity = evaluate_split(
        split_name="entity_disjoint",
        X_fit=Xf_e,
        y_fit=yf_e,
        X_cal=Xc_e,
        y_cal=yc_e,
        X_test=Xt_e,
        y_test=yt_e,
        xgb_params=xgb_params,
        seed=args.seed,
    )
    print(
        f"entity-disjoint test PR-AUC={entity['base_test']['calibrated']['pr_auc']:.4f} "
        f"budget E4={entity['budget']['test']['E4_pct']:.2f}%",
        flush=True,
    )

    summary = {
        "generated_at": datetime.now(UTC).isoformat(),
        "dataset": "ieee-cis",
        "champion": {"feature_set": "v3_optional", "model": "xgb"},
        "temporal": temporal,
        "entity_disjoint": entity,
        "entity_coverage": cov,
    }
    report_path = resolve(args.report)
    metrics_path = resolve(args.metrics)
    report_path.parent.mkdir(parents=True, exist_ok=True)
    metrics_path.parent.mkdir(parents=True, exist_ok=True)
    metrics_path.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    report_path.write_text(render_report(summary), encoding="utf-8")
    print(json.dumps({"report": str(report_path), "metrics": str(metrics_path)}, indent=2))


if __name__ == "__main__":
    main()
