"""Evaluation helpers for the IEEE-CIS V3 checkout model (Role 4).

Kept separate from ``ml.training.evaluation.metrics`` (PaySim) so the PaySim
suite/protocols stay untouched.
"""

from __future__ import annotations

import numpy as np
import pandas as pd
from sklearn.metrics import (
    accuracy_score,
    average_precision_score,
    brier_score_loss,
    confusion_matrix,
    f1_score,
    matthews_corrcoef,
    precision_score,
    recall_score,
    roc_auc_score,
)


def binary_metrics(
    y_true: np.ndarray,
    probs: np.ndarray,
    *,
    threshold: float = 0.5,
) -> dict:
    """Full metric suite for one slice/cohort; AUCs are None for single-class."""
    y_true = np.asarray(y_true)
    probs = np.asarray(probs, dtype=float)
    predicted = (probs >= threshold).astype(int)
    tn, fp, fn, tp = confusion_matrix(y_true, predicted, labels=[0, 1]).ravel()
    has_both_classes = len(np.unique(y_true)) == 2
    has_both_pred = len(np.unique(predicted)) == 2
    return {
        "threshold": float(threshold),
        "rows": int(len(y_true)),
        "frauds": int(y_true.sum()),
        "fraud_rate": float(y_true.mean()) if len(y_true) else 0.0,
        "accuracy": float(accuracy_score(y_true, predicted)) if len(y_true) else 0.0,
        "precision": float(
            precision_score(y_true, predicted, labels=[0, 1], zero_division=0)
        ) if len(y_true) else 0.0,
        "recall": float(
            recall_score(y_true, predicted, labels=[0, 1], zero_division=0)
        ) if len(y_true) else 0.0,
        "f1": float(f1_score(y_true, predicted, labels=[0, 1], zero_division=0))
        if len(y_true)
        else 0.0,
        "roc_auc": float(roc_auc_score(y_true, probs)) if has_both_classes else None,
        "pr_auc": float(average_precision_score(y_true, probs))
        if has_both_classes
        else None,
        "mcc": float(matthews_corrcoef(y_true, predicted))
        if has_both_classes and has_both_pred
        else 0.0,
        "brier": float(brier_score_loss(y_true, probs)) if len(y_true) else 0.0,
        "predicted_positive_rate": float(predicted.mean()) if len(y_true) else 0.0,
        "mean_probability": float(probs.mean()) if len(probs) else 0.0,
        "confusion_matrix": {"tn": int(tn), "fp": int(fp), "fn": int(fn), "tp": int(tp)},
    }


def calibration_bins(
    y_true: np.ndarray,
    probs: np.ndarray,
    *,
    n_bins: int = 10,
) -> list[dict]:
    """Uniform-width reliability bins (non-empty bins only)."""
    y_true = np.asarray(y_true, dtype=float)
    probs = np.asarray(probs, dtype=float)
    edges = np.linspace(0.0, 1.0, n_bins + 1)
    bin_idx = np.clip(np.digitize(probs, edges, right=False) - 1, 0, n_bins - 1)
    rows: list[dict] = []
    for idx in range(n_bins):
        mask = bin_idx == idx
        count = int(mask.sum())
        if count == 0:
            continue
        rows.append(
            {
                "bin": idx,
                "lower": float(edges[idx]),
                "upper": float(edges[idx + 1]),
                "count": count,
                "mean_predicted": float(probs[mask].mean()),
                "observed_rate": float(y_true[mask].mean()),
            }
        )
    return rows


def expected_calibration_error(
    y_true: np.ndarray,
    probs: np.ndarray,
    *,
    n_bins: int = 10,
) -> float:
    """Expected calibration error over uniform probability bins."""
    bins = calibration_bins(y_true, probs, n_bins=n_bins)
    total = sum(row["count"] for row in bins)
    if total == 0:
        return 0.0
    return float(
        sum(
            row["count"] / total
            * abs(row["observed_rate"] - row["mean_predicted"])
            for row in bins
        )
    )


def slice_metrics(
    features: pd.DataFrame,
    y_true: np.ndarray,
    probs: np.ndarray,
    mask: np.ndarray,
    name: str,
    *,
    threshold: float = 0.5,
    n_bins: int = 10,
) -> dict:
    """Metrics on a boolean slice of the test feature frame."""
    y = np.asarray(y_true)[mask]
    p = np.asarray(probs)[mask]
    result = binary_metrics(y, p, threshold=threshold)
    result["name"] = name
    result["ece"] = expected_calibration_error(y, p, n_bins=n_bins) if len(y) else 0.0
    return result


def inference_latency_ms(
    model: object,
    features: pd.DataFrame,
    *,
    n: int = 200,
    seed: int = 42,
) -> float:
    """p95 single-row inference latency (preprocessor + classifier) in ms."""
    import time

    rng = np.random.default_rng(seed)
    indices = rng.choice(len(features), size=min(n, len(features)), replace=False)
    times: list[float] = []
    for index in indices:
        row = features.iloc[[index]]
        start = time.perf_counter()
        model.predict_proba(row)
        times.append((time.perf_counter() - start) * 1000.0)
    return float(np.percentile(times, 95))
