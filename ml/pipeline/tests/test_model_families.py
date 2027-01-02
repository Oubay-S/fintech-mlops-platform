"""Unit tests for multi-family MLOps pipeline isolation (PaySim vs real IEEE-CIS contract)."""

from __future__ import annotations

import hashlib
import io
import json
import zipfile
from pathlib import Path
from typing import Any

import joblib
import numpy as np
import pandas as pd
import pytest
from sklearn.pipeline import Pipeline
from xgboost import XGBClassifier

from ml.ieee.artifact_contract import compute_uncertainty_sha256 as ieee_sha256
from ml.ieee.calibration import IeeeCalibratedModel, IeeeProbabilityCalibrator
from ml.pipeline import fetch_model
from ml.pipeline.conformal_eval import verify_conformal_artifact_and_coverage
from ml.pipeline.fetch_model import (
    extract_and_verify_archive,
    resolve_release_assets,
)
from ml.pipeline.mlflow_config import (
    DEFAULT_MODEL_FAMILY,
    EXIT_GATE_FAILURE,
    PipelineInfraError,
    get_model_family,
    load_gate_thresholds,
    validate_no_cross_family_override,
)
from ml.pipeline.model_families import MODEL_FAMILIES, load_family_contract
from ml.pipeline.populate_mlflow import (
    _extract_benchmark_metrics,
    load_champion_pipeline,
)
from ml.pipeline.promote_model import main as promote_main
from ml.pipeline.validate_gate import main as gate_main
from ml.pipeline.validate_gate import validate_statistical_artifact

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


def test_ieee_registry_contract_and_thresholds_match_role4_package() -> None:
    assert DEFAULT_MODEL_FAMILY == "paysim"
    assert set(MODEL_FAMILIES) == {"paysim", "ieee"}

    with pytest.raises(PipelineInfraError, match="Unknown model family"):
        get_model_family("unknown")

    ieee = get_model_family("ieee")
    contract = load_family_contract(ieee)
    assert contract.model_artifact_path == "model"
    assert contract.uncertainty_config_artifact == "uncertainty_config.json"
    assert contract.statistical_validation_artifact == "statistical_validation.json"
    assert contract.uncertainty_sha256_tag == "uncertainty_config_sha256"

    thresholds = load_gate_thresholds(family=ieee)
    assert thresholds.model_name == "ieee-cis-fraud-detector"
    assert thresholds.experiment_name == "ieee-cis-fraud-benchmark"
    assert thresholds.max_expected_review_rate == pytest.approx(0.10)
    assert thresholds.require_empirical_coverage is False
    assert "model_family" in thresholds.required_run_tags

    # Real IEEE benchmark CSV & statistical validation artifact must parse cleanly
    assert ieee.benchmark_csv_path is not None and ieee.benchmark_csv_path.exists()
    df = pd.read_csv(ieee.benchmark_csv_path)
    for model_code in ("lr", "rf", "svm", "mlp", "xgb"):
        metrics = _extract_benchmark_metrics(
            df,
            model_code,
            source_path=ieee.benchmark_csv_path,
            protocol=ieee.benchmark_protocol,
        )
        assert "roc_auc" in metrics and "pr_auc" in metrics

    assert ieee.statistics_json_path is not None and ieee.statistics_json_path.exists()
    stat_payload = json.loads(ieee.statistics_json_path.read_text(encoding="utf-8"))
    stat_ok, stat_failures, _ = validate_statistical_artifact(stat_payload, thresholds)
    assert stat_ok is True, stat_failures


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


def test_ieee_conformal_eval_with_real_package_config_no_fallbacks() -> None:
    """Verify real Role 4 package_ieee/uncertainty_config.json (confidence_level=null) works strictly."""
    ieee = get_model_family("ieee")
    thresholds = load_gate_thresholds(family=ieee)
    raw_bytes = ieee.uncertainty_json_path.read_bytes()
    raw_cfg = json.loads(raw_bytes.decode("utf-8"))
    sha = ieee_sha256(raw_cfg)
    summary = raw_cfg["metrics_summary"]

    # 1. Missing top-level metrics must FAIL (no fallback to metrics_summary or PaySim alias)
    res_missing = verify_conformal_artifact_and_coverage(
        run_id="run-1",
        run_tags={"uncertainty_config_sha256": sha},
        run_metrics={"human_review_rate_transfer_cashout": 0.05},
        raw_config=raw_cfg,
        raw_bytes=raw_bytes,
        thresholds=thresholds,
        family="ieee",
    )
    assert res_missing.passed is False
    assert any("expected_review_rate" in f for f in res_missing.failures)

    # 2. Complete top-level E4 review metric passes with confidence_level=None
    res_ok = verify_conformal_artifact_and_coverage(
        run_id="run-2",
        run_tags={"uncertainty_config_sha256": sha},
        run_metrics={"expected_review_rate": float(summary["expected_review_rate"])},
        raw_config=raw_cfg,
        raw_bytes=raw_bytes,
        thresholds=thresholds,
        family="ieee",
    )
    assert res_ok.passed is True
    assert res_ok.confidence_level is None
    assert res_ok.min_required_coverage is None
    assert res_ok.sha256_verified is True

    # 3. Missing SHA-256 tag must FAIL
    res_no_sha = verify_conformal_artifact_and_coverage(
        run_id="run-3",
        run_tags={},
        run_metrics={"expected_review_rate": float(summary["expected_review_rate"])},
        raw_config=raw_cfg,
        raw_bytes=raw_bytes,
        thresholds=thresholds,
        family="ieee",
    )
    assert res_no_sha.passed is False
    assert res_no_sha.sha256_verified is False

    # 4. Missing or unknown config key must fail fast with PipelineInfraError
    with pytest.raises(PipelineInfraError, match="Malformed"):
        verify_conformal_artifact_and_coverage(
            run_id="run-4",
            run_tags={"uncertainty_config_sha256": sha},
            run_metrics={},
            raw_config={"method": "budget_constrained"},
            raw_bytes=b"{}",
            thresholds=thresholds,
            family="ieee",
        )

    extra_cfg = {**raw_cfg, "unexpected_key": 123}
    with pytest.raises(PipelineInfraError, match="Malformed"):
        verify_conformal_artifact_and_coverage(
            run_id="run-5",
            run_tags={"uncertainty_config_sha256": sha},
            run_metrics={},
            raw_config=extra_cfg,
            raw_bytes=json.dumps(extra_cfg).encode("utf-8"),
            thresholds=thresholds,
            family="ieee",
        )


def test_ieee_load_champion_pipeline_requires_calibrated_model_wrapper(
    tmp_path: Path,
) -> None:
    """Verify populate_mlflow loads IeeeCalibratedModel and refuses raw uncalibrated Pipeline."""
    from sklearn.compose import ColumnTransformer
    from sklearn.preprocessing import FunctionTransformer

    ieee = get_model_family("ieee")
    raw_cfg = json.loads(ieee.uncertainty_json_path.read_text(encoding="utf-8"))
    expected_cols = list(raw_cfg["transformed_feature_names"])

    X = pd.DataFrame(
        np.tile(np.linspace(0.0, 1.0, len(expected_cols)), (6, 1)),
        columns=expected_cols,
    )
    y = np.array([0, 0, 0, 1, 1, 1], dtype=int)

    pre = ColumnTransformer(
        transformers=[
            ("id", FunctionTransformer(feature_names_out="one-to-one"), expected_cols)
        ],
        verbose_feature_names_out=False,
    )
    base_pipe = Pipeline(
        steps=[
            ("preprocessor", pre),
            (
                "classifier",
                XGBClassifier(
                    n_estimators=2,
                    max_depth=2,
                    random_state=42,
                    eval_metric="logloss",
                ),
            ),
        ]
    )
    base_pipe.fit(X, y)

    # 1. Missing 'model' wrapper MUST be rejected (refuse uncalibrated Pipeline)
    uncalibrated_path = tmp_path / "uncalibrated_ieee.joblib"
    joblib.dump({"pipeline": base_pipe, "config": raw_cfg}, uncalibrated_path)
    with pytest.raises(
        PipelineInfraError, match="Refusing to register the uncalibrated"
    ):
        load_champion_pipeline(local_model_path=uncalibrated_path, family="ieee")

    # 2. Valid IeeeCalibratedModel wrapper MUST be returned directly
    cal = IeeeProbabilityCalibrator.fit(
        base_pipe.predict_proba(X)[:, 1], y, method="platt"
    )
    calibrated = IeeeCalibratedModel(base_pipe, cal)
    valid_path = tmp_path / "calibrated_ieee.joblib"
    joblib.dump(
        {"model": calibrated, "pipeline": base_pipe, "config": raw_cfg}, valid_path
    )
    loaded = load_champion_pipeline(local_model_path=valid_path, family="ieee")
    assert isinstance(loaded, IeeeCalibratedModel)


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


def test_ieee_populate_mlflow_end_to_end_and_gate_pass(tmp_path: Path) -> None:
    """Exercise real populate(..., family='ieee') + validate_gate(..., family='ieee') on isolated MLflow."""
    from dataclasses import replace

    from mlflow.tracking import MlflowClient
    from sklearn.compose import ColumnTransformer
    from sklearn.preprocessing import FunctionTransformer

    from ml.pipeline.mlflow_config import EXIT_SUCCESS
    from ml.pipeline.populate_mlflow import populate

    ieee = get_model_family("ieee")
    raw_cfg = json.loads(ieee.uncertainty_json_path.read_text(encoding="utf-8"))
    expected_cols = list(raw_cfg["transformed_feature_names"])

    X = pd.DataFrame(
        np.tile(np.linspace(0.0, 1.0, len(expected_cols)), (6, 1)),
        columns=expected_cols,
    )
    y = np.array([0, 0, 0, 1, 1, 1], dtype=int)
    pre = ColumnTransformer(
        transformers=[
            ("id", FunctionTransformer(feature_names_out="one-to-one"), expected_cols)
        ],
        verbose_feature_names_out=False,
    )
    base_pipe = Pipeline(
        steps=[
            ("preprocessor", pre),
            (
                "classifier",
                XGBClassifier(
                    n_estimators=2,
                    max_depth=2,
                    random_state=42,
                    eval_metric="logloss",
                ),
            ),
        ]
    )
    base_pipe.fit(X, y)
    cal = IeeeProbabilityCalibrator.fit(
        base_pipe.predict_proba(X)[:, 1], y, method="platt"
    )
    calibrated = IeeeCalibratedModel(base_pipe, cal)
    model_path = tmp_path / "final_ieee_contract_model.joblib"
    joblib.dump(
        {"model": calibrated, "pipeline": base_pipe, "config": raw_cfg}, model_path
    )

    tracking_uri = create_isolated_mlflow_uri(tmp_path, subdir="ieee_mlflow")
    populate(
        tracking_uri=tracking_uri,
        local_model_path=model_path,
        reset=True,
        family=replace(ieee, local_model_path=model_path),
    )

    client = MlflowClient(tracking_uri=tracking_uri)
    mv = client.get_model_version_by_alias(ieee.model_name, "candidate")
    run = client.get_run(mv.run_id)
    assert run.data.tags["data_source"] == "ieee-cis"
    assert run.data.tags["model_family"] == "IEEE_CIS"
    assert run.data.tags["confidence_level"] == "null"
    assert run.data.tags["dataset_version"] == "ieee_cis_v1"
    artifact_names = {a.path for a in client.list_artifacts(mv.run_id)}
    assert {
        "model",
        "uncertainty_config.json",
        "statistical_validation.json",
    }.issubset(artifact_names)

    # Full validate_gate & promote dry-run must pass end-to-end for IEEE
    assert (
        gate_main(
            [
                "--model-family",
                "ieee",
                "--alias",
                "candidate",
                "--tracking-uri",
                tracking_uri,
            ]
        )
        == EXIT_SUCCESS
    )
    assert (
        promote_main(
            [
                "--model-family",
                "ieee",
                "--from-alias",
                "candidate",
                "--to-alias",
                "staging",
                "--dry-run",
                "--tracking-uri",
                tracking_uri,
            ]
        )
        == EXIT_SUCCESS
    )


def test_load_gate_thresholds_rejects_bool_and_non_finite(tmp_path: Path) -> None:
    paysim = get_model_family("paysim")
    base_yaml = paysim.thresholds_path.read_text(encoding="utf-8")

    bool_yaml = tmp_path / "bool_thresholds.yaml"
    bool_yaml.write_text(
        base_yaml.replace("min_pr_auc: 0.90", "min_pr_auc: true"), encoding="utf-8"
    )
    with pytest.raises(PipelineInfraError, match="not bool"):
        load_gate_thresholds(bool_yaml, family="paysim")

    nan_yaml = tmp_path / "nan_thresholds.yaml"
    nan_yaml.write_text(
        base_yaml.replace("min_pr_auc: 0.90", "min_pr_auc: .nan"), encoding="utf-8"
    )
    with pytest.raises(PipelineInfraError, match="finite"):
        load_gate_thresholds(nan_yaml, family="paysim")


def test_conformal_eval_rejects_null_confidence_when_coverage_required() -> None:
    ieee = get_model_family("ieee")
    paysim = get_model_family("paysim")
    raw_bytes = ieee.uncertainty_json_path.read_bytes()
    raw_cfg = json.loads(raw_bytes.decode("utf-8"))
    sha = ieee_sha256(raw_cfg)
    thresholds = load_gate_thresholds(family=paysim)

    res = verify_conformal_artifact_and_coverage(
        run_id="run-null-cov",
        run_tags={"uncertainty_config_sha256": sha},
        run_metrics={"expected_review_rate": 0.05},
        raw_config=raw_cfg,
        raw_bytes=raw_bytes,
        thresholds=thresholds,
        family="ieee",
    )
    assert res.passed is False
    assert any("Missing 'confidence_level'" in f for f in res.failures)


def test_fetch_model_rejects_ambiguous_sha256sums_and_unfrozen_suffix(
    tmp_path: Path,
) -> None:
    from dataclasses import replace

    zip_buf = io.BytesIO()
    with zipfile.ZipFile(zip_buf, "w") as zf:
        zf.writestr("a/model/final_contract_model.joblib", b"one")
        zf.writestr("a/SHA256SUMS", f"{'0' * 64}  model/final_contract_model.joblib\n")
        zf.writestr("b/SHA256SUMS", f"{'0' * 64}  model/final_contract_model.joblib\n")
    zip_bytes = zip_buf.getvalue()

    with pytest.raises(PipelineInfraError, match="multiple ambiguous 'SHA256SUMS'"):
        extract_and_verify_archive(
            zip_bytes=zip_bytes,
            expected_zip_sha256=hashlib.sha256(zip_bytes).hexdigest(),
            output_path=tmp_path / "out.joblib",
        )

    unfrozen = replace(get_model_family("ieee"), model_zip_suffix=None)
    with pytest.raises(PipelineInfraError, match="not configured yet"):
        extract_and_verify_archive(
            zip_bytes=zip_bytes,
            expected_zip_sha256=hashlib.sha256(zip_bytes).hexdigest(),
            output_path=tmp_path / "out.joblib",
            family=unfrozen,
        )
