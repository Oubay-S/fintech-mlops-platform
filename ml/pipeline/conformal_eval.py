"""Read-only Conformal Prediction verification module (MLOps — Role 5).

IMPORTANT BOUNDARY:
- Conformal calibration (`q_hat_fraud`, `q_hat_legit`) belongs strictly to the Data Scientist (Role 4).
- This module NEVER recalibrates or alters conformal thresholds.
- It verifies:
  1. Schema validity and SHA-256 cryptographic coupling of `uncertainty_config.json`.
  2. Empirical coverage on the test split (`coverage_legit` and `coverage_fraud` >= `1 - alpha - tolerance`).
  3. Operational human-review budget (`expected_review_rate <= max_expected_review_rate`, i.e. <= 5%).
"""

from __future__ import annotations

import argparse
import json
import math
import sys
from dataclasses import asdict, dataclass, field
from typing import Any

import numpy as np

from ml.common.artifact_contract import UncertaintyConfigContract

from .mlflow_config import (
    CANDIDATE_ALIAS,
    DEFAULT_MODEL_FAMILY,
    EXIT_GATE_FAILURE,
    EXIT_INFRA_ERROR,
    EXIT_SUCCESS,
    MODEL_FAMILIES,
    GateThresholds,
    ModelFamilySpec,
    PipelineInfraError,
    download_json_artifact,
    get_model_family,
    load_gate_thresholds,
    resolve_target_run,
    resolve_tracking_uri,
    validate_no_cross_family_override,
)
from .model_families import load_family_contract


@dataclass(frozen=True)
class ConformalEvalResult:
    """Result of read-only conformal verification for a candidate MLflow run."""

    passed: bool
    run_id: str
    method: str
    confidence_level: float | None
    min_required_coverage: float | None
    q_hat_fraud: float
    q_hat_legit: float
    coverage_legit: float | None
    coverage_fraud: float | None
    expected_review_rate: float
    max_expected_review_rate: float
    sha256_verified: bool
    failures: list[str] = field(default_factory=list)

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


def evaluate_existing_thresholds_on_split(
    *,
    p_fraud: np.ndarray,
    y_true: np.ndarray,
    config: UncertaintyConfigContract,
) -> dict[str, float]:
    """Evaluate pre-calibrated `config` thresholds on `(p_fraud, y_true)` without recalibrating."""
    probs = np.asarray(p_fraud, dtype=float)
    labels = np.asarray(y_true, dtype=int)
    if len(probs) == 0 or len(probs) != len(labels):
        raise ValueError(
            "p_fraud and y_true must be non-empty arrays of identical length."
        )

    include_legit = probs <= config.q_hat_legit
    include_fraud = (1.0 - probs) <= config.q_hat_fraud
    set_sizes = include_legit.astype(int) + include_fraud.astype(int)

    legit_mask = labels == 0
    fraud_mask = labels == 1
    if not np.any(legit_mask) or not np.any(fraud_mask):
        raise ValueError(
            "Both legitimate (0) and fraud (1) samples must be present in y_true "
            "to compute Mondrian class-conditional empirical coverage."
        )

    cov_legit = float(np.mean(include_legit[legit_mask]))
    cov_fraud = float(np.mean(include_fraud[fraud_mask]))
    model_uncertain_rate = float(np.mean(set_sizes != 1))

    return {
        "coverage_legit": cov_legit,
        "coverage_fraud": cov_fraud,
        "model_uncertain_rate": model_uncertain_rate,
        "expected_review_rate": model_uncertain_rate,
        "avg_set_size": float(np.mean(set_sizes)),
    }


def verify_conformal_artifact_and_coverage(
    *,
    run_id: str,
    run_tags: dict[str, str],
    run_metrics: dict[str, float],
    raw_config: dict[str, Any],
    raw_bytes: bytes,
    thresholds: GateThresholds,
    family: str | ModelFamilySpec = DEFAULT_MODEL_FAMILY,
) -> ConformalEvalResult:
    """Validate `uncertainty_config.json` integrity, SHA-256 coupling, coverage, and review budget."""
    spec = get_model_family(family)
    contract = load_family_contract(spec)

    try:
        config = contract.parse_uncertainty_config(raw_config)
        computed_sha = contract.compute_uncertainty_sha256(config)
    except Exception as exc:
        raise PipelineInfraError(
            f"Malformed {contract.uncertainty_config_artifact} for family '{spec.name}' "
            f"in run '{run_id}': {exc}"
        ) from exc

    failures: list[str] = []

    # 1. Verify atomic SHA-256 coupling with the run tag (mandatory for every family)
    expected_sha256 = run_tags.get(contract.uncertainty_sha256_tag, "").strip()
    sha256_ok = False
    if not expected_sha256:
        failures.append(
            f"Missing required atomic tag '{contract.uncertainty_sha256_tag}' on MLflow run '{run_id}'."
        )
    else:
        sha256_ok = bool(
            contract.verify_uncertainty_sha256(
                expected_sha256=expected_sha256,
                config=config,
                raw_bytes=raw_bytes,
                raw_dict=raw_config,
            )
        )
        if not sha256_ok:
            failures.append(
                f"SHA-256 mismatch for '{contract.uncertainty_config_artifact}': tag {expected_sha256} "
                f"does not match artifact digest {computed_sha}."
            )

    def _finite_metric(val: Any) -> float | None:
        if val is None or isinstance(val, bool) or not isinstance(val, (int, float)):
            return None
        fval = float(val)
        return fval if math.isfinite(fval) else None

    # 2. Extract empirical coverage and review rate (PaySim permits legacy fallback; IEEE is strict)
    summary = getattr(config, "metrics_summary", {})
    if not isinstance(summary, dict):
        summary = {}

    if spec.allow_uncertainty_metrics_fallback:
        cov_legit = _finite_metric(
            run_metrics.get("coverage_legit", summary.get("coverage_legit"))
        )
        cov_fraud = _finite_metric(
            run_metrics.get("coverage_fraud", summary.get("coverage_fraud"))
        )
        review_raw = run_metrics.get("expected_review_rate")
        if review_raw is None and spec.allow_legacy_review_metric_alias:
            review_raw = run_metrics.get("human_review_rate_transfer_cashout")
        if review_raw is None:
            review_raw = summary.get("expected_review_rate")
        review_rate = _finite_metric(review_raw)
    else:
        cov_legit = _finite_metric(run_metrics.get("coverage_legit"))
        cov_fraud = _finite_metric(run_metrics.get("coverage_fraud"))
        review_rate = _finite_metric(run_metrics.get("expected_review_rate"))

    min_required_cov: float | None = None
    if thresholds.require_empirical_coverage:
        if config.confidence_level is None:
            failures.append(
                f"Missing 'confidence_level' for run '{run_id}' while require_empirical_coverage is true."
            )
        else:
            min_required_cov = float(
                config.confidence_level - thresholds.finite_sample_tolerance
            )
            if cov_legit is None:
                failures.append(
                    f"Missing empirical finite 'coverage_legit' for run '{run_id}'."
                )
            elif cov_legit < min_required_cov:
                failures.append(
                    f"Empirical coverage_legit ({cov_legit:.4f}) is below required target "
                    f"({min_required_cov:.4f} for confidence_level={config.confidence_level})."
                )

            if cov_fraud is None:
                failures.append(
                    f"Missing empirical finite 'coverage_fraud' for run '{run_id}'."
                )
            elif cov_fraud < min_required_cov:
                failures.append(
                    f"Empirical coverage_fraud ({cov_fraud:.4f}) is below required target "
                    f"({min_required_cov:.4f} for confidence_level={config.confidence_level})."
                )

    if review_rate is None:
        failures.append(f"Missing finite 'expected_review_rate' for run '{run_id}'.")
        resolved_review = -1.0
    else:
        resolved_review = review_rate
        if resolved_review > thresholds.max_expected_review_rate:
            failures.append(
                f"Operational review rate ({resolved_review:.4f}) exceeds maximum budget "
                f"({thresholds.max_expected_review_rate:.4f})."
            )

    return ConformalEvalResult(
        passed=len(failures) == 0,
        run_id=run_id,
        method=config.method,
        confidence_level=config.confidence_level,
        min_required_coverage=min_required_cov,
        q_hat_fraud=config.q_hat_fraud,
        q_hat_legit=config.q_hat_legit,
        coverage_legit=cov_legit,
        coverage_fraud=cov_fraud,
        expected_review_rate=resolved_review,
        max_expected_review_rate=thresholds.max_expected_review_rate,
        sha256_verified=sha256_ok,
        failures=failures,
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--model-family",
        choices=tuple(MODEL_FAMILIES.keys()),
        default=DEFAULT_MODEL_FAMILY,
        help=f"Model family to verify (default: {DEFAULT_MODEL_FAMILY})",
    )
    parser.add_argument(
        "--alias", default=None, help="Model Registry alias (e.g. candidate)"
    )
    parser.add_argument("--run-id", default=None, help="Explicit MLflow run_id")
    parser.add_argument(
        "--model-name", default=None, help="Registered model name override"
    )
    parser.add_argument(
        "--tracking-uri", default=None, help="MLflow tracking URI override"
    )
    parser.add_argument(
        "--thresholds", default=None, help="Path to gate thresholds YAML"
    )
    args = parser.parse_args(argv)

    try:
        spec = get_model_family(args.model_family)
        contract = load_family_contract(spec)
        validate_no_cross_family_override(
            family=spec,
            model_name=args.model_name,
            thresholds_path=args.thresholds,
        )
        thresholds = load_gate_thresholds(args.thresholds, family=spec)
        tracking_uri = resolve_tracking_uri(args.tracking_uri)
        alias = args.alias if (args.alias or args.run_id) else CANDIDATE_ALIAS
        target = resolve_target_run(
            tracking_uri=tracking_uri,
            model_name=args.model_name or thresholds.model_name,
            alias=alias,
            run_id=args.run_id,
        )
        raw_config, raw_bytes = download_json_artifact(
            tracking_uri=tracking_uri,
            run_id=target.run_id,
            artifact_path=contract.uncertainty_config_artifact,
        )
        result = verify_conformal_artifact_and_coverage(
            run_id=target.run_id,
            run_tags=dict(target.run.data.tags),
            run_metrics={k: float(v) for k, v in target.run.data.metrics.items()},
            raw_config=raw_config,
            raw_bytes=raw_bytes,
            thresholds=thresholds,
            family=spec,
        )
        print(json.dumps(result.to_dict(), indent=2))
        return EXIT_SUCCESS if result.passed else EXIT_GATE_FAILURE
    except PipelineInfraError as exc:
        print(json.dumps({"status": "INFRA_ERROR", "error": str(exc)}), file=sys.stderr)
        return EXIT_INFRA_ERROR


if __name__ == "__main__":
    raise SystemExit(main())
