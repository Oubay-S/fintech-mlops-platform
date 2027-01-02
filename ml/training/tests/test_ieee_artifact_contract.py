"""IEEE-CIS artifact contract tests (Part 2, P2)."""
from __future__ import annotations

import json

import pytest

from ml.ieee.artifact_contract import (
    IEEE_DATA_SOURCE,
    IEEE_EXPERIMENT_NAME,
    IEEE_MODEL_FAMILY,
    IEEE_MODEL_NAME,
    IeeeUncertaintyConfig,
    compute_uncertainty_sha256,
    prediction_set,
    suggested_action,
    verify_uncertainty_sha256,
)
from ml.ieee.schema import CONTRACT_FEATURES, DERIVED_FEATURES, FEATURE_COLUMNS


def test_default_config_is_valid_and_uses_ieee_identity() -> None:
    config = IeeeUncertaintyConfig(transformed_feature_names=["amount_scaled"])
    config.validate()
    assert config.model_name == IEEE_MODEL_NAME == "ieee-cis-fraud-detector"
    assert config.model_family == IEEE_MODEL_FAMILY == "IEEE_CIS"
    assert IEEE_EXPERIMENT_NAME == "ieee-cis-fraud-benchmark"
    assert IEEE_DATA_SOURCE == "ieee-cis"
    assert config.target_review_rate == pytest.approx(0.10)
    assert config.feature_names == CONTRACT_FEATURES + DERIVED_FEATURES
    assert list(FEATURE_COLUMNS) == config.feature_names


def test_prediction_sets_and_actions() -> None:
    config = IeeeUncertaintyConfig(q_hat_legit=0.2, q_hat_fraud=0.2)
    assert prediction_set(0.1, config) == ["legit"]
    assert prediction_set(0.9, config) == ["fraud"]
    assert prediction_set(0.5, config) == []
    both = IeeeUncertaintyConfig(q_hat_legit=0.7, q_hat_fraud=0.7)
    assert prediction_set(0.5, both) == ["legit", "fraud"]
    assert suggested_action(["legit"]) == "ALLOW"
    assert suggested_action(["fraud"]) == "BLOCK"
    assert suggested_action([]) == "HUMAN_REVIEW"


def test_save_load_roundtrip_and_sha_verification(tmp_path) -> None:
    config = IeeeUncertaintyConfig(
        confidence_level=0.95,
        target_review_rate=0.10,
        q_hat_legit=0.30,
        q_hat_fraud=0.99,
        transformed_feature_names=["amount_scaled", "product_W"],
        metrics_summary={"roc_auc": 0.8, "pr_auc": 0.2, "expected_review_rate": 0.09},
        calibration_rows=100,
        calibration_frauds=4,
    )
    path = tmp_path / "uncertainty_config.json"
    config.save(path)
    loaded = IeeeUncertaintyConfig.load(path)
    assert loaded.to_dict() == config.to_dict()
    raw_bytes = path.read_bytes()
    raw_dict = json.loads(raw_bytes)
    digest = compute_uncertainty_sha256(config)
    assert config.sha256() == digest
    assert verify_uncertainty_sha256(
        expected_sha256=digest,
        config=loaded,
        raw_bytes=raw_bytes,
        raw_dict=raw_dict,
    )
    assert not verify_uncertainty_sha256(
        expected_sha256="0" * 64, config=loaded
    )


def test_invalid_config_rejected() -> None:
    with pytest.raises(ValueError, match="Feature signature mismatch"):
        IeeeUncertaintyConfig(feature_names=["amount"]).validate()
    with pytest.raises(ValueError, match="model_family"):
        IeeeUncertaintyConfig(model_family="PAYSIM").validate()
    with pytest.raises(ValueError, match="target_review_rate"):
        IeeeUncertaintyConfig(target_review_rate=0.0).validate()
    with pytest.raises(ValueError, match="Unsupported uncertainty method"):
        IeeeUncertaintyConfig(method="magic").validate()


def test_from_dict_strict_missing_or_extra_key_rejected() -> None:
    base = IeeeUncertaintyConfig(transformed_feature_names=["amount_scaled"]).to_dict()
    missing = dict(base)
    missing.pop("q_hat_legit")
    with pytest.raises(ValueError, match="Missing required"):
        IeeeUncertaintyConfig.from_dict(missing)
    extra = dict(base)
    extra["mystery_field"] = 1
    with pytest.raises(ValueError, match="Unknown"):
        IeeeUncertaintyConfig.from_dict(extra)


def test_budget_constrained_requires_null_confidence() -> None:
    config = IeeeUncertaintyConfig(
        method="budget_constrained",
        confidence_level=None,
        transformed_feature_names=["amount_scaled"],
    )
    config.validate()
    with pytest.raises(ValueError, match="confidence_level must be null"):
        IeeeUncertaintyConfig(
            method="budget_constrained",
            confidence_level=0.90,
            transformed_feature_names=["amount_scaled"],
        ).validate()
    with pytest.raises(ValueError, match="confidence_level"):
        IeeeUncertaintyConfig(
            method="mondrian_conformal",
            confidence_level=None,
            transformed_feature_names=["amount_scaled"],
        ).validate()
