"""Data-light guards for the committed IEEE P6 package (config/parity/manifest)."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path

from ml.common.paths import ML_DIR
from ml.ieee.artifact_contract import IeeeUncertaintyConfig

PACKAGE = ML_DIR / "training" / "package_ieee"
DOCS = ML_DIR / "training" / "docs"


def test_package_files_exist_and_config_valid() -> None:
    for name in (
        "uncertainty_config.json",
        "metrics_summary.json",
        "model_card.md",
        "parity_cases.json",
        "feature_list_v1_ieee.md",
        "MANIFEST.json",
    ):
        assert (PACKAGE / name).is_file(), name
    config = IeeeUncertaintyConfig.load(PACKAGE / "uncertainty_config.json")
    config.validate()
    assert config.model_name == "ieee-cis-fraud-detector"
    assert config.model_family == "IEEE_CIS"
    assert config.method == "budget_constrained"
    assert config.review_budget == 0.10
    assert config.reject_budget == 0.005
    assert config.q_hat_legit > config.q_hat_fraud or config.q_hat_legit + config.q_hat_fraud > 1
    assert config.feature_list_version == "ieee-v1"


def test_package_manifest_hashes_config_and_lists_files() -> None:
    manifest = json.loads((PACKAGE / "MANIFEST.json").read_text())
    assert manifest["model_name"] == "ieee-cis-fraud-detector"
    assert manifest["data_source"] == "ieee-cis"
    config_sha = hashlib.sha256(
        (PACKAGE / "uncertainty_config.json").read_bytes()
    ).hexdigest()
    assert manifest["uncertainty_config_sha256"] == config_sha
    for name in manifest["files"]:
        assert (PACKAGE / name).is_file()


def test_parity_cases_cover_required_outcomes_and_shapes() -> None:
    payload = json.loads((PACKAGE / "parity_cases.json").read_text())
    cases = payload["cases"]
    assert len(cases) == 9
    names = {c["name"] for c in cases}
    assert {
        "approve_cold_start_us",
        "approve_known_history_us",
        "review_mid_risk_us",
        "reject_high_risk",
        "review_non_us_missing_country",
        "synthetic_all_optional_nulls",
        "synthetic_unknown_domain_region",
        "synthetic_high_history_anomaly",
        "synthetic_apparel_S",
    } <= names
    sets = [tuple(c["expected"]["prediction_set"]) for c in cases]
    assert ("legit",) in sets
    assert ("legit", "fraud") in sets
    assert ("fraud",) in sets
    for case in cases:
        request = case["request"]
        assert request["schema_version"] == "1.0"
        assert request["request_id"]
        assert "features" in request
        expected = case["expected"]
        assert set(expected) >= {
            "fraud_probability",
            "prediction_set",
            "action",
            "uncertainty_score",
        }


def test_feature_list_package_copy_matches_docs() -> None:
    assert (PACKAGE / "feature_list_v1_ieee.md").read_text() == (
        DOCS / "feature_list_v1_ieee.md"
    ).read_text()


def test_package_config_matches_draft_docs_config() -> None:
    package_cfg = IeeeUncertaintyConfig.load(PACKAGE / "uncertainty_config.json")
    docs_cfg = IeeeUncertaintyConfig.load(DOCS / "uncertainty_config_ieee.json")
    assert package_cfg.to_dict() == docs_cfg.to_dict()
