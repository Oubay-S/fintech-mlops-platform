"""Unit tests for multi-family MLOps pipeline isolation (PaySim vs IEEE-CIS)."""

from __future__ import annotations

import hashlib
import io
import json
import sys
import types
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import pytest

from ml.pipeline import fetch_model
from ml.pipeline.conformal_eval import (
    main as conformal_main,
)
from ml.pipeline.conformal_eval import (
    verify_conformal_artifact_and_coverage,
)
from ml.pipeline.fetch_model import (
    extract_and_verify_archive,
    resolve_release_assets,
)
from ml.pipeline.fetch_model import (
    main as fetch_main,
)
from ml.pipeline.mlflow_config import (
    DEFAULT_MODEL_FAMILY,
    EXIT_GATE_FAILURE,
    EXIT_INFRA_ERROR,
    GateThresholds,
    PipelineInfraError,
    get_model_family,
    load_gate_thresholds,
    validate_no_cross_family_override,
)
from ml.pipeline.model_families import MODEL_FAMILIES, load_family_contract
from ml.pipeline.populate_mlflow import main as populate_main
from ml.pipeline.promote_model import main as promote_main
from ml.pipeline.validate_gate import main as gate_main

from .conftest import create_isolated_mlflow_uri, log_test_candidate_run


def _mock_releases_payload() -> list[dict[str, Any]]:
    return [
        {
            "tag_name": "model-ieee-v1.0.0",
            "draft": False,
            "prerelease": False,
            "assets": [
                {
                    "name": "ieee-cis-fraud-detector-v1.0.0.zip",
                    "browser_download_url": "https://example.com/ieee.zip",
                },
                {
                    "name": "ieee-cis-fraud-detector-v1.0.0.zip.sha256",
                    "browser_download_url": "https://example.com/ieee.zip.sha256",
                },
            ],
        },
        {
            "tag_name": "model-ieee-v1.1.0-rc1",
            "draft": False,
            "prerelease": True,
            "assets": [
                {
                    "name": "ieee-cis-fraud-detector-v1.1.0-rc1.zip",
                    "browser_download_url": "https://example.com/ieee-rc.zip",
                },
                {
                    "name": "ieee-cis-fraud-detector-v1.1.0-rc1.zip.sha256",
                    "browser_download_url": "https://example.com/ieee-rc.zip.sha256",
                },
            ],
        },
        {
            "tag_name": "model-v1.1.0-rc1",
            "draft": False,
            "prerelease": True,
            "assets": [
                {
                    "name": "fraud-detector-paysim-v1.1.0-rc1.zip",
                    "browser_download_url": "https://example.com/paysim-rc.zip",
                },
                {
                    "name": "fraud-detector-paysim-v1.1.0-rc1.zip.sha256",
                    "browser_download_url": "https://example.com/paysim-rc.zip.sha256",
                },
            ],
        },
        {
            "tag_name": "model-v1.1.0",
            "draft": False,
            "prerelease": False,
            "assets": [
                {
                    "name": "fraud-detector-paysim-v1.1.0.zip",
                    "browser_download_url": "https://example.com/paysim.zip",
                },
                {
                    "name": "fraud-detector-paysim-v1.1.0.zip.sha256",
                    "browser_download_url": "https://example.com/paysim.zip.sha256",
                },
            ],
        },
        {
            "tag_name": "model-foo",
            "draft": False,
            "prerelease": False,
            "assets": [
                {
                    "name": "fraud-detector-paysim-foo.zip",
                    "browser_download_url": "https://example.com/foo.zip",
                },
                {
                    "name": "fraud-detector-paysim-foo.zip.sha256",
                    "browser_download_url": "https://example.com/foo.zip.sha256",
                },
            ],
        },
    ]


def test_fetch_model_paysim_ignores_ieee_release_and_ieee_ignores_paysim(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    releases = _mock_releases_payload()
    by_tag = {r["tag_name"]: r for r in releases}

    def mock_http_get_bytes(
        url: str, *, accept: str = "application/octet-stream"
    ) -> bytes:
        for tag, payload in by_tag.items():
            if url.endswith(f"/tags/{tag}"):
                return json.dumps(payload).encode("utf-8")
        return json.dumps(releases).encode("utf-8")

    monkeypatch.setattr(fetch_model, "_http_get_bytes", mock_http_get_bytes)

    # Default (paysim) must select model-v1.1.0 even when model-ieee-v1.0.0 is newer
    tag_p, zip_p, sha_p = resolve_release_assets(repo="test/repo", tag="latest")
    assert tag_p == "model-v1.1.0"
    assert zip_p == "https://example.com/paysim.zip"
    assert sha_p == "https://example.com/paysim.zip.sha256"

    # Explicit ieee family must select model-ieee-v1.0.0 and ignore paysim
    tag_i, zip_i, sha_i = resolve_release_assets(
        repo="test/repo", tag="latest", family="ieee"
    )
    assert tag_i == "model-ieee-v1.0.0"
    assert zip_i == "https://example.com/ieee.zip"
    assert sha_i == "https://example.com/ieee.zip.sha256"

    # Cross-family explicit tags must fail fast
    with pytest.raises(PipelineInfraError, match="belongs to model family 'ieee'"):
        resolve_release_assets(
            repo="test/repo", tag="model-ieee-v1.0.0", family="paysim"
        )
    with pytest.raises(PipelineInfraError, match="belongs to model family 'paysim'"):
        resolve_release_assets(repo="test/repo", tag="model-v1.1.0", family="ieee")

    # Malformed tag with valid prefix must fail strict regex
    with pytest.raises(PipelineInfraError, match="Invalid model release tag"):
        resolve_release_assets(repo="test/repo", tag="model-foo", family="paysim")

    # Prerelease tags must still be rejected explicitly
    with pytest.raises(PipelineInfraError, match="prerelease"):
        resolve_release_assets(
            repo="test/repo", tag="model-ieee-v1.1.0-rc1", family="ieee"
        )


def test_fetch_model_rejects_ambiguous_inner_entries(tmp_path: Path) -> None:
    zip_buf = io.BytesIO()
    with zipfile.ZipFile(zip_buf, "w") as zf:
        zf.writestr("a/model/final_contract_model.joblib", b"one")
        zf.writestr("b/model/final_contract_model.joblib", b"two")
        zf.writestr("a/SHA256SUMS", f"{'0' * 64}  model/final_contract_model.joblib\n")
    zip_bytes = zip_buf.getvalue()

    with pytest.raises(PipelineInfraError, match="multiple ambiguous model entries"):
        extract_and_verify_archive(
            zip_bytes=zip_bytes,
            expected_zip_sha256=hashlib.sha256(zip_bytes).hexdigest(),
            output_path=tmp_path / "out.joblib",
        )


def test_ieee_family_fails_fast_without_contract_or_thresholds_exit_2() -> None:
    assert DEFAULT_MODEL_FAMILY == "paysim"
    assert set(MODEL_FAMILIES) == {"paysim", "ieee"}

    with pytest.raises(PipelineInfraError, match="Unknown model family"):
        get_model_family("unknown")

    # Missing ml.ieee.artifact_contract must fail fast (zero fallback to PaySim)
    with pytest.raises(PipelineInfraError, match="Refusing to fall back"):
        load_family_contract("ieee")

    # All 5 CLIs must exit 2 for unfrozen/undelivered IEEE artifacts
    assert fetch_main(["--model-family", "ieee"]) == EXIT_INFRA_ERROR
    assert populate_main(["--model-family", "ieee"]) == EXIT_INFRA_ERROR
    assert conformal_main(["--model-family", "ieee"]) == EXIT_INFRA_ERROR
    assert gate_main(["--model-family", "ieee"]) == EXIT_INFRA_ERROR
    assert promote_main(["--model-family", "ieee"]) == EXIT_INFRA_ERROR


def test_cross_family_overrides_are_rejected(tmp_path: Path) -> None:
    ieee = get_model_family("ieee")
    paysim = get_model_family("paysim")

    with pytest.raises(PipelineInfraError, match="Cross-family override rejected"):
        validate_no_cross_family_override(family=ieee, model_name=paysim.model_name)

    with pytest.raises(PipelineInfraError, match="Cross-family override rejected"):
        validate_no_cross_family_override(family=paysim, model_name=ieee.model_name)

    with pytest.raises(PipelineInfraError, match="Cross-family override rejected"):
        load_gate_thresholds(paysim.thresholds_path, family=ieee)

    # Custom YAML with mismatched model_name must be rejected
    bad_yaml = tmp_path / "bad_ieee.yaml"
    bad_yaml.write_text(
        paysim.thresholds_path.read_text(encoding="utf-8"),
        encoding="utf-8",
    )
    with pytest.raises(PipelineInfraError, match="model_name mismatch"):
        load_gate_thresholds(bad_yaml, family=ieee)


def test_ieee_conformal_eval_disables_paysim_fallbacks(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Verify IEEE uses its own contract module and never reads PaySim fallback metrics/aliases."""

    @dataclass(frozen=True)
    class _FakeIeeeConfig:
        method: str
        confidence_level: float
        q_hat_fraud: float
        q_hat_legit: float
        metrics_summary: dict[str, Any]

        @classmethod
        def from_dict(cls, data: dict[str, Any]) -> _FakeIeeeConfig:
            required = (
                "method",
                "confidence_level",
                "q_hat_fraud",
                "q_hat_legit",
                "metrics_summary",
            )
            missing = [k for k in required if k not in data]
            if missing:
                raise ValueError(f"Missing required keys: {missing}")
            return cls(
                method=str(data["method"]),
                confidence_level=float(data["confidence_level"]),
                q_hat_fraud=float(data["q_hat_fraud"]),
                q_hat_legit=float(data["q_hat_legit"]),
                metrics_summary=dict(data["metrics_summary"]),
            )

    def _ieee_sha(cfg: Any) -> str:
        payload = cfg.__dict__ if hasattr(cfg, "__dict__") else dict(cfg)
        raw = json.dumps(payload, sort_keys=True, separators=(",", ":")).encode("utf-8")
        return hashlib.sha256(raw).hexdigest()

    def _ieee_verify(
        *,
        expected_sha256: str,
        config: Any,
        raw_bytes: bytes | None = None,
        raw_dict: dict[str, Any] | None = None,
    ) -> bool:
        del raw_bytes, raw_dict
        return _ieee_sha(config) == expected_sha256.strip().lower()

    fake_pkg = types.ModuleType("ml.ieee")
    fake_mod = types.ModuleType("ml.ieee.artifact_contract")
    fake_mod.MODEL_ARTIFACT_PATH = "model"
    fake_mod.UNCERTAINTY_CONFIG_ARTIFACT = "uncertainty_config.json"
    fake_mod.UNCERTAINTY_SHA256_TAG = "uncertainty_config_sha256"
    fake_mod.STATISTICAL_VALIDATION_ARTIFACT = "statistical_validation.json"
    fake_mod.UncertaintyConfig = _FakeIeeeConfig
    fake_mod.compute_uncertainty_sha256 = _ieee_sha
    fake_mod.verify_uncertainty_sha256 = _ieee_verify

    monkeypatch.setitem(sys.modules, "ml.ieee", fake_pkg)
    monkeypatch.setitem(sys.modules, "ml.ieee.artifact_contract", fake_mod)

    raw_cfg = {
        "method": "mondrian_conformal",
        "confidence_level": 0.95,
        "q_hat_fraud": 0.25,
        "q_hat_legit": 0.15,
        "metrics_summary": {
            "coverage_legit": 0.96,
            "coverage_fraud": 0.96,
            "expected_review_rate": 0.08,
        },
    }
    sha = _ieee_sha(_FakeIeeeConfig.from_dict(raw_cfg))
    thresholds = GateThresholds(
        schema_version="1.0",
        model_name="ieee-cis-fraud-detector",
        experiment_name="ieee-cis-fraud-benchmark",
        min_pr_auc=0.5,
        min_roc_auc=0.8,
        min_f1=0.4,
        min_recall=0.4,
        max_brier_score=0.2,
        max_expected_review_rate=0.10,
        max_inference_p95_ms=300.0,
        require_empirical_coverage=True,
        finite_sample_tolerance=0.005,
        statistical_validation_required=True,
        statistical_artifact_name="statistical_validation.json",
        max_friedman_p_value=0.05,
        require_wilcoxon_holm_superiority=True,
        max_wilcoxon_holm_p_value=0.05,
        forbidden_production_data_sources=("synthetic",),
        required_run_tags=("data_source", "uncertainty_config_sha256"),
    )

    # 1. Missing top-level metrics must FAIL (no fallback to metrics_summary or PaySim alias)
    res_missing = verify_conformal_artifact_and_coverage(
        run_id="run-1",
        run_tags={"uncertainty_config_sha256": sha},
        run_metrics={"human_review_rate_transfer_cashout": 0.05},
        raw_config=raw_cfg,
        raw_bytes=json.dumps(raw_cfg).encode("utf-8"),
        thresholds=thresholds,
        family="ieee",
    )
    assert res_missing.passed is False
    assert any("coverage_legit" in f for f in res_missing.failures)
    assert any("coverage_fraud" in f for f in res_missing.failures)
    assert any("expected_review_rate" in f for f in res_missing.failures)

    # 2. Complete top-level metrics within 10% E4 budget must PASS
    res_ok = verify_conformal_artifact_and_coverage(
        run_id="run-2",
        run_tags={"uncertainty_config_sha256": sha},
        run_metrics={
            "coverage_legit": 0.955,
            "coverage_fraud": 0.952,
            "expected_review_rate": 0.095,
        },
        raw_config=raw_cfg,
        raw_bytes=json.dumps(raw_cfg).encode("utf-8"),
        thresholds=thresholds,
        family="ieee",
    )
    assert res_ok.passed is True
    assert res_ok.sha256_verified is True

    # 3. Missing SHA-256 tag must FAIL
    res_no_sha = verify_conformal_artifact_and_coverage(
        run_id="run-3",
        run_tags={},
        run_metrics={
            "coverage_legit": 0.955,
            "coverage_fraud": 0.952,
            "expected_review_rate": 0.095,
        },
        raw_config=raw_cfg,
        raw_bytes=json.dumps(raw_cfg).encode("utf-8"),
        thresholds=thresholds,
        family="ieee",
    )
    assert res_no_sha.passed is False
    assert res_no_sha.sha256_verified is False

    # 4. Missing required key in IEEE config must fail fast with PipelineInfraError
    with pytest.raises(PipelineInfraError, match="Malformed"):
        verify_conformal_artifact_and_coverage(
            run_id="run-4",
            run_tags={"uncertainty_config_sha256": sha},
            run_metrics={},
            raw_config={"method": "mondrian_conformal"},
            raw_bytes=b"{}",
            thresholds=thresholds,
            family="ieee",
        )


def test_validate_gate_and_promote_reject_mismatched_data_source(
    tmp_path: Path,
) -> None:
    tracking_uri = create_isolated_mlflow_uri(tmp_path)
    log_test_candidate_run(tracking_uri, data_source="ieee-cis")

    assert (
        gate_main(["--alias", "candidate", "--tracking-uri", tracking_uri])
        == EXIT_GATE_FAILURE
    )
    assert (
        promote_main(
            [
                "--from-alias",
                "candidate",
                "--to-alias",
                "production",
                "--tracking-uri",
                tracking_uri,
            ]
        )
        == EXIT_GATE_FAILURE
    )


def test_validate_gate_rejects_nan_metrics(tmp_path: Path) -> None:
    tracking_uri = create_isolated_mlflow_uri(tmp_path)
    log_test_candidate_run(
        tracking_uri,
        metrics_override={"pr_auc": float("nan"), "brier_score": float("nan")},
    )
    assert (
        gate_main(["--alias", "candidate", "--tracking-uri", tracking_uri])
        == EXIT_GATE_FAILURE
    )
