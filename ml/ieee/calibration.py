"""Probability calibration and conformal/policy helpers for IEEE-CIS P5.

- ``IeeeProbabilityCalibrator``: identity / isotonic / Platt (logit logistic)
  on raw model probabilities, fit on a dedicated calibration subset.
- ``mondrian_q_hats``: finite-sample class-conditional split-conformal
  quantiles (Mondrian).
- ``budget_thresholds``: calibrated risk-band thresholds meeting an E4
  review budget (used when standard high-confidence conformal is too wide).
- ``decision_mix``: V3 E1-E5 decision-level simulation (no R5).
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

import numpy as np
from sklearn.isotonic import IsotonicRegression
from sklearn.linear_model import LogisticRegression


def _clip(p: np.ndarray) -> np.ndarray:
    return np.clip(np.asarray(p, dtype=float), 1e-6, 1.0 - 1e-6)


def _logit(p: np.ndarray) -> np.ndarray:
    clipped = _clip(p)
    return np.log(clipped / (1.0 - clipped))


@dataclass
class IeeeProbabilityCalibrator:
    """Picklable probability calibrator (identity / isotonic / platt)."""

    method: str = "platt"
    isotonic_: IsotonicRegression | None = None
    platt_: LogisticRegression | None = None

    @classmethod
    def fit(
        cls,
        raw_probs: np.ndarray,
        y_true: np.ndarray,
        method: str = "platt",
    ) -> "IeeeProbabilityCalibrator":
        raw = np.asarray(raw_probs, dtype=float)
        y = np.asarray(y_true, dtype=int)
        if method == "identity":
            return cls(method="identity")
        if method == "isotonic":
            iso = IsotonicRegression(out_of_bounds="clip", y_min=0.0, y_max=1.0)
            iso.fit(raw, y)
            return cls(method="isotonic", isotonic_=iso)
        if method == "platt":
            lr = LogisticRegression(C=1.0, solver="lbfgs", max_iter=1000)
            lr.fit(_logit(raw).reshape(-1, 1), y)
            return cls(method="platt", platt_=lr)
        raise ValueError(f"Unknown calibrator method: {method}")

    def transform(self, raw_probs: np.ndarray) -> np.ndarray:
        raw = np.asarray(raw_probs, dtype=float)
        if self.method == "identity":
            return np.clip(raw, 0.0, 1.0)
        if self.method == "isotonic":
            if self.isotonic_ is None:
                raise ValueError("isotonic calibrator not fitted")
            return np.clip(self.isotonic_.predict(raw), 0.0, 1.0)
        if self.method == "platt":
            if self.platt_ is None:
                raise ValueError("platt calibrator not fitted")
            return np.clip(
                self.platt_.predict_proba(_logit(raw).reshape(-1, 1))[:, 1],
                0.0,
                1.0,
            )
        raise ValueError(f"Unknown calibrator method: {self.method}")

    def predict_proba(self, raw_probs: np.ndarray) -> np.ndarray:
        return self.transform(raw_probs)


class IeeeCalibratedModel:
    """Serving/package wrapper: base pipeline + probability calibrator.

    ``predict_proba`` returns calibrated two-class probabilities; the raw
    preprocessor/classifier steps remain accessible via ``named_steps``.
    Picklable by joblib with the rest of the artifact.
    """

    def __init__(
        self,
        base_pipeline: Any,
        calibrator: IeeeProbabilityCalibrator,
    ) -> None:
        self.base_pipeline = base_pipeline
        self.calibrator = calibrator

    @property
    def named_steps(self) -> dict[str, Any]:
        return dict(getattr(self.base_pipeline, "named_steps", {}))

    def raw_predict_proba(self, X: Any) -> np.ndarray:
        return np.asarray(self.base_pipeline.predict_proba(X)[:, 1], dtype=float)

    def predict_proba(self, X: Any) -> np.ndarray:
        raw = self.raw_predict_proba(X)
        p = np.clip(self.calibrator.transform(raw), 0.0, 1.0)
        return np.column_stack([1.0 - p, p])

    def predict(self, X: Any) -> np.ndarray:
        return (self.predict_proba(X)[:, 1] >= 0.5).astype(int)


def fit_calibrator_candidates(
    raw_prob_fit: np.ndarray,
    y_fit: np.ndarray,
    raw_prob_eval: np.ndarray,
    y_eval: np.ndarray,
    *,
    methods: tuple[str, ...] = ("identity", "isotonic", "platt"),
) -> tuple[str, dict[str, dict[str, Any]]]:
    """Fit candidate calibrators on fit subset and score them on eval subset."""
    from sklearn.metrics import brier_score_loss

    from .evaluation import expected_calibration_error

    candidates: dict[str, dict[str, Any]] = {}
    for method in methods:
        calibrator = IeeeProbabilityCalibrator.fit(raw_prob_fit, y_fit, method)
        probs = calibrator.transform(raw_prob_eval)
        candidates[method] = {
            "calibrator": calibrator,
            "brier": float(brier_score_loss(y_eval, probs)),
            "ece": float(expected_calibration_error(y_eval, probs, n_bins=10)),
            "raw_probs_eval": probs,
        }
    best_method = min(
        candidates,
        key=lambda m: (candidates[m]["brier"], candidates[m]["ece"]),
    )
    return best_method, candidates


def conformal_quantile(
    scores: np.ndarray,
    confidence: float,
) -> float:
    """Finite-sample split-conformal quantile at coverage ``confidence``.

    k = ceil((n + 1) * (1 - alpha)); return the k-th smallest score (1-indexed);
    if k > n, return 1.0 (upper probability bound).
    """
    if not 0.0 < confidence < 1.0:
        raise ValueError("confidence must be in (0, 1)")
    arr = np.sort(np.asarray(scores, dtype=float))
    n = len(arr)
    if n == 0:
        raise ValueError("Cannot compute conformal quantile on empty scores")
    alpha = 1.0 - confidence
    k = int(np.ceil((n + 1) * (1.0 - alpha)))
    if k <= 0:
        return float(arr[0])
    if k > n:
        return 1.0
    return float(arr[k - 1])


def mondrian_q_hats(
    y_true: np.ndarray,
    probs: np.ndarray,
    confidence: float,
) -> dict[str, Any]:
    """Class-conditional (Mondrian) q-hats.

    legit is in set iff p_fraud <= q_hat_legit;
    fraud is in set iff (1 - p_fraud) <= q_hat_fraud.
    """
    y = np.asarray(y_true, dtype=int)
    p = np.asarray(probs, dtype=float)
    legit_scores = p[y == 0]
    fraud_scores = 1.0 - p[y == 1]
    q_legit = conformal_quantile(legit_scores, confidence)
    q_fraud = conformal_quantile(fraud_scores, confidence)
    return {
        "confidence": float(confidence),
        "alpha": float(1.0 - confidence),
        "q_hat_legit": float(q_legit),
        "q_hat_fraud": float(q_fraud),
        "n_legit": int(len(legit_scores)),
        "n_fraud": int(len(fraud_scores)),
    }


def budget_thresholds(
    probs: np.ndarray,
    *,
    review_budget: float = 0.10,
    reject_budget: float = 0.005,
) -> dict[str, Any]:
    """Thresholds for a calibrated risk band under an E4 review budget.

    Policy shape (no R5):
    - ``{legit}`` iff p <= t_low  -> E5 approve
    - ``{legit, fraud}`` iff t_low < p < t_high -> E4 review
    - ``{fraud}`` iff p >= t_high -> E3 reject

    This corresponds to ``q_hat_legit = t_high`` and
    ``q_hat_fraud = 1 - t_low`` in the shared ``prediction_set`` formula.
    The thresholds are calibrated on the calibration split; this is a
    budget-constrained operating point, not a standard high-confidence
    conformal coverage guarantee.
    """
    if not 0.0 < review_budget < 1.0:
        raise ValueError("review_budget must be in (0, 1)")
    if not 0.0 <= reject_budget < review_budget:
        raise ValueError("reject_budget must be in [0, review_budget)")
    p = np.asarray(probs, dtype=float)
    # Use "higher" quantile so the upper tail is at most the target budget.
    t_low = float(np.quantile(p, 1.0 - review_budget, method="higher"))
    if reject_budget > 0:
        t_high = float(np.quantile(p, 1.0 - reject_budget, method="higher"))
    else:
        t_high = 1.0
    if t_high <= t_low:
        t_high = float(np.nextafter(t_low, np.inf))
    return {
        "review_budget": float(review_budget),
        "reject_budget": float(reject_budget),
        "t_low": t_low,
        "t_high": t_high,
        "q_hat_legit": float(t_high),
        "q_hat_fraud": float(1.0 - t_low),
    }


def decision_mix(
    y_true: np.ndarray,
    probs: np.ndarray,
    q_hat_legit: float,
    q_hat_fraud: float,
) -> dict[str, Any]:
    """Evaluate V3 E1-E5 decision-level metrics (no R5 near-drain rule).

    E3 reject = ``{fraud}``; E4 review = ambiguous ``{legit,fraud}`` or empty;
    E5 approve = ``{legit}``. ``frauds_caught`` = frauds rejected or reviewed
    (not auto-approved); ``frauds_missed`` = frauds auto-approved (E5).
    """
    y = np.asarray(y_true, dtype=int)
    p = np.asarray(probs, dtype=float)
    legit_in = p <= float(q_hat_legit)
    fraud_in = (1.0 - p) <= float(q_hat_fraud)

    both = legit_in & fraud_in
    empty = (~legit_in) & (~fraud_in)
    e3 = fraud_in & (~legit_in)
    e5 = legit_in & (~fraud_in)
    e4 = both | empty

    frauds = y == 1
    legit = y == 0
    n = int(len(y))
    n_fraud = int(frauds.sum())
    n_legit = int(legit.sum())
    fraud_e3 = int((e3 & frauds).sum())
    fraud_e4 = int((e4 & frauds).sum())
    fraud_e5 = int((e5 & frauds).sum())
    legit_e3 = int((e3 & legit).sum())
    legit_e4 = int((e4 & legit).sum())
    legit_e5 = int((e5 & legit).sum())
    sizes = legit_in.astype(int) + fraud_in.astype(int)
    return {
        "rows": n,
        "frauds": n_fraud,
        "legit_rows": n_legit,
        "q_hat_legit": float(q_hat_legit),
        "q_hat_fraud": float(q_hat_fraud),
        "E3_rejected": int(e3.sum()),
        "E3_pct": float(e3.mean() * 100.0) if n else 0.0,
        "E4_review": int(e4.sum()),
        "E4_pct": float(e4.mean() * 100.0) if n else 0.0,
        "E5_approved": int(e5.sum()),
        "E5_pct": float(e5.mean() * 100.0) if n else 0.0,
        "E4_both": int(both.sum()),
        "E4_empty": int(empty.sum()),
        "coverage_legit": float(legit_in[legit].mean()) if n_legit else 0.0,
        "coverage_fraud": float(fraud_in[frauds].mean()) if n_fraud else 0.0,
        "avg_set_size": float(sizes.mean()) if n else 0.0,
        "size_0": int((sizes == 0).sum()),
        "size_1": int((sizes == 1).sum()),
        "size_2": int((sizes == 2).sum()),
        "frauds_E3": fraud_e3,
        "frauds_E4": fraud_e4,
        "frauds_E5_missed": fraud_e5,
        "frauds_caught": fraud_e3 + fraud_e4,
        "frauds_caught_pct": float((fraud_e3 + fraud_e4) / n_fraud * 100.0)
        if n_fraud
        else 0.0,
        "frauds_missed_pct": float(fraud_e5 / n_fraud * 100.0)
        if n_fraud
        else 0.0,
        "legit_E3_rejected": legit_e3,
        "legit_E4_review": legit_e4,
        "legit_E5_approved": legit_e5,
        "legit_false_reject_pct": float(legit_e3 / n_legit * 100.0)
        if n_legit
        else 0.0,
    }
