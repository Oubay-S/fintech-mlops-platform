"""Data-light tests for IEEE evaluation helpers (Part 2, P3)."""
from __future__ import annotations

import numpy as np
import pandas as pd

from ml.ieee.evaluation import (
    binary_metrics,
    calibration_bins,
    expected_calibration_error,
    slice_metrics,
)


def test_binary_metrics_shape_and_values() -> None:
    y = np.array([0, 0, 1, 1])
    probs = np.array([0.1, 0.6, 0.4, 0.9])
    m = binary_metrics(y, probs, threshold=0.5)
    assert m["rows"] == 4
    assert m["frauds"] == 2
    assert m["precision"] == 0.5
    assert m["recall"] == 0.5
    assert m["confusion_matrix"] == {"tn": 1, "fp": 1, "fn": 1, "tp": 1}
    assert m["roc_auc"] == 0.75
    assert m["pr_auc"] is not None


def test_single_class_slice_auc_none() -> None:
    y = np.array([0, 0, 0])
    probs = np.array([0.01, 0.02, 0.03])
    m = binary_metrics(y, probs)
    assert m["roc_auc"] is None
    assert m["pr_auc"] is None


def test_calibration_error() -> None:
    y = np.array([0, 0, 1, 1])
    probs = np.array([0.0, 0.0, 1.0, 1.0])
    bins = calibration_bins(y, probs, n_bins=10)
    assert len(bins) == 2
    assert expected_calibration_error(y, probs, n_bins=10) == 0.0
    bad = expected_calibration_error(y, np.array([1.0, 1.0, 0.0, 0.0]))
    assert bad == 1.0


def test_slice_metrics() -> None:
    features = pd.DataFrame({"buyer_tx_count": [0, 0, 1, 1]})
    y = np.array([0, 1, 0, 1])
    probs = np.array([0.1, 0.6, 0.4, 0.9])
    mask = features["buyer_tx_count"].to_numpy() == 0
    row = slice_metrics(features, y, probs, mask, "history:cold_start")
    assert row["name"] == "history:cold_start"
    assert row["rows"] == 2
    assert "ece" in row
