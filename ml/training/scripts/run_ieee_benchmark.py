"""P4 IEEE-CIS V3 five-model benchmark (Role 4, Part 2).

Paired benchmark on the first 80% of the chronological timeline:
- protocols: v3_core vs v3_optional;
- models: LR, RF, XGBoost, SVM (linear + sigmoid calibration), MLP;
- 5 stratified folds x 3 seeds (15 blocks), same folds/seeds for every model.

Outputs:
    ml/training/results/ieee_benchmark_runs.csv
    ml/training/docs/ieee_benchmark_report.md
    ml/training/results/ieee_benchmark.summary.json

Run from the repository root:

    python -m ml.training.scripts.run_ieee_benchmark
    python -m ml.training.scripts.run_ieee_benchmark --quick
    python -m ml.training.scripts.run_ieee_benchmark --models lr,xgb --append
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
from sklearn.model_selection import StratifiedKFold, train_test_split
from sklearn.pipeline import Pipeline

from ml.ieee.data import load_ieee
from ml.ieee.evaluation import binary_metrics, expected_calibration_error
from ml.ieee.paths import DOCS_DIR, ML_DIR, REPO_ROOT, RESULTS_DIR
from ml.ieee.preprocessing import (
    FEATURE_SETS,
    build_ieee_preprocessor,
    temporal_feature_splits,
)

DEFAULT_CONFIG = ML_DIR / "training" / "configs" / "ieee_benchmark.yaml"
MODEL_ORDER = ["lr", "rf", "xgb", "svm", "mlp"]
PROTOCOLS = ["v3_core", "v3_optional"]


def resolve(path: str | Path) -> Path:
    path = Path(path)
    return path if path.is_absolute() else REPO_ROOT / path


def make_model(name: str, spec: dict, y_train: np.ndarray, seed: int):
    params = dict(spec.get("params", {}) or {})
    if name == "lr":
        from sklearn.linear_model import LogisticRegression

        return LogisticRegression(**params, random_state=seed)
    if name == "rf":
        from sklearn.ensemble import RandomForestClassifier

        return RandomForestClassifier(**params, random_state=seed)
    if name == "xgb":
        from xgboost import XGBClassifier

        spw = spec.get("scale_pos_weight", None)
        if spw == "auto":
            positives = int(y_train.sum())
            negatives = int(len(y_train) - positives)
            params["scale_pos_weight"] = negatives / positives if positives else 1.0
        elif spw is not None:
            params["scale_pos_weight"] = float(spw)
        return XGBClassifier(**params, random_state=seed)
    if name == "svm":
        from sklearn.calibration import CalibratedClassifierCV
        from sklearn.svm import LinearSVC

        base = LinearSVC(**params, random_state=seed)
        if spec.get("calibrate", True):
            return CalibratedClassifierCV(base, cv=3, method="sigmoid")
        return base
    if name == "mlp":
        from sklearn.neural_network import MLPClassifier

        return MLPClassifier(**params, random_state=seed)
    raise ValueError(f"Unknown model: {name}")


def stratified_cap(
    indices: np.ndarray,
    y: pd.Series,
    max_rows: int | None,
    seed: int,
) -> np.ndarray:
    if max_rows is None or len(indices) <= max_rows:
        return indices
    picked, _ = train_test_split(
        indices,
        train_size=int(max_rows),
        stratify=y.iloc[indices].to_numpy(),
        random_state=seed,
    )
    return np.sort(np.asarray(picked, dtype=int))


def run_fold(
    *,
    protocol: str,
    model_name: str,
    model_spec: dict,
    X_bench: pd.DataFrame,
    y_bench: pd.Series,
    folds: int,
    fold: int,
    seed: int,
    threshold: float,
) -> tuple[dict, np.ndarray, np.ndarray]:
    splitter = StratifiedKFold(n_splits=folds, shuffle=True, random_state=seed)
    train_idx, test_idx = list(splitter.split(X_bench, y_bench))[fold]
    train_idx = stratified_cap(
        np.asarray(train_idx, dtype=int),
        y_bench,
        model_spec.get("max_train_rows"),
        seed,
    )
    X_train = X_bench.iloc[train_idx].reset_index(drop=True)
    y_train = y_bench.iloc[train_idx].reset_index(drop=True)
    X_test = X_bench.iloc[test_idx].reset_index(drop=True)
    y_test = y_bench.iloc[test_idx].reset_index(drop=True)

    estimator = make_model(model_name, model_spec, y_train.to_numpy(), seed)
    pipeline = Pipeline(
        steps=[
            ("preprocessor", build_ieee_preprocessor(protocol)),
            ("classifier", estimator),
        ]
    )
    start = time.perf_counter()
    pipeline.fit(X_train, y_train)
    fit_seconds = time.perf_counter() - start

    start = time.perf_counter()
    probs = pipeline.predict_proba(X_test)[:, 1]
    predict_seconds = time.perf_counter() - start
    metrics = binary_metrics(y_test.to_numpy(), probs, threshold=threshold)
    confusion = metrics.pop("confusion_matrix")
    metrics["ece"] = expected_calibration_error(
        y_test.to_numpy(), probs, n_bins=10
    )
    row = {
        "protocol": protocol,
        "model": model_name,
        "fold": int(fold),
        "seed": int(seed),
        "n_train": int(len(train_idx)),
        "n_test": int(len(test_idx)),
        "n_features": int(
            len(pipeline.named_steps["preprocessor"].get_feature_names_out())
        ),
        "train_seconds": float(fit_seconds),
        "predict_ms_per_row": float(predict_seconds / len(test_idx) * 1000.0),
        **{f"cm_{key}": int(value) for key, value in confusion.items()},
        **{
            key: value
            for key, value in metrics.items()
            if key not in ("threshold", "confusion_matrix")
        },
        "threshold": float(threshold),
    }
    return row, probs, y_test.to_numpy()


def write_report(results: pd.DataFrame, summary: dict, path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    lines = [
        "# IEEE-CIS P4 Benchmark — V3 E-Commerce Checkout (Role 4, Part 2)",
        "",
        f"**Generated:** {summary['generated_at']} · **Config:** `ml/training/configs/ieee_benchmark.yaml`",
        "",
        "## Protocol",
        "",
        f"- Population: first 80% of the chronological timeline (fit + calibration period); final 20% temporal test untouched.",
        f"- Paired design: **{summary['folds']} folds × {len(summary['seeds'])} seeds = {summary['blocks']} blocks**; same folds/seeds for every protocol/model.",
        f"- Models: {', '.join(MODEL_ORDER)}. Metrics at threshold {summary['threshold']}; PR-AUC primary.",
        "- Feature sets: `v3_core` (14 inputs) and `v3_optional` (18 inputs; adds card_network, card_type, billing_region, device_info).",
        "- PIT features are computed once globally on the chronological timeline (strictly prior timestamps); preprocessor/encoders fit on each fold's training rows only.",
        "- Documented train-row caps (stratified, same for every protocol/fold/seed; test folds never subsampled):",
        "",
        "| Model | Cap | Notes |",
        "|---|---:|---|",
        "| lr | full | LogisticRegression, class_weight=balanced |",
        "| rf | 150,000 | 150 trees, max_features=sqrt, class_weight=balanced_subsample |",
        "| xgb | full | 300 trees, depth 6, lr 0.08, hist |",
        "| svm | 40,000 | LinearSVC + 3-fold sigmoid calibration |",
        "| mlp | 60,000 | (64, 32), early stopping, max 40 epochs |",
        "",
        "## Results — mean ± std over 15 blocks",
        "",
    ]
    for protocol in PROTOCOLS:
        subset = results[results["protocol"] == protocol]
        if subset.empty:
            continue
        lines += [
            f"### `{protocol}`",
            "",
            "| Model | PR-AUC | ROC-AUC | F1 | Precision | Recall | MCC | Brier | ECE | Train s | ms/row |",
            "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
        ]
        for model in MODEL_ORDER:
            rows = subset[subset["model"] == model]
            if rows.empty:
                continue
            cells = [model]
            for col in (
                "pr_auc",
                "roc_auc",
                "f1",
                "precision",
                "recall",
                "mcc",
                "brier",
                "ece",
                "train_seconds",
                "predict_ms_per_row",
            ):
                values = pd.to_numeric(rows[col], errors="coerce").dropna()
                cells.append(
                    "n/a" if values.empty else f"{values.mean():.4f} ± {values.std():.4f}"
                )
            lines.append("| " + " | ".join(cells) + " |")
        lines.append("")

    lines += [
        "## V3-core vs V3-optional ablation (mean PR-AUC)",
        "",
        "| Model | v3_core | v3_optional | Δ optional − core |",
        "|---|---:|---:|---:|",
    ]
    for model in MODEL_ORDER:
        core = results[(results["protocol"] == "v3_core") & (results["model"] == model)]["pr_auc"]
        opt = results[(results["protocol"] == "v3_optional") & (results["model"] == model)]["pr_auc"]
        if core.empty or opt.empty:
            continue
        lines.append(
            f"| {model} | {core.mean():.4f} | {opt.mean():.4f} | {opt.mean() - core.mean():+.4f} |"
        )
    best = summary.get("best")
    if best:
        lines += [
            "",
            f"**Best mean PR-AUC:** `{best['protocol']} / {best['model']}` = **{best['pr_auc']:.4f}** "
            f"(ROC-AUC {best['roc_auc']:.4f}, recall {best['recall']:.4f}, Brier {best['brier']:.4f}).",
        ]

    lines += [
        "",
        "## Notes and limitations",
        "",
        "- Real IEEE-CIS fraud is harder than PaySim; PR-AUC is low and there is **no ceiling effect**. "
        "The benchmark is about paired model differences, not a high headline score.",
        "- LR is class-weighted, so its raw probabilities/Brier/ECE are shifted; P5 will calibrate probabilities before conformal.",
        "- MLP showed high fold/seed variance and near-random runs under the 60k cap + early stopping; SVM probabilities are compressed by class weighting/sigmoid calibration so F1@0.5 is 0. Neither is competitive here. RF/SVM/MLP train-row caps are a documented timebox; test folds are always full size and paired folds/seeds are identical across models.",
        "- Global PIT history is computed causally before the CV split; no current/future labels are used. "
        "Cross-validation is stratified random on the first 80% timeline, so temporal drift is assessed separately in P3/P5 robustness (the final 20% temporal test is untouched).",
        "- `card1` history proxy is an issuer/card-range cluster (not one user), and serving `senderId` has low history; see P3 slices and P5 robustness.",
        "- No R5 near-drain rule; V3 E1–E5 is evaluated in P5.",
        "",
        "## Reproduce",
        "",
        "```bash",
        "python -m ml.training.scripts.run_ieee_benchmark",
        "python -m ml.training.scripts.run_ieee_statistics",
        "```",
        "",
        "Tidy results: `ml/training/results/ieee_benchmark_runs.csv`.",
        "",
    ]
    path.write_text("\n".join(lines), encoding="utf-8")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", default=str(DEFAULT_CONFIG))
    parser.add_argument("--protocol", default=None, help="comma-separated protocols")
    parser.add_argument("--models", default=None, help="comma-separated model names")
    parser.add_argument("--folds", type=int, default=None)
    parser.add_argument("--seeds", default=None, help="comma-separated seeds")
    parser.add_argument("--quick", action="store_true", help="2 folds, 1 seed")
    parser.add_argument("--output", default=None)
    parser.add_argument("--report", default=None)
    parser.add_argument("--sample", type=int, default=None, help="optional stratified sample of benchmark rows")
    parser.add_argument(
        "--append",
        action="store_true",
        help="append/merge with existing results CSV (dedupe by protocol/model/fold/seed)",
    )
    args = parser.parse_args()

    config = yaml.safe_load(Path(args.config).read_text(encoding="utf-8"))
    folds = int(args.folds or config["cv"]["folds"])
    seeds = (
        [int(v) for v in args.seeds.split(",")]
        if args.seeds
        else [int(v) for v in config["cv"]["seeds"]]
    )
    if args.quick:
        folds, seeds = 2, [seeds[0]]
    protocols = (
        [v.strip() for v in args.protocol.split(",") if v.strip()]
        if args.protocol
        else list(config.get("protocols", PROTOCOLS))
    )
    for p in protocols:
        if p not in PROTOCOLS:
            raise ValueError(f"Unknown protocol '{p}'")
    model_names = (
        [v.strip() for v in args.models.split(",") if v.strip()]
        if args.models
        else MODEL_ORDER
    )
    for m in model_names:
        if m not in MODEL_ORDER:
            raise ValueError(f"Unknown model '{m}'")
    threshold = float(config.get("evaluation", {}).get("threshold", 0.5))

    df = load_ieee()
    (X_fit, y_fit), (X_cal, y_cal), _ = temporal_feature_splits(df)
    X_bench = pd.concat([X_fit, X_cal], ignore_index=True)
    y_bench = pd.concat([y_fit, y_cal], ignore_index=True)
    if args.sample is not None and len(X_bench) > args.sample:
        idx, _ = train_test_split(
            np.arange(len(X_bench)),
            train_size=args.sample,
            stratify=y_bench.to_numpy(),
            random_state=int(config.get("seed", 42)),
        )
        idx = np.sort(idx)
        X_bench = X_bench.iloc[idx].reset_index(drop=True)
        y_bench = y_bench.iloc[idx].reset_index(drop=True)
    print(
        f"benchmark rows={len(X_bench):,} frauds={int(y_bench.sum()):,} "
        f"({y_bench.mean()*100:.3f}%) | protocols={protocols} folds={folds} seeds={seeds}"
    )

    rows: list[dict] = []
    for protocol in protocols:
        for model_name in model_names:
            spec = config["models"][model_name]
            for seed in seeds:
                for fold in range(folds):
                    row, _, _ = run_fold(
                        protocol=protocol,
                        model_name=model_name,
                        model_spec=spec,
                        X_bench=X_bench,
                        y_bench=y_bench,
                        folds=folds,
                        fold=fold,
                        seed=seed,
                        threshold=threshold,
                    )
                    rows.append(row)
                    print(
                        f"{protocol:10s} {model_name:4s} fold={fold} seed={seed} "
                        f"PR={row['pr_auc']:.4f} ROC={row['roc_auc']:.4f} "
                        f"F1={row['f1']:.4f} train={row['train_seconds']:.1f}s",
                        flush=True,
                    )

    frame = pd.DataFrame(rows)
    output_path = resolve(args.output or config["output"]["results_csv"])
    output_path.parent.mkdir(parents=True, exist_ok=True)
    if args.append and output_path.exists():
        existing = pd.read_csv(output_path)
        frame = pd.concat([existing, frame], ignore_index=True)
        frame = frame.drop_duplicates(
            subset=["protocol", "model", "fold", "seed"], keep="last"
        )
    frame = frame.sort_values(["protocol", "model", "seed", "fold"]).reset_index(
        drop=True
    )
    frame.to_csv(output_path, index=False)

    # Summary stats from the merged tidy results.
    summary_models: dict[str, dict[str, dict]] = {}
    for protocol in PROTOCOLS:
        summary_models[protocol] = {}
        for model in MODEL_ORDER:
            rows_m = frame[(frame["protocol"] == protocol) & (frame["model"] == model)]
            if rows_m.empty:
                continue
            summary_models[protocol][model] = {
                "runs": int(len(rows_m)),
                **{
                    col: {
                        "mean": float(pd.to_numeric(rows_m[col], errors="coerce").mean()),
                        "std": float(pd.to_numeric(rows_m[col], errors="coerce").std(ddof=1))
                        if len(rows_m) > 1
                        else 0.0,
                    }
                    for col in (
                        "pr_auc",
                        "roc_auc",
                        "f1",
                        "precision",
                        "recall",
                        "mcc",
                        "brier",
                        "ece",
                        "train_seconds",
                        "predict_ms_per_row",
                    )
                    if col in rows_m.columns
                },
            }
    best = None
    for protocol, models in summary_models.items():
        for model, stats in models.items():
            pr = stats.get("pr_auc", {}).get("mean")
            if pr is None:
                continue
            if best is None or pr > best["pr_auc"]:
                best = {
                    "protocol": protocol,
                    "model": model,
                    "pr_auc": pr,
                    "roc_auc": stats.get("roc_auc", {}).get("mean"),
                    "recall": stats.get("recall", {}).get("mean"),
                    "brier": stats.get("brier", {}).get("mean"),
                }
    summary = {
        "generated_at": datetime.now(UTC).isoformat(),
        "dataset": "ieee-cis",
        "folds": folds,
        "seeds": seeds,
        "blocks": folds * len(seeds),
        "threshold": threshold,
        "feature_sets": {name: len(cols) for name, cols in FEATURE_SETS.items()},
        "model_caps": {
            name: config["models"][name].get("max_train_rows")
            for name in MODEL_ORDER
            if name in config["models"]
        },
        "results": summary_models,
        "best": best,
        "rows": int(len(frame)),
    }
    summary_path = output_path.with_suffix(".summary.json")
    summary_path.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    report_path = resolve(args.report or config["output"]["report_md"])
    write_report(frame, summary, report_path)
    print(f"\nResults: {output_path}")
    print(f"Summary: {summary_path}")
    print(f"Report:  {report_path}")
    print(f"Rows:    {len(frame)}")


if __name__ == "__main__":
    main()
