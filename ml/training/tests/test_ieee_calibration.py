"""Data-light tests for IEEE P5 calibration/conformal/policy helpers."""
from __future__ import annotations

import numpy as np
import pytest

from ml.ieee.artifact_contract import IeeeUncertaintyConfig
from ml.ieee.calibration import (
    IeeeCalibratedModel,
    IeeeProbabilityCalibrator,
    budget_thresholds,
    conformal_quantile,
    decision_mix,
    fit_calibrator_candidates,
    mondrian_q_hats,
)
from ml.ieee.artifact_contract import prediction_set


def test_calibrators_shape_and_monotonic() -> None:
    rng = np.random.default_rng(0)
    y = rng.integers(0, 2, size=500)
    raw = np.clip(y * 0.2 + rng.uniform(0, 0.8, size=500), 0, 1)
    for method in ("identity", "isotonic", "platt"):
        cal = IeeeProbabilityCalibrator.fit(raw, y, method)
        out = cal.transform(raw)
        assert out.shape == raw.shape
        assert np.all(out >= 0) and np.all(out <= 1)
    # isotonic is monotonic on sorted input
    iso = IeeeProbabilityCalibrator.fit(raw, y, "isotonic")
    grid = np.linspace(0, 1, 20)
    assert np.all(np.diff(iso.transform(grid)) >= -1e-12)


def test_select_calibrator_candidates() -> None:
    y = np.array([0, 0, 0, 1, 1, 1])
    raw = np.array([0.1, 0.2, 0.6, 0.4, 0.8, 0.9])
    method, candidates = fit_calibrator_candidates(raw, y, raw, y)
    assert method in {"identity", "isotonic", "platt"}
    assert set(candidates) == {"identity", "isotonic", "platt"}
    assert all("brier" in v and "ece" in v for v in candidates.values())


def test_conformal_quantile_and_mondrian() -> None:
    scores = np.arange(1, 10, dtype=float)  # 9 values
    # confidence 0.8: alpha=.2; k=ceil(10*.8)=8 -> 8th smallest = 8
    assert conformal_quantile(scores, 0.8) == 8.0
    y = np.array([0, 0, 1, 1])
    probs = np.array([0.1, 0.2, 0.8, 0.9])
    q = mondrian_q_hats(y, probs, 0.5)
    assert q["n_legit"] == 2 and q["n_fraud"] == 2
    assert 0.0 <= q["q_hat_legit"] <= 1.0
    assert 0.0 <= q["q_hat_fraud"] <= 1.0


def test_decision_mix_and_budget_thresholds() -> None:
    y = np.array([0, 0, 1, 1])
    probs = np.array([0.05, 0.5, 0.6, 0.95])
    # q_legit=0.1, q_fraud=0.6 -> legit in iff p<=0.1; fraud in iff p>=0.4
    mix = decision_mix(y, probs, q_hat_legit=0.1, q_hat_fraud=0.6)
    # legit in iff p<=0.1; fraud in iff p>=0.4:
    # row1 p=.05 -> {legit}; rows2-4 (.5,.6,.95) -> {fraud}.
    assert mix["E3_rejected"] == 3
    assert mix["E4_review"] == 0
    assert mix["E5_approved"] == 1
    assert mix["E3_rejected"] + mix["E4_review"] + mix["E5_approved"] == 4
    assert mix["frauds_caught"] == 2
    assert mix["frauds_E5_missed"] == 0

    cal_probs = np.linspace(0.0, 0.9, 100)
    band = budget_thresholds(cal_probs, review_budget=0.10, reject_budget=0.005)
    assert band["t_high"] > band["t_low"]
    assert band["q_hat_legit"] == pytest.approx(band["t_high"])
    assert band["q_hat_fraud"] == pytest.approx(1 - band["t_low"])
    # prediction set semantic matches approve/review/reject split
    cfg = IeeeUncertaintyConfig(
        method="budget_constrained",
        q_hat_legit=band["q_hat_legit"],
        q_hat_fraud=band["q_hat_fraud"],
        confidence_level=None,
    )
    assert prediction_set(band["t_low"] * 0.5, cfg) == ["legit"]
    assert set(prediction_set((band["t_low"] + band["t_high"]) / 2, cfg)) == {
        "legit",
        "fraud",
    }
    assert prediction_set(min(1.0, band["t_high"] + 0.01), cfg) == ["fraud"]


def test_calibrated_model_wrapper_shapes() -> None:
    class DummyPipeline:
        named_steps = {}

        def predict_proba(self, X):
            p = np.array([0.2, 0.8])
            return np.column_stack([1 - p, p])

    calibrator = IeeeProbabilityCalibrator(method="identity")
    model = IeeeCalibratedModel(DummyPipeline(), calibrator)
    out = model.predict_proba(None)
    assert out.shape == (2, 2)
    assert np.allclose(out.sum(axis=1), 1.0)
    assert model.predict(None).tolist() == [0, 1]
    assert model.raw_predict_proba(None).tolist() == [0.2, 0.8]
