"""Artifact contract for the IEEE-CIS V3 checkout model.

Separate from ``ml.common.artifact_contract`` (PaySim) because the IEEE model
has its own feature signature, model family and review budget. Role 5's IEEE
serving deployment imports this module; PaySim validation remains untouched.
"""

from __future__ import annotations

import hashlib
import json
from dataclasses import asdict, dataclass, field, fields
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from .schema import (
    CONTRACT_FEATURES,
    DERIVED_FEATURES,
    FEATURE_COLUMNS,
)

IEEE_MODEL_NAME = "ieee-cis-fraud-detector"
IEEE_EXPERIMENT_NAME = "ieee-cis-fraud-benchmark"
IEEE_DATA_SOURCE = "ieee-cis"
IEEE_DATASET_VERSION = "ieee_cis_v1"
IEEE_FEATURE_LIST_VERSION = "ieee-v1"
IEEE_MODEL_FAMILY = "IEEE_CIS"
IEEE_MODEL_ARTIFACT_PATH = "model"
IEEE_UNCERTAINTY_CONFIG_FILENAME = "uncertainty_config.json"
IEEE_STATISTICAL_VALIDATION_FILENAME = "statistical_validation.json"
IEEE_TARGET_REVIEW_RATE = 0.10
IEEE_ARTIFACT_SCHEMA_VERSION = "1.0"
IEEE_CANDIDATE_ALIAS = "candidate"
IEEE_STAGING_ALIAS = "staging"
IEEE_PRODUCTION_ALIAS = "production"
IEEE_PREVIOUS_ALIAS = "previous"


def _utc_now() -> str:
    return datetime.now(UTC).isoformat()


@dataclass
class IeeeUncertaintyConfig:
    """Conformal/artifact configuration for ``ieee-cis-fraud-detector``.

    Prediction-set semantics (Mondrian):
    - ``legit`` in set iff ``p_fraud <= q_hat_legit``
    - ``fraud`` in set iff ``1 - p_fraud <= q_hat_fraud``
    """

    method: str = "mondrian_conformal"
    confidence_level: float | None = 0.95
    target_review_rate: float = IEEE_TARGET_REVIEW_RATE
    q_hat_fraud: float = 0.60
    q_hat_legit: float = 0.85
    high_uncertainty_score_threshold: float = 0.50
    algorithm: str = "UnknownClassifier"
    trained_at: str = field(default_factory=_utc_now)
    feature_names: list[str] = field(default_factory=lambda: list(FEATURE_COLUMNS))
    transformed_feature_names: list[str] = field(default_factory=list)
    contract_features: list[str] = field(default_factory=lambda: list(CONTRACT_FEATURES))
    derived_features: list[str] = field(default_factory=lambda: list(DERIVED_FEATURES))
    metrics_summary: dict[str, Any] = field(default_factory=dict)
    schema_version: str = IEEE_ARTIFACT_SCHEMA_VERSION
    model_name: str = IEEE_MODEL_NAME
    model_family: str = IEEE_MODEL_FAMILY
    dataset_version: str = IEEE_DATASET_VERSION
    feature_list_version: str = IEEE_FEATURE_LIST_VERSION
    eval_population: str = (
        "IEEE-CIS train, chronological fit/calibration/test split (V3 proxy)"
    )
    calibration_rows: int = 0
    calibration_frauds: int = 0
    calibration_method: str = "platt"
    review_budget: float = 0.10
    reject_budget: float = 0.005

    def __post_init__(self) -> None:
        if not self.feature_names:
            self.feature_names = list(CONTRACT_FEATURES + DERIVED_FEATURES)
        if not self.contract_features:
            self.contract_features = list(CONTRACT_FEATURES)
        if not self.derived_features:
            self.derived_features = list(DERIVED_FEATURES)

    def validate(self) -> None:
        if self.method not in (
            "split_conformal",
            "mondrian_conformal",
            "ensemble_bootstrap",
            "budget_constrained",
        ):
            raise ValueError(f"Unsupported uncertainty method: {self.method}")
        if self.method == "budget_constrained":
            if self.confidence_level is not None:
                raise ValueError(
                    "confidence_level must be null for method='budget_constrained' "
                    "(not a formal conformal coverage guarantee)"
                )
        else:
            if self.confidence_level is None or not 0.5 <= self.confidence_level <= 0.999:
                raise ValueError(
                    f"confidence_level out of range [0.5, 0.999]: {self.confidence_level}"
                )
        if not 0.0 < self.target_review_rate < 1.0:
            raise ValueError(
                f"target_review_rate must be in (0, 1): {self.target_review_rate}"
            )
        for name in ("q_hat_fraud", "q_hat_legit"):
            value = getattr(self, name)
            if not 0.0 < value <= 1.0:
                raise ValueError(f"{name} must be in (0, 1]: {value}")
        if not self.contract_features or not self.derived_features:
            raise ValueError("contract_features and derived_features must be non-empty")
        expected_input = list(CONTRACT_FEATURES + DERIVED_FEATURES)
        if list(self.feature_names) != expected_input:
            raise ValueError(
                f"Feature signature mismatch: model expects {self.feature_names}, "
                f"pipeline produces {expected_input}"
            )
        if list(self.contract_features) != list(CONTRACT_FEATURES):
            raise ValueError(
                f"contract_features mismatch: {self.contract_features} != {CONTRACT_FEATURES}"
            )
        if list(self.derived_features) != list(DERIVED_FEATURES):
            raise ValueError(
                f"derived_features mismatch: {self.derived_features} != {DERIVED_FEATURES}"
            )
        if self.model_family != IEEE_MODEL_FAMILY:
            raise ValueError(f"model_family must be {IEEE_MODEL_FAMILY}: {self.model_family}")
        if not self.transformed_feature_names:
            raise ValueError("transformed_feature_names must be non-empty")
        if not 0.0 < self.review_budget < 1.0:
            raise ValueError(f"review_budget must be in (0, 1): {self.review_budget}")
        if not 0.0 <= self.reject_budget < self.review_budget:
            raise ValueError(
                f"reject_budget must be in [0, review_budget): {self.reject_budget}"
            )

    def to_dict(self) -> dict[str, Any]:
        self.validate()
        return asdict(self)

    def sha256(self) -> str:
        return compute_uncertainty_sha256(self.to_dict())

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "IeeeUncertaintyConfig":
        """Strictly parse a config; missing or unknown keys fail immediately.

        No defaults are filled: Role 5's serving/pipeline loader must reject a
        truncated or drifted artifact rather than silently inventing thresholds.
        """
        if not isinstance(data, dict):
            raise TypeError("IEEE uncertainty config must be a JSON object")
        required = {f.name for f in fields(cls)}
        missing = sorted(required - set(data))
        if missing:
            raise ValueError(
                f"Missing required IEEE uncertainty config key(s): {missing}"
            )
        extra = sorted(set(data) - required)
        if extra:
            raise ValueError(
                f"Unknown IEEE uncertainty config key(s): {extra}"
            )

        def _metric(value: Any) -> Any:
            if value is None or isinstance(value, (bool, int, float)):
                return value
            return float(value)

        metrics_summary = data["metrics_summary"]
        if not isinstance(metrics_summary, dict):
            raise TypeError("metrics_summary must be a JSON object")
        raw_confidence = data["confidence_level"]
        config = cls(
            method=str(data["method"]),
            confidence_level=(
                None if raw_confidence is None else float(raw_confidence)
            ),
            target_review_rate=float(data["target_review_rate"]),
            q_hat_fraud=float(data["q_hat_fraud"]),
            q_hat_legit=float(data["q_hat_legit"]),
            high_uncertainty_score_threshold=float(
                data["high_uncertainty_score_threshold"]
            ),
            algorithm=str(data["algorithm"]),
            trained_at=str(data["trained_at"]),
            feature_names=list(data["feature_names"]),
            transformed_feature_names=list(data["transformed_feature_names"]),
            contract_features=list(data["contract_features"]),
            derived_features=list(data["derived_features"]),
            metrics_summary={
                str(key): _metric(value)
                for key, value in metrics_summary.items()
            },
            schema_version=str(data["schema_version"]),
            model_name=str(data["model_name"]),
            model_family=str(data["model_family"]),
            dataset_version=str(data["dataset_version"]),
            feature_list_version=str(data["feature_list_version"]),
            eval_population=str(data["eval_population"]),
            calibration_rows=int(data["calibration_rows"]),
            calibration_frauds=int(data["calibration_frauds"]),
            calibration_method=str(data["calibration_method"]),
            review_budget=float(data["review_budget"]),
            reject_budget=float(data["reject_budget"]),
        )
        config.validate()
        return config

    def save(self, path: str | Path) -> Path:
        path = Path(path)
        path.write_text(json.dumps(self.to_dict(), indent=2) + "\n", encoding="utf-8")
        return path

    @classmethod
    def load(cls, path: str | Path) -> "IeeeUncertaintyConfig":
        return cls.from_dict(json.loads(Path(path).read_text(encoding="utf-8")))


def compute_uncertainty_sha256(
    config: IeeeUncertaintyConfig | dict[str, Any],
) -> str:
    """Canonical SHA-256 over the normalized IEEE uncertainty config."""
    if isinstance(config, IeeeUncertaintyConfig):
        payload = config.to_dict()
    else:
        payload = IeeeUncertaintyConfig.from_dict(config).to_dict()
    canonical = json.dumps(payload, sort_keys=True, separators=(",", ":")).encode(
        "utf-8"
    )
    return hashlib.sha256(canonical).hexdigest()


def verify_uncertainty_sha256(
    *,
    expected_sha256: str,
    config: IeeeUncertaintyConfig,
    raw_bytes: bytes | None = None,
    raw_dict: dict[str, Any] | None = None,
) -> bool:
    """Verify a recorded config digest against normalized/raw forms."""
    expected = expected_sha256.strip().lower()
    if not expected:
        return False
    if compute_uncertainty_sha256(config).lower() == expected:
        return True
    if raw_dict is not None:
        canonical = json.dumps(raw_dict, sort_keys=True, separators=(",", ":")).encode(
            "utf-8"
        )
        if hashlib.sha256(canonical).hexdigest().lower() == expected:
            return True
    return bool(
        raw_bytes is not None
        and hashlib.sha256(raw_bytes).hexdigest().lower() == expected
    )


def prediction_set(
    p_fraud: float, config: IeeeUncertaintyConfig
) -> list[str]:
    """Mondrian/split-conformal prediction set for one fraud probability."""
    if not 0.0 <= p_fraud <= 1.0:
        raise ValueError("p_fraud must be in [0, 1]")
    result: list[str] = []
    if p_fraud <= config.q_hat_legit:
        result.append("legit")
    if (1.0 - p_fraud) <= config.q_hat_fraud:
        result.append("fraud")
    return result


def suggested_action(labels: list[str]) -> str:
    """Advisory action; Risk E1-E5 owns the final decision."""
    if labels == ["fraud"]:
        return "BLOCK"
    if labels == ["legit"]:
        return "ALLOW"
    return "HUMAN_REVIEW"
