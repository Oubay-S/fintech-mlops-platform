"""P5 IEEE-CIS probability calibration, conformal sweep and E1-E5 policy (Role 4).

Pipeline:
- fit champion (v3_optional / XGBoost from P4 config) on the fit split;
- split the chronological calibration split into probability-fit (25%),
  calibration-eval (10%) and conformal-calibration (65%);
- select isotonic vs Platt by Brier/ECE on calibration-eval, refit on
  probability-fit+eval, then evaluate on the untouched temporal test;
- sweep standard Mondrian split conformal confidence levels (0.50-0.99);
- build a budget-constrained calibrated risk band targeting E4 review <= 10%
  and E3 reject <= 0.5%, with full transparency that this is not a standard
  high-confidence conformal guarantee;
- simulate V3 E1-E5 (no R5), including cold-start/history and country slices;
- write the IEEE uncertainty config draft consumed by P6 packaging.

Outputs:
    ml/training/docs/ieee_conformal_decision_report.md
    ml/training/results/ieee_conformal_metrics.json
    ml/training/docs/uncertainty_config_ieee.json
    ml/training/docs/figures/ieee_conformal_{calibration,tradeoff}.png

Run from the repository root:

    python -m ml.training.scripts.run_ieee_conformal
"""
from __future__ import annotations

import argparse
import json
import time
from datetime import UTC, datetime
from pathlib import Path

import matplotlib

matplotlib.use("Agg")

import matplotlib.pyplot as plt
import numpy as np
import pandas as pd
import yaml
from sklearn.metrics import brier_score_loss
from sklearn.pipeline import Pipeline
from xgboost import XGBClassifier

from ml.ieee.artifact_contract import (
    IEEE_DATASET_VERSION,
    IEEE_FEATURE_LIST_VERSION,
    IeeeUncertaintyConfig,
)
from ml.ieee.calibration import (
    IeeeProbabilityCalibrator,
    budget_thresholds,
    decision_mix,
    fit_calibrator_candidates,
    mondrian_q_hats,
)
from ml.ieee.data import load_ieee
from ml.ieee.evaluation import (
    binary_metrics,
    calibration_bins,
    expected_calibration_error,
    inference_latency_ms,
)
from ml.ieee.paths import DOCS_DIR, FIGURES_DIR, ML_DIR, REPO_ROOT, RESULTS_DIR
from ml.ieee.preprocessing import (
    FEATURE_SETS,
    build_ieee_preprocessor,
    history_bucket,
    temporal_feature_splits,
)
from ml.ieee.schema import CONTRACT_FEATURES, DERIVED_FEATURES, FEATURE_COLUMNS

DEFAULT_CONFIG = ML_DIR / "training" / "configs" / "ieee_benchmark.yaml"
REPORT_PATH = DOCS_DIR / "ieee_conformal_decision_report.md"
METRICS_PATH = RESULTS_DIR / "ieee_conformal_metrics.json"
CONFIG_PATH = DOCS_DIR / "uncertainty_config_ieee.json"
SWEEP_CONFIDENCES = [0.50, 0.60, 0.70, 0.75, 0.80, 0.85, 0.90, 0.95, 0.99]
REVIEW_BUDGET = 0.10
REJECT_BUDGET = 0.005


def resolve(path: str | Path) -> Path:
    path = Path(path)
    return path if path.is_absolute() else REPO_ROOT / path


def _fmt_pct(value: float) -> str:
    return f"{float(value):.2f}%"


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
            elif isinstance(value, bool):
                cells.append(str(value))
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


def decision_slices(
    features: pd.DataFrame,
    y_true: np.ndarray,
    probs: np.ndarray,
    q_legit: float,
    q_fraud: float,
) -> list[dict]:
    masks: dict[str, np.ndarray] = {}
    buckets = history_bucket(features["buyer_tx_count"]).astype(str)
    for label in ["cold_start", "1_prior", "2_5", "6_20", "21_plus"]:
        masks[f"history:{label}"] = (buckets == label).to_numpy()
    countries = features["billing_country"].fillna("MISSING").astype(str)
    for label in ["US", "MISSING", "OTHER"]:
        masks[f"country:{label}"] = (countries == label).to_numpy()
    masks["country:non_us_or_missing"] = countries.isin(["MISSING", "OTHER"]).to_numpy()

    rows: list[dict] = []
    for name, mask in masks.items():
        if not mask.any():
            continue
        y = y_true[mask]
        p = probs[mask]
        mix = decision_mix(y, p, q_legit, q_fraud)
        rows.append(
            {
                "name": name,
                "rows": int(mask.sum()),
                "frauds": int(y.sum()),
                "fraud_rate_pct": float(y.mean() * 100.0) if len(y) else 0.0,
                "E3_reject_pct": mix["E3_pct"],
                "E4_review_pct": mix["E4_pct"],
                "E5_approve_pct": mix["E5_pct"],
                "frauds_caught": mix["frauds_caught"],
                "frauds_missed": mix["frauds_E5_missed"],
                "frauds_missed_pct": mix["frauds_missed_pct"],
                "legit_false_reject": mix["legit_E3_rejected"],
                "coverage_legit_pct": mix["coverage_legit"] * 100.0,
                "coverage_fraud_pct": mix["coverage_fraud"] * 100.0,
            }
        )
    return rows


def save_figures(
    *,
    y_test: np.ndarray,
    raw_test: np.ndarray,
    calibrated_test: np.ndarray,
    sweep_rows: list[dict],
    budget_test: dict,
    fig_dir: Path,
) -> list[str]:
    fig_dir.mkdir(parents=True, exist_ok=True)
    saved: list[str] = []

    fig, ax = plt.subplots(figsize=(6, 4.5))
    ax.plot([0, 1], [0, 1], linestyle=":", color="#666666", label="perfect")
    for name, probs, color in (
        ("raw XGB", raw_test, "#2563EB"),
        ("calibrated", calibrated_test, "#DC2626"),
    ):
        bins = calibration_bins(y_test, probs, n_bins=10)
        ax.plot(
            [b["mean_predicted"] for b in bins],
            [b["observed_rate"] for b in bins],
            marker="o",
            color=color,
            label=name,
        )
    ax.set_xlabel("Mean predicted fraud probability")
    ax.set_ylabel("Observed fraud rate")
    ax.set_title("IEEE-CIS P5 calibration — temporal test")
    ax.grid(alpha=0.25)
    ax.legend(fontsize=8)
    fig.tight_layout()
    path = fig_dir / "ieee_conformal_calibration.png"
    fig.savefig(path, dpi=130)
    plt.close(fig)
    saved.append(path.name)

    fig, ax = plt.subplots(figsize=(7, 4.5))
    conf = [row["confidence"] for row in sweep_rows]
    ax.plot(conf, [row["E4_pct"] for row in sweep_rows], marker="o", label="E4 review %")
    ax.plot(
        conf,
        [row["frauds_E5_missed"] / row["frauds"] * 100.0 for row in sweep_rows],
        marker="o",
        label="missed frauds % (E5)",
    )
    ax.plot(
        conf,
        [(1.0 - row["coverage_fraud"]) * 100.0 for row in sweep_rows],
        marker="o",
        label="1 - fraud set coverage %",
    )
    ax.axvline(0.90, linestyle="--", color="#888888", alpha=0.5)
    ax.set_xlabel("Mondrian conformal confidence")
    ax.set_ylabel("Percentage")
    ax.set_title("IEEE-CIS P5 — conformal review / missed-fraud trade-off")
    ax.grid(alpha=0.25)
    ax.legend(fontsize=8)
    fig.tight_layout()
    path = fig_dir / "ieee_conformal_tradeoff.png"
    fig.savefig(path, dpi=130)
    plt.close(fig)
    saved.append(path.name)
    return saved


def render_report(summary: dict) -> str:
    split = summary["splits"]
    lines = [
        "# IEEE-CIS P5 Calibration, Conformal Sweep & E1–E5 Decision Report",
        "",
        f"**Generated:** {summary['generated_at']} · **Champion:** `v3_optional` / **XGBoost** (from P4) · **Role 4, Part 2**",
        "",
        "## 1. Champion and protocol",
        "",
        "- Champion: **`v3_optional` / XGBoost**. P4 result: RF had slightly higher mean PR-AUC (0.3997 vs 0.3965) but the difference was not significant (Holm p=0.229); XGB had significantly better ROC-AUC (0.8687 vs 0.8598), trained on full data, and supports native `pred_contribs` explanations. This is documented in the model card/P6.",
        "- Temporal 60/20/20 split; calibration split further split chronologically into probability-fit (25%), calibration-eval (10%), conformal-calibration (65%). The final test split is untouched.",
        "- Probability calibration is fit on probability-fit, chosen on calibration-eval (Brier then ECE), refit on probability-fit+eval, and applied to conformal-calibration + test.",
        "- Policy: V3 **E1–E5** only (`E3` `{fraud}` reject; `E4` ambiguous/empty review; `E5` `{legit}` approve). **No R5 near-drain rule.** E1 account status and E2 transport/degraded are outside the dataset/model simulation.",
        "",
        "### Splits",
        "",
        "| Split | Rows | Frauds | Fraud rate |",
        "|---|---:|---:|---:|",
    ]
    for name in ("fit", "calibration", "prob_fit", "prob_eval", "conformal_cal", "test"):
        part = split[name]
        lines.append(
            f"| {name} | {part['rows']:,} | {part['frauds']:,} | {_fmt_pct(part['fraud_rate'] * 100)} |"
        )

    lines += [
        "",
        "## 2. Probability calibration diagnostics",
        "",
        "| Candidate | Calibration-eval Brier | Calibration-eval ECE |",
        "|---|---:|---:|",
    ]
    for method, vals in summary["calibration"]["candidates"].items():
        lines.append(
            f"| {method} | {vals['brier']:.5f} | {vals['ece']:.5f} |"
        )
    lines += [
        "",
        f"**Chosen calibrator:** `{summary['calibration']['chosen_method']}` (refit on probability-fit+eval).",
        "",
        "| Test metric | Raw XGB | Calibrated |",
        "|---|---:|---:|",
    ]
    for metric in ("roc_auc", "pr_auc", "brier", "ece"):
        lines.append(
            f"| {metric} | {summary['test']['raw'][metric]:.5f} | {summary['test']['calibrated'][metric]:.5f} |"
        )
    lines += [
        "",
        "![Calibration](figures/ieee_conformal_calibration.png)",
        "",
        "## 3. Standard Mondrian split-conformal sweep (temporal test)",
        "",
        "| Confidence | q_legit | q_fraud | Coverage legit | Coverage fraud | Avg set | Empty | Both | E3 reject | E4 review | E5 approve | Frauds caught | Frauds missed | Legit rejected (E3) |",
        "|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for row in summary["conformal_sweep"]:
        lines.append(
            "| "
            + " | ".join(
                [
                    f"{row['confidence']:.2f}",
                    f"{row['q_hat_legit']:.4f}",
                    f"{row['q_hat_fraud']:.4f}",
                    _fmt_pct(row["coverage_legit"] * 100),
                    _fmt_pct(row["coverage_fraud"] * 100),
                    f"{row['avg_set_size']:.3f}",
                    f"{row['size_0']:,}",
                    f"{row['size_2']:,}",
                    _fmt_pct(row["E3_pct"]),
                    _fmt_pct(row["E4_pct"]),
                    _fmt_pct(row["E5_pct"]),
                    f"{row['frauds_caught']:,}/{row['frauds']:,}",
                    f"{row['frauds_E5_missed']:,}",
                    f"{row['legit_E3_rejected']:,}",
                ]
            )
            + " |"
        )
    lines += [
        "",
        "![Trade-off](figures/ieee_conformal_tradeoff.png)",
        "",
        "### Finding: standard conformal cannot satisfy the E4 <=10% budget safely",
        "",
        "- At high confidence (0.95/0.99), coverage is good but most transactions become **E4 review** ("
        f"{summary['highlight_95']['E4_pct']:.1f}% / {summary['highlight_99']['E4_pct']:.1f}% on test), overloading the queue.",
        "- At lower confidence (e.g. 0.70), E4 review drops to "
        f"{summary['highlight_70']['E4_pct']:.1f}% but **{summary['highlight_70']['legit_E3_rejected']:,} legitimate rows are rejected** and "
        f"{summary['highlight_70']['frauds_E5_missed']:,}/{summary['highlight_70']['frauds']:,} frauds are auto-approved.",
        "- This is a model-strength limitation on the V3 servable feature set (temporal test PR-AUC ~0.17), not a tuning artifact. It must be surfaced to Backend/Product; do not silently ship high-confidence conformal with a 60–90% review rate.",
        "",
        "## 4. Recommended interim operating point — budget-constrained calibrated risk band",
        "",
        f"Because no standard confidence meets the approved **E4 ≤ {summary['budget']['review_budget']*100:.0f}%** budget with acceptable false rejects, this is a **budget-constrained risk band** (method `budget_constrained`) calibrated on the conformal split:",
        "",
        "- E5 approve if `p <= t_low`; E4 review if `t_low < p < t_high` (prediction set `{legit,fraud}`); E3 reject if `p >= t_high` (`{fraud}`).",
        f"- Thresholds: **t_low = {summary['budget']['t_low']:.4f}**, **t_high = {summary['budget']['t_high']:.4f}** → q_hat_legit = **{summary['budget']['q_hat_legit']:.4f}**, q_hat_fraud = **{summary['budget']['q_hat_fraud']:.4f}**.",
        "- **This is NOT a standard high-confidence conformal coverage guarantee**; it trades fraud coverage for the ≤10% review budget. It requires Backend/Product sign-off before P6 packaging, or a decision to raise the review budget / improve the model.",
        "- Note: on test, `country:MISSING` (where unmatched non-US/MA maps) has **44.10% E4 review** vs `US` **4.87%** under the budget band; this must be considered for the demo path and may justify dropping `billing_country` from the served feature set (API unchanged).",
        "",
        "| Split | E3 reject | E4 review | E5 approve | Frauds caught | Frauds missed | Legit rejected (E3) | Coverage legit | Coverage fraud |",
        "|---|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for name in ("calibration_conformal", "test"):
        row = summary["budget"][name]
        lines.append(
            f"| {name} | {_fmt_pct(row['E3_pct'])} | {_fmt_pct(row['E4_pct'])} | "
            f"{_fmt_pct(row['E5_pct'])} | {row['frauds_caught']:,}/{row['frauds']:,} "
            f"({row['frauds_caught_pct']:.1f}%) | {row['frauds_E5_missed']:,} "
            f"({row['frauds_missed_pct']:.1f}%) | {row['legit_E3_rejected']:,} "
            f"({row['legit_false_reject_pct']:.2f}%) | "
            f"{_fmt_pct(row['coverage_legit']*100)} | {_fmt_pct(row['coverage_fraud']*100)} |"
        )
    lines += [
        "",
        "### Decision needed from Backend/Product",
        "",
        "1. **Accept the budget-constrained risk band** with the observed missed-fraud / low fraud coverage trade-off (operating point above), or",
        "2. **Raise the E4 review budget** and use higher-coverage conformal thresholds (table in §3), or",
        "3. **Improve the model/features** before real deployment (more servable history/card features, app-specific calibration data); keep V3 stub mode for the demo meanwhile.",
        "",
        "No R5 near-drain rule is added. PaySim R1–R6 remains untouched.",
        "",
        "## 5. Budget operating point — required slices (temporal test)",
        "",
        "| Slice | Rows | Frauds | Fraud rate | E3 reject | E4 review | E5 approve | Frauds caught | Missed frauds | Legit false reject | Coverage fraud |",
        "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for row in summary["budget"]["slices_test"]:
        lines.append(
            f"| {row['name']} | {row['rows']:,} | {row['frauds']:,} | {_fmt_pct(row['fraud_rate_pct'])} | "
            f"{_fmt_pct(row['E3_reject_pct'])} | {_fmt_pct(row['E4_review_pct'])} | {_fmt_pct(row['E5_approve_pct'])} | "
            f"{row['frauds_caught']:,}/{row['frauds']:,} | {row['frauds_missed']:,} | {row['legit_false_reject']:,} | "
            f"{_fmt_pct(row['coverage_fraud_pct'])} |"
        )
    lines += [
        "",
        "## 6. Artifacts",
        "",
        "- Config: `ml/training/docs/uncertainty_config_ieee.json` (method `budget_constrained`; q-hats above).",
        "- Metrics: `ml/training/results/ieee_conformal_metrics.json`.",
        "- Figures: `ml/training/docs/figures/ieee_conformal_{calibration,tradeoff}.png`.",
        "- Reproduce: `python -m ml.training.scripts.run_ieee_conformal`.",
        "",
    ]
    return "\n".join(lines)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", default=str(DEFAULT_CONFIG))
    parser.add_argument("--report", default=str(REPORT_PATH))
    parser.add_argument("--metrics", default=str(METRICS_PATH))
    parser.add_argument("--uncertainty-config", default=str(CONFIG_PATH))
    parser.add_argument("--figures-dir", default=str(FIGURES_DIR))
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()

    config = yaml.safe_load(Path(args.config).read_text(encoding="utf-8"))
    xgb_params = dict(config["models"]["xgb"]["params"])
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

    print(
        f"splits fit={len(X_fit):,} cal={len(X_cal):,} "
        f"(prob={len(X_prob):,} eval={len(X_pe):,} conf={len(X_conf):,}) test={len(X_test):,}"
    )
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
    raw_prob_prob = pipeline.predict_proba(X_prob)[:, 1]
    raw_prob_eval = pipeline.predict_proba(X_pe)[:, 1]
    raw_conf = pipeline.predict_proba(X_conf)[:, 1]
    raw_test = pipeline.predict_proba(X_test)[:, 1]

    best_method, candidates = fit_calibrator_candidates(
        raw_prob_prob, y_prob.to_numpy(), raw_prob_eval, y_pe.to_numpy()
    )
    # Refit chosen calibrator on prob_fit + prob_eval (excluding conformal/test).
    combined_raw = np.concatenate([raw_prob_prob, raw_prob_eval])
    combined_y = np.concatenate([y_prob.to_numpy(), y_pe.to_numpy()])
    calibrator = IeeeProbabilityCalibrator.fit(combined_raw, combined_y, best_method)
    cal_prob_eval = calibrator.transform(raw_prob_eval)
    cal_conf = calibrator.transform(raw_conf)
    cal_test = calibrator.transform(raw_test)

    calibration_candidates = {
        method: {"brier": vals["brier"], "ece": vals["ece"]}
        for method, vals in candidates.items()
    }
    raw_test_metrics = binary_metrics(y_test.to_numpy(), raw_test)
    cal_test_metrics = binary_metrics(y_test.to_numpy(), cal_test)
    raw_test_metrics["ece"] = expected_calibration_error(y_test.to_numpy(), raw_test)
    cal_test_metrics["ece"] = expected_calibration_error(y_test.to_numpy(), cal_test)

    # Standard Mondrian sweep (q-hats on conformal-calibration; evaluate on test).
    sweep_rows: list[dict] = []
    for confidence in SWEEP_CONFIDENCES:
        q = mondrian_q_hats(y_conf.to_numpy(), cal_conf, confidence)
        mix = decision_mix(
            y_test.to_numpy(), cal_test, q["q_hat_legit"], q["q_hat_fraud"]
        )
        row = {
            "confidence": confidence,
            **{k: q[k] for k in ("q_hat_legit", "q_hat_fraud", "n_legit", "n_fraud")},
            **mix,
        }
        sweep_rows.append(row)

    # Budget-constrained risk band (target E4 review <= 10%, E3 reject <= 0.5%).
    budget = budget_thresholds(
        cal_conf, review_budget=REVIEW_BUDGET, reject_budget=REJECT_BUDGET
    )
    conf_mix = decision_mix(
        y_conf.to_numpy(), cal_conf, budget["q_hat_legit"], budget["q_hat_fraud"]
    )
    test_mix = decision_mix(
        y_test.to_numpy(), cal_test, budget["q_hat_legit"], budget["q_hat_fraud"]
    )
    slices_test = decision_slices(
        X_test,
        y_test.to_numpy(),
        cal_test,
        budget["q_hat_legit"],
        budget["q_hat_fraud"],
    )

    highlight = {c: next(r for r in sweep_rows if abs(r["confidence"] - c) < 1e-9) for c in (0.70, 0.95, 0.99)}

    summary = {
        "generated_at": datetime.now(UTC).isoformat(),
        "dataset": "ieee-cis",
        "champion": {
            "feature_set": "v3_optional",
            "model": "xgb",
            "estimator": "XGBClassifier",
            "params": xgb_params,
            "fit_seconds": float(fit_seconds),
            "n_features": len(FEATURE_COLUMNS),
            "transformed_features": list(
                pipeline.named_steps["preprocessor"].get_feature_names_out()
            ),
        },
        "splits": {
            "fit": {"rows": int(len(X_fit)), "frauds": int(y_fit.sum()), "fraud_rate": float(y_fit.mean())},
            "calibration": {"rows": int(len(X_cal)), "frauds": int(y_cal.sum()), "fraud_rate": float(y_cal.mean())},
            "prob_fit": {"rows": int(len(X_prob)), "frauds": int(y_prob.sum()), "fraud_rate": float(y_prob.mean())},
            "prob_eval": {"rows": int(len(X_pe)), "frauds": int(y_pe.sum()), "fraud_rate": float(y_pe.mean())},
            "conformal_cal": {"rows": int(len(X_conf)), "frauds": int(y_conf.sum()), "fraud_rate": float(y_conf.mean())},
            "test": {"rows": int(len(X_test)), "frauds": int(y_test.sum()), "fraud_rate": float(y_test.mean())},
        },
        "calibration": {
            "candidates": calibration_candidates,
            "chosen_method": best_method,
            "prob_eval": {
                "rows": int(len(X_pe)),
                "frauds": int(y_pe.sum()),
                "brier_calibrated": float(brier_score_loss(y_pe, cal_prob_eval)),
                "ece_calibrated": float(expected_calibration_error(y_pe, cal_prob_eval)),
            },
        },
        "test": {
            "raw": {
                "roc_auc": raw_test_metrics["roc_auc"],
                "pr_auc": raw_test_metrics["pr_auc"],
                "brier": raw_test_metrics["brier"],
                "ece": raw_test_metrics["ece"],
            },
            "calibrated": {
                "roc_auc": cal_test_metrics["roc_auc"],
                "pr_auc": cal_test_metrics["pr_auc"],
                "brier": cal_test_metrics["brier"],
                "ece": cal_test_metrics["ece"],
            },
            "inference_p95_ms": float(inference_latency_ms(pipeline, X_test, n=120, seed=args.seed)),
        },
        "conformal_sweep": sweep_rows,
        "highlight_70": highlight[0.70],
        "highlight_95": highlight[0.95],
        "highlight_99": highlight[0.99],
        "budget": {
            **budget,
            "calibration_conformal": conf_mix,
            "test": test_mix,
            "slices_test": slices_test,
            "review_budget": float(REVIEW_BUDGET),
            "reject_budget": float(REJECT_BUDGET),
        },
    }

    report_path = resolve(args.report)
    metrics_path = resolve(args.metrics)
    config_path = resolve(args.uncertainty_config)
    fig_dir = resolve(args.figures_dir)
    report_path.parent.mkdir(parents=True, exist_ok=True)
    metrics_path.parent.mkdir(parents=True, exist_ok=True)
    config_path.parent.mkdir(parents=True, exist_ok=True)

    figures = save_figures(
        y_test=y_test.to_numpy(),
        raw_test=raw_test,
        calibrated_test=cal_test,
        sweep_rows=sweep_rows,
        budget_test=test_mix,
        fig_dir=fig_dir,
    )
    summary["figures"] = figures
    metrics_path.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")

    # Save draft IEEE config (P6 package uses/refines it after sign-off).
    metrics_summary = {
        "roc_auc": cal_test_metrics["roc_auc"],
        "pr_auc": cal_test_metrics["pr_auc"],
        "f1": cal_test_metrics["f1"],
        "precision": cal_test_metrics["precision"],
        "recall": cal_test_metrics["recall"],
        "mcc": cal_test_metrics["mcc"],
        "brier_score": cal_test_metrics["brier"],
        "ece": cal_test_metrics["ece"],
        "expected_review_rate": test_mix["E4_pct"] / 100.0,
        "e3_reject_rate": test_mix["E3_pct"] / 100.0,
        "e5_approve_rate": test_mix["E5_pct"] / 100.0,
        "frauds_caught_pct": test_mix["frauds_caught_pct"],
        "frauds_missed_pct": test_mix["frauds_missed_pct"],
        "coverage_legit": test_mix["coverage_legit"],
        "coverage_fraud": test_mix["coverage_fraud"],
        "inference_p95_ms": summary["test"]["inference_p95_ms"],
        "review_budget": float(REVIEW_BUDGET),
        "reject_budget": float(REJECT_BUDGET),
        "approve_max_p": float(1.0 - budget["q_hat_fraud"]),
        "reject_min_p": float(budget["q_hat_legit"]),
    }
    ieee_config = IeeeUncertaintyConfig(
        method="budget_constrained",
        confidence_level=None,
        target_review_rate=float(REVIEW_BUDGET),
        q_hat_fraud=float(budget["q_hat_fraud"]),
        q_hat_legit=float(budget["q_hat_legit"]),
        algorithm="XGBClassifier",
        feature_names=list(FEATURE_COLUMNS),
        transformed_feature_names=list(summary["champion"]["transformed_features"]),
        contract_features=list(CONTRACT_FEATURES),
        derived_features=list(DERIVED_FEATURES),
        metrics_summary=metrics_summary,
        dataset_version=IEEE_DATASET_VERSION,
        feature_list_version=IEEE_FEATURE_LIST_VERSION,
        eval_population="IEEE-CIS temporal test (final 20%; V3 proxy)",
        calibration_rows=int(len(X_conf)),
        calibration_frauds=int(y_conf.sum()),
        calibration_method=best_method,
        review_budget=float(REVIEW_BUDGET),
        reject_budget=float(REJECT_BUDGET),
    )
    ieee_config.validate()
    ieee_config.save(config_path)
    report_path.write_text(render_report(summary), encoding="utf-8")

    print(
        json.dumps(
            {
                "chosen_calibrator": best_method,
                "test_raw": summary["test"]["raw"],
                "test_calibrated": summary["test"]["calibrated"],
                "budget_thresholds": {k: budget[k] for k in ("t_low", "t_high", "q_hat_legit", "q_hat_fraud")},
                "budget_test": {
                    "E3_pct": test_mix["E3_pct"],
                    "E4_pct": test_mix["E4_pct"],
                    "E5_pct": test_mix["E5_pct"],
                    "frauds_caught": test_mix["frauds_caught"],
                    "frauds_missed": test_mix["frauds_E5_missed"],
                    "legit_E3_rejected": test_mix["legit_E3_rejected"],
                },
                "report": str(report_path),
                "metrics": str(metrics_path),
                "config": str(config_path),
            },
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
