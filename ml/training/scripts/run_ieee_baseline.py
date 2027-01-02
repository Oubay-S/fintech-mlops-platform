"""P3 baseline for the IEEE-CIS V3 checkout model (Role 4, Part 2).

Protocol:
- chronological 60% fit / 20% calibration / 20% test (temporal holdout);
- globally causal PIT features computed once before splitting;
- feature sets: v3_core (no card/region/device-info enrichment) vs
  v3_optional (full approved contract);
- models: Logistic Regression, HistGradientBoosting, XGBoost.

Outputs:
    ml/training/docs/ieee_baseline_report.md
    ml/training/results/ieee_baseline_metrics.json
    ml/training/docs/figures/ieee_baseline_*.png

Run from the repository root:

    python -m ml.training.scripts.run_ieee_baseline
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
from sklearn.ensemble import HistGradientBoostingClassifier
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import precision_recall_curve
from sklearn.pipeline import Pipeline
from xgboost import XGBClassifier

from ml.ieee.data import load_ieee
from ml.ieee.evaluation import (
    binary_metrics,
    calibration_bins,
    expected_calibration_error,
    inference_latency_ms,
    slice_metrics,
)
from ml.ieee.paths import DOCS_DIR, FIGURES_DIR, RESULTS_DIR
from ml.ieee.preprocessing import (
    FEATURE_SETS,
    build_ieee_preprocessor,
    history_bucket,
    temporal_feature_splits,
)
from ml.ieee.schema import IEEE_TARGET

REPORT_PATH = DOCS_DIR / "ieee_baseline_report.md"
METRICS_PATH = RESULTS_DIR / "ieee_baseline_metrics.json"
FIGURES = FIGURES_DIR
FEATURE_ORDER = ["v3_core", "v3_optional"]
MODEL_ORDER = ["lr", "histgb", "xgb"]


def make_models() -> dict[str, object]:
    return {
        "lr": LogisticRegression(
            max_iter=1000,
            solver="lbfgs",
            class_weight="balanced",
            random_state=42,
        ),
        "histgb": HistGradientBoostingClassifier(
            max_iter=300,
            learning_rate=0.06,
            max_leaf_nodes=31,
            l2_regularization=1.0,
            early_stopping=False,
            random_state=42,
        ),
        "xgb": XGBClassifier(
            n_estimators=300,
            max_depth=6,
            learning_rate=0.08,
            subsample=0.8,
            colsample_bytree=0.8,
            tree_method="hist",
            eval_metric="aucpr",
            n_jobs=-1,
            random_state=42,
        ),
    }


def _fmt(value: object, digits: int = 4) -> str:
    if value is None:
        return "n/a"
    return f"{float(value):.{digits}f}"


def _fmt_pct(value: object, digits: int = 2) -> str:
    if value is None:
        return "n/a"
    return f"{100.0 * float(value):.{digits}f}%"


def _md_table(rows: list[dict], columns: list[str], headers: list[str]) -> str:
    lines = [
        "| " + " | ".join(headers) + " |",
        "|" + "|".join(["---"] * len(headers)) + "|",
    ]
    for row in rows:
        cells = []
        for col in columns:
            value = row.get(col)
            if isinstance(value, float):
                if "rate" in col or col.endswith("_pct") or col.startswith("pct_"):
                    cells.append(f"{100.0 * value:.2f}%")
                else:
                    cells.append(f"{value:.4f}")
            elif value is None:
                cells.append("n/a")
            elif isinstance(value, int):
                cells.append(f"{value:,}")
            else:
                cells.append(str(value))
        lines.append("| " + " | ".join(cells) + " |")
    return "\n".join(lines)


def evaluate_slices(
    features_test: pd.DataFrame,
    y_test: np.ndarray,
    probs: np.ndarray,
) -> list[dict]:
    masks: dict[str, np.ndarray] = {}
    buckets = history_bucket(features_test["buyer_tx_count"]).astype(str)
    for label in ["cold_start", "1_prior", "2_5", "6_20", "21_plus"]:
        masks[f"history:{label}"] = (buckets == label).to_numpy()

    countries = features_test["billing_country"].fillna("MISSING").astype(str)
    for label in ["US", "MISSING", "OTHER"]:
        masks[f"country:{label}"] = (countries == label).to_numpy()
    masks["country:non_us_or_missing"] = countries.isin(["MISSING", "OTHER"]).to_numpy()

    rows: list[dict] = []
    for name, mask in masks.items():
        if not mask.any():
            continue
        row = slice_metrics(features_test, y_test, probs, mask, name)
        rows.append(row)
    return rows


def _save_figures(
    results: dict[str, dict[str, dict]],
    probs_by_key: dict[tuple[str, str], np.ndarray],
    y_test: np.ndarray,
    slices_by_feature_set: dict[str, list[dict]],
    fig_dir: Path,
) -> list[str]:
    fig_dir.mkdir(parents=True, exist_ok=True)
    saved: list[str] = []

    # 1. Precision-recall curves
    fig, ax = plt.subplots(figsize=(7, 4.5))
    for feature_set in FEATURE_ORDER:
        for model_name in MODEL_ORDER:
            probs = probs_by_key[(feature_set, model_name)]
            precision, recall, _ = precision_recall_curve(y_test, probs)
            style = "-" if feature_set == "v3_optional" else "--"
            ax.plot(
                recall,
                precision,
                linestyle=style,
                label=f"{feature_set} · {model_name} (AP={results[feature_set][model_name]['pr_auc']:.3f})",
            )
    ax.set_xlabel("Recall")
    ax.set_ylabel("Precision")
    ax.set_title("IEEE-CIS P3 baseline — Precision-Recall curves (temporal test)")
    ax.grid(alpha=0.25)
    ax.legend(fontsize=8)
    fig.tight_layout()
    path = fig_dir / "ieee_baseline_pr_curves.png"
    fig.savefig(path, dpi=130)
    plt.close(fig)
    saved.append(path.name)

    # 2. Calibration curves for the best model per feature set
    fig, ax = plt.subplots(figsize=(6, 4.5))
    ax.plot([0, 1], [0, 1], linestyle=":", color="#666666", label="perfect")
    for feature_set in FEATURE_ORDER:
        best_name = max(
            MODEL_ORDER,
            key=lambda name: results[feature_set][name]["pr_auc"] or 0.0,
        )
        probs = probs_by_key[(feature_set, best_name)]
        bins = calibration_bins(y_test, probs, n_bins=10)
        ax.plot(
            [b["mean_predicted"] for b in bins],
            [b["observed_rate"] for b in bins],
            marker="o",
            label=f"{feature_set} · {best_name}",
        )
    ax.set_xlabel("Mean predicted fraud probability")
    ax.set_ylabel("Observed fraud rate")
    ax.set_title("IEEE-CIS P3 baseline — raw calibration (best per feature set)")
    ax.grid(alpha=0.25)
    ax.legend(fontsize=8)
    fig.tight_layout()
    path = fig_dir / "ieee_baseline_calibration.png"
    fig.savefig(path, dpi=130)
    plt.close(fig)
    saved.append(path.name)

    # 3. History-bucket slice view for best optional model
    best_optional = max(
        MODEL_ORDER,
        key=lambda name: results["v3_optional"][name]["pr_auc"] or 0.0,
    )
    history_rows = [
        row
        for row in slices_by_feature_set["v3_optional"]
        if row["name"].startswith("history:")
    ]
    if history_rows:
        fig, ax = plt.subplots(figsize=(7, 4))
        labels = [r["name"].split(":", 1)[1] for r in history_rows]
        x = np.arange(len(labels))
        width = 0.38
        ax.bar(
            x - width / 2,
            [r["pr_auc"] or 0.0 for r in history_rows],
            width,
            label="PR-AUC",
            color="#2563EB",
        )
        ax.bar(
            x + width / 2,
            [r["recall"] for r in history_rows],
            width,
            label="Recall @0.5",
            color="#DC2626",
        )
        ax.set_xticks(x)
        ax.set_xticklabels(labels, rotation=20, ha="right")
        ax.set_ylim(0, 1)
        ax.set_title(f"P3 baseline — history buckets ({best_optional}, v3_optional)")
        ax.legend()
        fig.tight_layout()
        path = fig_dir / "ieee_baseline_history_slices.png"
        fig.savefig(path, dpi=130)
        plt.close(fig)
        saved.append(path.name)
    return saved


def render_report(summary: dict) -> str:
    split = summary["protocol"]["splits"]
    results = summary["results"]
    feature_rows = [
        {
            "feature_set": name,
            "n_features": summary["feature_sets"][name],
        }
        for name in FEATURE_ORDER
    ]
    lines = [
        "# IEEE-CIS P3 Baseline Report — V3 E-Commerce Checkout (Role 4, Part 2)",
        "",
        f"**Generated:** {summary['generated_at']} · **Dataset:** IEEE-CIS train (labeled only) · **Protocol:** chronological 60/20/20 temporal split",
        "",
        "## 1. Protocol and population",
        "",
        "| Split | Rows | Frauds | Fraud rate | Day range |",
        "|---|---:|---:|---:|---:|",
    ]
    for name in ("fit", "calibration", "test"):
        part = split[name]
        lines.append(
            f"| {name} | {part['rows']:,} | {part['frauds']:,} | {_fmt_pct(part['fraud_rate'])} | "
            f"{part['min_day']:.1f}–{part['max_day']:.1f} |"
        )
    lines += [
        "",
        "- Features are computed once on the full ordered timeline (strictly prior timestamps only; no same-timestamp/future leakage), then split by timestamp boundaries.",
        "- `fit` trains the model + fits preprocessor/scaler/OHE/frequency encoder; `calibration` is held out for P5 probability calibration + conformal; `test` is never used for fitting/selection.",
        "- Models: Logistic Regression (`class_weight=balanced`), HistGradientBoosting, XGBoost. Threshold 0.5 for classification metrics; PR-AUC is the primary ranking metric.",
        "- Raw probabilities are uncalibrated here; P5 will fit isotonic/Platt calibration and conformal q-hats.",
        "",
        "### Feature sets",
        "",
        _md_table(feature_rows, ["feature_set", "n_features"], ["Feature set", "Model inputs"]),
        "",
        "`v3_core` = amount, product_code, billing_email_domain, billing_country, device_type, buyer history (6 base + ratio), hour/log/ratio. `v3_optional` adds card_network, card_type, billing_region, device_info.",
        "",
        "## 2. Baseline results (temporal test)",
        "",
    ]
    for feature_set in FEATURE_ORDER:
        rows = []
        for model_name in MODEL_ORDER:
            m = results[feature_set][model_name]
            rows.append(
                {
                    "model": model_name,
                    "roc_auc": m["roc_auc"],
                    "pr_auc": m["pr_auc"],
                    "f1": m["f1"],
                    "precision": m["precision"],
                    "recall": m["recall"],
                    "mcc": m["mcc"],
                    "brier": m["brier"],
                    "ece": m["ece"],
                    "inference_p95_ms": m["inference_p95_ms"],
                    "fit_sec": m["fit_sec"],
                }
            )
        lines += [
            f"### `{feature_set}`",
            "",
            _md_table(
                rows,
                [
                    "model",
                    "roc_auc",
                    "pr_auc",
                    "f1",
                    "precision",
                    "recall",
                    "mcc",
                    "brier",
                    "ece",
                    "inference_p95_ms",
                    "fit_sec",
                ],
                [
                    "Model",
                    "ROC-AUC",
                    "PR-AUC",
                    "F1@0.5",
                    "Precision",
                    "Recall",
                    "MCC",
                    "Brier",
                    "ECE",
                    "p95 ms",
                    "fit s",
                ],
            ),
            "",
        ]

    lines += ["## 3. Ablation — V3-core vs V3-optional", ""]
    ablation_rows = []
    for model_name in MODEL_ORDER:
        core = results["v3_core"][model_name]
        opt = results["v3_optional"][model_name]
        ablation_rows.append(
            {
                "model": model_name,
                "core_pr_auc": core["pr_auc"],
                "optional_pr_auc": opt["pr_auc"],
                "delta_pr_auc": (opt["pr_auc"] or 0.0) - (core["pr_auc"] or 0.0),
                "core_recall": core["recall"],
                "optional_recall": opt["recall"],
                "core_roc_auc": core["roc_auc"],
                "optional_roc_auc": opt["roc_auc"],
            }
        )
    lines += [
        _md_table(
            ablation_rows,
            [
                "model",
                "core_pr_auc",
                "optional_pr_auc",
                "delta_pr_auc",
                "core_recall",
                "optional_recall",
                "core_roc_auc",
                "optional_roc_auc",
            ],
            [
                "Model",
                "core PR-AUC",
                "optional PR-AUC",
                "Δ PR-AUC",
                "core recall",
                "optional recall",
                "core ROC-AUC",
                "optional ROC-AUC",
            ],
        ),
        "",
        f"Best overall: **{summary['best']['feature_set']} / {summary['best']['model']}** with PR-AUC **{_fmt(summary['best']['pr_auc'])}** / ROC-AUC **{_fmt(summary['best']['roc_auc'])}**.",
        "",
        "## 4. Calibration diagnostics (raw probabilities)",
        "",
        "| Feature set | Model | Brier | ECE (10 uniform bins) | Mean predicted | Test fraud rate |",
        "|---|---|---:|---:|---:|---:|",
    ]
    for feature_set in FEATURE_ORDER:
        for model_name in MODEL_ORDER:
            m = results[feature_set][model_name]
            lines.append(
                f"| `{feature_set}` | {model_name} | {m['brier']:.4f} | {m['ece']:.4f} | "
                f"{m['mean_probability']:.4f} | {_fmt_pct(split['test']['fraud_rate'])} |"
            )
    lines += [
        "",
        "![Calibration](figures/ieee_baseline_calibration.png)",
        "",
        "## 5. Required slices — cold-start/history and non-US country (best model per feature set)",
        "",
    ]
    for feature_set in FEATURE_ORDER:
        best_name = summary["slices"][feature_set]["model"]
        rows = summary["slices"][feature_set]["rows"]
        slice_rows = [
            {
                "name": r["name"],
                "rows": r["rows"],
                "frauds": r["frauds"],
                "fraud_rate": r["fraud_rate"],
                "pr_auc": r["pr_auc"],
                "roc_auc": r["roc_auc"],
                "recall": r["recall"],
                "precision": r["precision"],
                "brier": r["brier"],
                "ece": r["ece"],
                "predicted_positive_rate": r["predicted_positive_rate"],
                "mean_probability": r["mean_probability"],
            }
            for r in rows
        ]
        lines += [
            f"### `{feature_set}` / `{best_name}`",
            "",
            _md_table(
                slice_rows,
                [
                    "name",
                    "rows",
                    "frauds",
                    "fraud_rate",
                    "pr_auc",
                    "roc_auc",
                    "recall",
                    "precision",
                    "brier",
                    "ece",
                    "predicted_positive_rate",
                    "mean_probability",
                ],
                [
                    "Slice",
                    "Rows",
                    "Frauds",
                    "Fraud rate",
                    "PR-AUC",
                    "ROC-AUC",
                    "Recall",
                    "Precision",
                    "Brier",
                    "ECE",
                    "Pred +@0.5",
                    "Mean p",
                ],
            ),
            "",
        ]

    lines += [
        "![History slices](figures/ieee_baseline_history_slices.png)",
        "",
        "![PR curves](figures/ieee_baseline_pr_curves.png)",
        "",
        "## 6. Observations and limitations",
        "",
        f"- Temporal test fraud rate is **{_fmt_pct(split['test']['fraud_rate'])}**; fit/calibration/test are chronological and the test split is untouched.",
        f"- Best PR-AUC **{_fmt(summary['best']['pr_auc'])}** ({summary['best']['feature_set']} / {summary['best']['model']}); optional enrichment delta PR-AUC is **{_fmt(summary['best']['delta_optional_vs_core_pr_auc'])}** vs v3_core for the same model.",
        "- Archive smoke baseline PR-AUC 0.2196 had mild full-data aggregate leakage; any comparison must keep that caveat.",
        "- **Calibration:** raw probabilities are not calibrated yet (class-weighted LR, unweighted trees); ECE/Brier above are diagnostics only. P5 will calibrate on the calibration split before conformal.",
        "- **Cold-start / history proxy:** `card1` is an issuer/card-range cluster (mean prior count ~1,264 in EDA), not a single user; serving `senderId` usually has 0–5 prior purchases. Check the `history:*` slices — low-history calibration/review must be re-checked after P5 calibration and in P5 robustness.",
        "- **Non-US country:** serving `MA`/unmapped ISO maps to `MISSING`/null in v1; `MISSING` and `OTHER` are elevated-risk in train. Check `country:*` slices; if calibration or demo behaviour is poor, drop `billing_country` from the served feature set and document (API unchanged).",
        "- **Identity coverage shift:** training has 76% missing DeviceType / 80% missing DeviceInfo; the app may collect these more often. Treat test scores as a Vesta proxy, not an app-calibrated truth; no app labels exist.",
        "- **No R5:** metrics are model/ranking/calibration diagnostics only; V3 policy E1–E5 (no near-drain rule) is evaluated in P5.",
        "",
        "## 7. Reproduce",
        "",
        "```bash",
        "python -m ml.training.scripts.run_ieee_baseline",
        "```",
        "",
        "Metrics JSON: `ml/training/results/ieee_baseline_metrics.json`.",
        "",
    ]
    return "\n".join(lines)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", default=str(REPORT_PATH))
    parser.add_argument("--metrics", default=str(METRICS_PATH))
    parser.add_argument("--figures-dir", default=str(FIGURES))
    args = parser.parse_args()

    df = load_ieee()
    t0 = time.perf_counter()
    (X_fit, y_fit), (X_cal, y_cal), (X_test, y_test) = temporal_feature_splits(df)
    print(
        f"features ready in {time.perf_counter() - t0:.1f}s | "
        f"fit={len(X_fit):,} cal={len(X_cal):,} test={len(X_test):,}"
    )

    results: dict[str, dict[str, dict]] = {fs: {} for fs in FEATURE_ORDER}
    probs_by_key: dict[tuple[str, str], np.ndarray] = {}
    for feature_set in FEATURE_ORDER:
        for model_name, estimator in make_models().items():
            pipeline = Pipeline(
                steps=[
                    ("preprocessor", build_ieee_preprocessor(feature_set)),
                    ("classifier", estimator),
                ]
            )
            fit_start = time.perf_counter()
            pipeline.fit(X_fit, y_fit)
            fit_sec = time.perf_counter() - fit_start
            probs_test = pipeline.predict_proba(X_test)[:, 1]
            probs_by_key[(feature_set, model_name)] = probs_test
            metrics = binary_metrics(y_test.to_numpy(), probs_test)
            metrics["ece"] = expected_calibration_error(
                y_test.to_numpy(), probs_test, n_bins=10
            )
            metrics["calibration_bins"] = calibration_bins(
                y_test.to_numpy(), probs_test, n_bins=10
            )
            metrics["inference_p95_ms"] = inference_latency_ms(
                pipeline, X_test, n=120, seed=42
            )
            metrics["fit_sec"] = float(fit_sec)
            metrics["n_features"] = len(FEATURE_SETS[feature_set])
            results[feature_set][model_name] = metrics
            print(
                f"{feature_set:10s} {model_name:7s} PR-AUC={metrics['pr_auc']:.4f} "
                f"ROC-AUC={metrics['roc_auc']:.4f} recall={metrics['recall']:.4f} "
                f"Brier={metrics['brier']:.4f} ECE={metrics['ece']:.4f} "
                f"p95={metrics['inference_p95_ms']:.1f}ms fit={fit_sec:.1f}s"
            )

    slices_by_feature_set: dict[str, dict] = {}
    for feature_set in FEATURE_ORDER:
        best_name = max(
            MODEL_ORDER,
            key=lambda name: results[feature_set][name]["pr_auc"] or 0.0,
        )
        rows = evaluate_slices(
            X_test, y_test.to_numpy(), probs_by_key[(feature_set, best_name)]
        )
        slices_by_feature_set[feature_set] = {"model": best_name, "rows": rows}

    # Global best by PR-AUC, then ROC-AUC.
    best_key = max(
        ((fs, m) for fs in FEATURE_ORDER for m in MODEL_ORDER),
        key=lambda key: (
            results[key[0]][key[1]]["pr_auc"] or 0.0,
            results[key[0]][key[1]]["roc_auc"] or 0.0,
        ),
    )
    best_feature_set, best_model = best_key
    delta_optional_core = (results["v3_optional"][best_model]["pr_auc"] or 0.0) - (
        results["v3_core"][best_model]["pr_auc"] or 0.0
    )

    # Recover split day ranges from raw df chronologically.
    ordered = df.sort_values(["TransactionDT", "TransactionID"], kind="mergesort").reset_index(drop=True)
    meta = ordered[["TransactionID", "TransactionDT", IEEE_TARGET]].copy()
    meta["_pos"] = np.arange(len(meta))
    from ml.ieee.preprocessing import temporal_split_ieee

    fit_meta, cal_meta, test_meta = temporal_split_ieee(meta)
    def split_info(part: pd.DataFrame) -> dict:
        return {
            "rows": int(len(part)),
            "frauds": int(part[IEEE_TARGET].sum()),
            "fraud_rate": float(part[IEEE_TARGET].mean()),
            "min_day": float(part["TransactionDT"].min() / 86400.0),
            "max_day": float(part["TransactionDT"].max() / 86400.0),
        }

    summary = {
        "generated_at": datetime.now(UTC).isoformat(),
        "dataset": "ieee-cis",
        "protocol": {
            "name": "chronological 60/20/20 temporal split (PIT features computed globally)",
            "splits": {
                "fit": split_info(fit_meta),
                "calibration": split_info(cal_meta),
                "test": split_info(test_meta),
            },
        },
        "feature_sets": {
            name: len(columns) for name, columns in FEATURE_SETS.items()
        },
        "models": {
            "lr": "LogisticRegression(class_weight=balanced, max_iter=1000)",
            "histgb": "HistGradientBoostingClassifier(max_iter=300, lr=0.06, leaves=31)",
            "xgb": "XGBClassifier(n_estimators=300, max_depth=6, lr=0.08, hist, subset ratio)",
        },
        "results": results,
        "slices": slices_by_feature_set,
        "best": {
            "feature_set": best_feature_set,
            "model": best_model,
            "pr_auc": results[best_feature_set][best_model]["pr_auc"],
            "roc_auc": results[best_feature_set][best_model]["roc_auc"],
            "recall": results[best_feature_set][best_model]["recall"],
            "brier": results[best_feature_set][best_model]["brier"],
            "ece": results[best_feature_set][best_model]["ece"],
            "delta_optional_vs_core_pr_auc": float(delta_optional_core),
        },
    }

    report_path = Path(args.report)
    metrics_path = Path(args.metrics)
    fig_dir = Path(args.figures_dir)
    report_path.parent.mkdir(parents=True, exist_ok=True)
    metrics_path.parent.mkdir(parents=True, exist_ok=True)

    figures = _save_figures(
        results,
        probs_by_key,
        y_test.to_numpy(),
        {fs: slices_by_feature_set[fs]["rows"] for fs in FEATURE_ORDER},
        fig_dir,
    )
    summary["figures"] = figures
    metrics_path.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    report_path.write_text(render_report(summary), encoding="utf-8")
    print(
        json.dumps(
            {
                "best": summary["best"],
                "report": str(report_path),
                "metrics": str(metrics_path),
                "figures": [str(fig_dir / f) for f in figures],
            },
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
