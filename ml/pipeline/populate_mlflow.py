"""Populate MLflow with Phase 4 Benchmark runs and Champion Candidate Model.

Connects to the configured MLflow tracking server and S3/MinIO store (via
environment variables or `.env`) to:
1. Ensure the `paysim-fraud-benchmark` experiment exists.
2. Log the 4 comparison models (`lr`, `rf`, `svm`, `mlp`) from
   `ml/training/results/benchmark_runs.csv`.
3. Strictly load the real PaySim-trained Champion XGBoost model from
   `ml/data/processed/final_contract_model.joblib` and log it with:
   - 14-column contract Pipeline (`preprocessor` + `classifier`)
   - `uncertainty_config.json`
   - `statistical_validation.json` (Friedman & Wilcoxon/Holm results)
   - Mandatory tags (`data_source`, `uncertainty_config_sha256`,
     `algorithm=xgboost`, dynamic `git_sha`)
4. Register the model under `fraud-detector` with the `@candidate` alias.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import sys
import tempfile
from pathlib import Path
from typing import Any

# Ensure UTF-8 stdout on Windows consoles for MLflow client output
if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")
os.environ.setdefault("PYTHONIOENCODING", "utf-8")

import joblib
import mlflow
import mlflow.sklearn
import pandas as pd
from mlflow.tracking import MlflowClient
from sklearn.pipeline import Pipeline
from sklearn.utils.validation import check_is_fitted
from xgboost import XGBClassifier

from ml.common.artifact_contract import (
    CANDIDATE_ALIAS,
    DATA_SOURCE_TAG,
    PREVIOUS_ALIAS,
    PRODUCTION_ALIAS,
    STAGING_ALIAS,
)
from ml.pipeline.mlflow_config import (
    DEFAULT_MODEL_FAMILY,
    EXIT_INFRA_ERROR,
    EXIT_SUCCESS,
    MODEL_FAMILIES,
    REPO_ROOT,
    ModelFamilySpec,
    PipelineInfraError,
    get_git_sha,
    get_model_family,
    resolve_tracking_uri,
)
from ml.pipeline.model_families import load_family_contract

BENCHMARK_CSV_PATH = REPO_ROOT / "ml" / "training" / "results" / "benchmark_runs.csv"
STATISTICS_JSON_PATH = (
    REPO_ROOT / "ml" / "training" / "results" / "statistical_validation.json"
)
UNCERTAINTY_JSON_PATH = (
    REPO_ROOT / "ml" / "training" / "package" / "uncertainty_config.json"
)
LOCAL_MODEL_PATH = (
    REPO_ROOT / "ml" / "data" / "processed" / "final_contract_model.joblib"
)

REQUIRED_CHAMPION_METRICS: tuple[str, ...] = (
    "roc_auc",
    "pr_auc",
    "f1",
    "precision",
    "recall",
    "mcc",
    "brier_score",
    "coverage_legit",
    "coverage_fraud",
    "expected_review_rate",
    "inference_p95_ms",
)


def _is_finite_number(val: object) -> bool:
    """Return True iff `val` is a genuine finite `int` or `float` (explicitly rejecting `bool`)."""
    if isinstance(val, bool) or not isinstance(val, (int, float)):
        return False
    return math.isfinite(float(val))


def load_champion_pipeline(
    local_model_path: Path | None = None,
    expected_config_path: Path | None = None,
    *,
    family: str | ModelFamilySpec = DEFAULT_MODEL_FAMILY,
) -> Any:
    """Strictly load and validate the real trained Champion model artifact for `family`.

    For PaySim (`artifact_model_key='pipeline'`), returns the fitted sklearn `Pipeline`.
    For IEEE (`artifact_model_key='model'`), returns the Platt-calibrated model wrapper
    (`IeeeCalibratedModel`) and NEVER returns the raw uncalibrated `Pipeline`.
    Raises `PipelineInfraError` on any missing/mismatched artifact, config, or signature.
    """
    spec = get_model_family(family)
    contract = load_family_contract(spec)

    resolved_model_path = (
        local_model_path if local_model_path is not None else spec.local_model_path
    )
    if resolved_model_path is None:
        raise PipelineInfraError(
            f"Local model path is not configured yet for model family '{spec.name}'. "
            "Wait for Role 4 to freeze the release archive layout before invoking populate_mlflow."
        )

    resolved_config_path = (
        expected_config_path
        if expected_config_path is not None
        else spec.uncertainty_json_path
    )

    if not resolved_model_path.exists():
        fetch_cmd = (
            "python -m ml.pipeline.fetch_model"
            if spec.name == DEFAULT_MODEL_FAMILY
            else f"python -m ml.pipeline.fetch_model --model-family {spec.name}"
        )
        raise PipelineInfraError(
            f"Real trained model not found at '{resolved_model_path}'. "
            "No surrogate or fallback model is permitted. "
            f"Run '{fetch_cmd}' to download and verify the official release model artifact."
        )

    if not resolved_config_path.exists():
        raise PipelineInfraError(
            f"Expected uncertainty config file not found at '{resolved_config_path}' "
            f"for atomic validation of model '{resolved_model_path}'."
        )

    try:
        loaded = joblib.load(resolved_model_path)
    except Exception as exc:
        raise PipelineInfraError(
            f"Failed to deserialize model artifact at '{resolved_model_path}': {exc}"
        ) from exc

    if not isinstance(loaded, dict) or not isinstance(loaded.get("pipeline"), Pipeline):
        raise PipelineInfraError(
            f"Invalid model structure in '{resolved_model_path}': expected a "
            "dict with key 'pipeline' containing a scikit-learn Pipeline, got "
            f"{type(loaded).__name__}."
        )

    pipeline: Pipeline = loaded["pipeline"]
    embedded_config: Any = loaded.get("config")
    if not isinstance(embedded_config, dict):
        raise PipelineInfraError(
            f"Model artifact at '{resolved_model_path}' is missing embedded 'config' "
            f"dictionary; cannot atomically verify against '{resolved_config_path}'."
        )

    # Enforce strict atomic coupling between embedded model config and package config
    try:
        with open(resolved_config_path, "r", encoding="utf-8") as f:
            expected_dict = json.load(f)
        if not isinstance(expected_dict, dict):
            raise TypeError("Top-level uncertainty config JSON must be an object.")
        embedded_sha = contract.compute_uncertainty_sha256(embedded_config)
        expected_sha = contract.compute_uncertainty_sha256(expected_dict)
    except PipelineInfraError:
        raise
    except Exception as exc:
        raise PipelineInfraError(
            f"Failed to compute uncertainty config checksums for '{resolved_model_path}': {exc}"
        ) from exc

    if embedded_sha != expected_sha:
        raise PipelineInfraError(
            f"Model artifact at '{resolved_model_path}' has embedded uncertainty config mismatch with '{resolved_config_path}': "
            f"embedded SHA-256 '{embedded_sha}' != expected SHA-256 '{expected_sha}'. "
            "Refusing to register a decoupled model whose conformal parameters do not match model weights."
        )

    # Select calibrated wrapper ('model') for IEEE or raw contract Pipeline ('pipeline') for PaySim.
    if spec.artifact_model_key == "pipeline":
        served_model: Any = pipeline
    else:
        served_model = loaded.get(spec.artifact_model_key)
        if served_model is None or not callable(
            getattr(served_model, "predict_proba", None)
        ):
            raise PipelineInfraError(
                f"Model artifact at '{resolved_model_path}' is missing required calibrated "
                f"'{spec.artifact_model_key}' object with predict_proba() for family '{spec.name}'. "
                "Refusing to register the uncalibrated base pipeline."
            )
        if not isinstance(getattr(served_model, "named_steps", None), dict):
            raise PipelineInfraError(
                f"Calibrated '{spec.artifact_model_key}' object in '{resolved_model_path}' "
                "must expose named_steps mapping for preprocessor/classifier validation."
            )

    if contract.validate_pipeline is not None:
        try:
            contract.validate_pipeline(
                pipeline, resolved_model_path, resolved_config_path
            )
        except PipelineInfraError:
            raise
        except Exception as exc:
            raise PipelineInfraError(
                f"Pipeline validation failed under '{spec.contract_module}' for '{resolved_model_path}': {exc}"
            ) from exc
        return served_model

    if (
        "preprocessor" not in pipeline.named_steps
        or "classifier" not in pipeline.named_steps
    ):
        raise PipelineInfraError(
            f"Pipeline in '{resolved_model_path}' is missing required steps "
            f"('preprocessor', 'classifier'); found {list(pipeline.named_steps.keys())}."
        )

    preprocessor = pipeline.named_steps["preprocessor"]
    classifier = pipeline.named_steps["classifier"]

    if not isinstance(classifier, XGBClassifier):
        raise PipelineInfraError(
            f"Champion pipeline classifier in '{resolved_model_path}' must be an "
            f"XGBClassifier; got {type(classifier).__name__}."
        )

    try:
        check_is_fitted(pipeline)
        check_is_fitted(preprocessor)
        check_is_fitted(classifier)
        transformed_names = [str(col) for col in preprocessor.get_feature_names_out()]
    except Exception as exc:
        raise PipelineInfraError(
            f"Pipeline in '{resolved_model_path}' is not fitted or failed validation: {exc}"
        ) from exc

    expected_transformed = (
        list(contract.expected_transformed_features)
        if contract.expected_transformed_features is not None
        else list(expected_dict.get("transformed_feature_names") or [])
    )
    if not expected_transformed:
        raise PipelineInfraError(
            f"No expected transformed feature signature available for family '{spec.name}' "
            f"in '{spec.contract_module}' or '{resolved_config_path}'."
        )

    if transformed_names != expected_transformed:
        raise PipelineInfraError(
            f"Pipeline preprocessor feature signature mismatch in '{resolved_model_path}': "
            f"expected {expected_transformed}, got {transformed_names}."
        )

    return served_model


def _extract_benchmark_metrics(
    df: pd.DataFrame,
    model_code: str,
    *,
    source_path: Path = BENCHMARK_CSV_PATH,
    protocol: str = "contract",
) -> dict[str, float]:
    """Compute genuine mean cross-validation metrics for `model_code` under `protocol`.

    Strictly reads columns from `source_path` without fabricating any
    missing metrics. Raises `PipelineInfraError` if `model_code` has no rows.
    """
    if "protocol" not in df.columns or "model" not in df.columns:
        raise PipelineInfraError(
            f"'{source_path}' is missing required 'protocol' or 'model' columns."
        )

    protocol_df = df[df["protocol"] == protocol]
    m_df = protocol_df[protocol_df["model"] == model_code]
    if m_df.empty:
        raise PipelineInfraError(
            f"No benchmark rows found for model='{model_code}' with protocol='{protocol}' "
            f"in '{source_path}'."
        )

    means = m_df.mean(numeric_only=True).to_dict()
    metrics: dict[str, float] = {}
    metric_map = {
        "roc_auc": "roc_auc",
        "pr_auc": "pr_auc",
        "f1": "f1",
        "precision": "precision",
        "recall": "recall",
        "mcc": "mcc",
        "brier": "brier_score",
        "brier_score": "brier_score",
        "ece": "ece",
        "fit_sec": "fit_sec",
        "train_seconds": "train_seconds",
        "predict_ms_per_row": "predict_ms_per_row",
    }
    for src_col, dst_metric in metric_map.items():
        if src_col in means and _is_finite_number(means[src_col]):
            metrics[dst_metric] = float(means[src_col])

    required_benchmark_cols = (
        "roc_auc",
        "pr_auc",
        "f1",
        "precision",
        "recall",
        "mcc",
        "brier_score",
    )
    missing = [col for col in required_benchmark_cols if col not in metrics]
    if missing:
        raise PipelineInfraError(
            f"Benchmark model '{model_code}' in '{source_path}' is missing "
            f"required finite metric columns: {missing}."
        )
    return metrics


def _extract_champion_metrics(
    cfg_dict: dict[str, object],
    *,
    source_path: Path = UNCERTAINTY_JSON_PATH,
) -> dict[str, float]:
    """Strictly extract verified Champion metrics from `uncertainty_config.json`.

    Raises `PipelineInfraError` if `metrics_summary` or any mandatory metric is
    missing, boolean, or non-finite.
    """
    summary = cfg_dict.get("metrics_summary")
    if not isinstance(summary, dict):
        raise PipelineInfraError(
            f"'{source_path}' is missing a valid 'metrics_summary' object."
        )

    missing = [
        key
        for key in REQUIRED_CHAMPION_METRICS
        if key not in summary or not _is_finite_number(summary[key])
    ]
    if missing:
        raise PipelineInfraError(
            f"'{source_path}' metrics_summary is missing required finite numeric "
            f"metrics: {missing}. Refusing to fabricate or fallback metrics."
        )

    invalid_extra = [
        key
        for key, val in summary.items()
        if isinstance(val, bool)
        or (isinstance(val, (int, float)) and not math.isfinite(float(val)))
    ]
    if invalid_extra:
        raise PipelineInfraError(
            f"'{source_path}' metrics_summary contains invalid boolean or "
            f"non-finite metric values for keys: {invalid_extra}."
        )

    return {key: float(val) for key, val in summary.items() if _is_finite_number(val)}


def populate(
    tracking_uri: str | None = None,
    local_model_path: Path | None = None,
    reset: bool = False,
    *,
    family: str | ModelFamilySpec = DEFAULT_MODEL_FAMILY,
) -> None:
    """Populate benchmark runs and register the `@candidate` champion model in MLflow."""
    spec = get_model_family(family)
    contract = load_family_contract(spec)

    if spec.benchmark_csv_path is None:
        raise PipelineInfraError(
            f"Benchmark CSV path is not configured yet for model family '{spec.name}'. "
            "Wait for Role 4 to deliver the training package artifacts before seeding MLflow."
        )
    if spec.statistics_json_path is None:
        raise PipelineInfraError(
            f"Statistical validation artifact path is not configured yet for model family '{spec.name}'. "
            "Wait for Role 4 to deliver the training package artifacts before seeding MLflow."
        )

    benchmark_csv_path = spec.benchmark_csv_path
    uncertainty_json_path = spec.uncertainty_json_path
    statistics_json_path = spec.statistics_json_path

    for required_file in (
        benchmark_csv_path,
        uncertainty_json_path,
        statistics_json_path,
    ):
        if not required_file.exists():
            raise PipelineInfraError(
                f"Required training artifact not found for family '{spec.name}': '{required_file}'."
            )

    # Validate the real trained model and artifacts BEFORE modifying MLflow state
    pipeline = load_champion_pipeline(
        local_model_path=local_model_path,
        expected_config_path=uncertainty_json_path,
        family=spec,
    )
    try:
        df = pd.read_csv(benchmark_csv_path)
    except Exception as exc:
        raise PipelineInfraError(
            f"Failed to parse benchmark CSV '{benchmark_csv_path}': {exc}"
        ) from exc

    benchmark_runs_metrics = {
        model_name: _extract_benchmark_metrics(
            df,
            model_name,
            source_path=benchmark_csv_path,
            protocol=spec.benchmark_protocol,
        )
        for model_name in ("lr", "rf", "svm", "mlp")
    }
    _extract_benchmark_metrics(
        df,
        "xgb",
        source_path=benchmark_csv_path,
        protocol=spec.benchmark_protocol,
    )

    try:
        cfg_dict = json.loads(uncertainty_json_path.read_text(encoding="utf-8"))
        if not isinstance(cfg_dict, dict):
            raise TypeError("Top-level JSON value must be an object.")
        uncertainty_config = contract.parse_uncertainty_config(cfg_dict)
        cfg_sha256 = contract.compute_uncertainty_sha256(uncertainty_config)
    except PipelineInfraError:
        raise
    except Exception as exc:
        raise PipelineInfraError(
            f"Invalid uncertainty configuration at '{uncertainty_json_path}': {exc}"
        ) from exc

    champion_metrics = _extract_champion_metrics(
        cfg_dict, source_path=uncertainty_json_path
    )

    dataset_version = cfg_dict.get("dataset_version")
    if not isinstance(dataset_version, str) or not dataset_version.strip():
        raise PipelineInfraError(
            f"'{uncertainty_json_path}' is missing required non-empty 'dataset_version'."
        )

    try:
        resolved_uri = resolve_tracking_uri(tracking_uri)
        mlflow.set_tracking_uri(resolved_uri)
        client = MlflowClient(tracking_uri=resolved_uri)

        exp = client.get_experiment_by_name(spec.experiment_name)
        if exp is None:
            exp_id = client.create_experiment(spec.experiment_name)
            print(f"Created experiment '{spec.experiment_name}' (ID: {exp_id})")
        else:
            exp_id = exp.experiment_id
            print(f"Using existing experiment '{spec.experiment_name}' (ID: {exp_id})")
            if reset:
                protected_run_ids: set[str] = set()
                for alias in (
                    PRODUCTION_ALIAS,
                    STAGING_ALIAS,
                    CANDIDATE_ALIAS,
                    PREVIOUS_ALIAS,
                ):
                    try:
                        mv = client.get_model_version_by_alias(spec.model_name, alias)
                        if mv and mv.run_id:
                            protected_run_ids.add(str(mv.run_id))
                    except Exception:  # noqa: BLE001, S110
                        pass

                for r in client.search_runs(exp_id):
                    if r.info.run_id not in protected_run_ids:
                        try:
                            client.delete_run(r.info.run_id)
                        except Exception:  # noqa: BLE001, S110
                            pass

        # 1. Log benchmark runs from benchmark CSV
        for model_name, mean_metrics in benchmark_runs_metrics.items():
            with mlflow.start_run(
                experiment_id=exp_id, run_name=f"benchmark-{model_name}"
            ):
                mlflow.log_param("algorithm", model_name)
                mlflow.log_param("protocol", spec.benchmark_protocol)
                mlflow.log_param("model_family", "benchmark_evaluation")
                for k, v in mean_metrics.items():
                    mlflow.log_metric(k, float(v))
            print(f"Logged benchmark run for algorithm: {model_name}")

        # 2. Log the real trained Champion model and contract artifacts
        classifier = pipeline.named_steps["classifier"]
        model_seed = classifier.get_params().get("random_state")
        if model_seed is None:
            raise PipelineInfraError(
                "Trained classifier is missing a valid 'random_state' seed parameter."
            )

        champion_tags = {
            "algorithm": str(uncertainty_config.algorithm),
            DATA_SOURCE_TAG: spec.data_source,
            contract.uncertainty_sha256_tag: cfg_sha256,
            "dataset_version": dataset_version,
            "git_sha": get_git_sha(),
            "seed": str(model_seed),
            "conformal_method": str(uncertainty_config.method),
            "confidence_level": (
                "null"
                if uncertainty_config.confidence_level is None
                else str(uncertainty_config.confidence_level)
            ),
        }
        if spec.model_family_tag_value:
            champion_tags["model_family"] = spec.model_family_tag_value

        with mlflow.start_run(
            experiment_id=exp_id, run_name=spec.champion_run_name
        ) as run:
            run_id = run.info.run_id
            for k, v in champion_tags.items():
                mlflow.set_tag(k, v)
            for k, v in champion_metrics.items():
                mlflow.log_metric(k, float(v))

            mlflow.log_artifact(str(uncertainty_json_path), artifact_path="")
            if statistics_json_path.name == contract.statistical_validation_artifact:
                mlflow.log_artifact(str(statistics_json_path), artifact_path="")
            else:
                with tempfile.TemporaryDirectory(prefix="mlflow_stat_") as stat_dir:
                    canonical_stat_path = (
                        Path(stat_dir) / contract.statistical_validation_artifact
                    )
                    canonical_stat_path.write_bytes(statistics_json_path.read_bytes())
                    mlflow.log_artifact(str(canonical_stat_path), artifact_path="")

            # Save and upload model directory compatible with MLflow 3.19.0 server
            with tempfile.TemporaryDirectory(prefix="mlflow_model_") as tmp_dir:
                model_dir = os.path.join(tmp_dir, "model")
                mlflow.sklearn.save_model(
                    sk_model=pipeline,
                    path=model_dir,
                    serialization_format="cloudpickle",
                )
                mlflow.log_artifacts(
                    model_dir, artifact_path=contract.model_artifact_path
                )

        # 3. Register model version in MLflow Model Registry under @candidate
        try:
            client.create_registered_model(spec.model_name)
        except Exception:  # noqa: BLE001, S110
            pass

        mv = client.create_model_version(
            name=spec.model_name,
            source=f"{run.info.artifact_uri}/{contract.model_artifact_path}",
            run_id=run_id,
        )
        version = str(mv.version)

        client.set_registered_model_alias(
            name=spec.model_name,
            alias=CANDIDATE_ALIAS,
            version=version,
        )
        print(
            f"SUCCESS: Champion model registered under '{spec.model_name}' "
            f"v{version} with alias @{CANDIDATE_ALIAS} (family: {spec.name}, Run ID: {run_id})"
        )
    except PipelineInfraError:
        raise
    except Exception as exc:
        raise PipelineInfraError(
            f"MLflow tracking or registry operation failed: {exc}"
        ) from exc


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--model-family",
        choices=tuple(MODEL_FAMILIES.keys()),
        default=DEFAULT_MODEL_FAMILY,
        help=f"Model family to seed (default: {DEFAULT_MODEL_FAMILY})",
    )
    parser.add_argument(
        "--tracking-uri",
        default=None,
        help="MLflow tracking URI override (defaults to MLFLOW_TRACKING_URI or .env)",
    )
    parser.add_argument(
        "--model-path",
        default=None,
        help="Optional override path to the real trained .joblib artifact",
    )
    parser.add_argument(
        "--reset",
        action="store_true",
        default=False,
        help="Explicitly prune previous unaliased seeder runs in the experiment. Never deletes runs associated with active @production, @staging, @candidate, or @previous model aliases.",
    )
    args = parser.parse_args(argv)
    try:
        populate(
            tracking_uri=args.tracking_uri,
            local_model_path=Path(args.model_path) if args.model_path else None,
            reset=args.reset,
            family=args.model_family,
        )
        return EXIT_SUCCESS
    except Exception as exc:  # noqa: BLE001
        infra_exc = (
            exc
            if isinstance(exc, PipelineInfraError)
            else PipelineInfraError(f"Unexpected populate_mlflow failure: {exc}")
        )
        print(
            json.dumps(
                {
                    "status": "INFRA_ERROR",
                    "exit_code": EXIT_INFRA_ERROR,
                    "error": str(infra_exc),
                },
                indent=2,
            ),
            file=sys.stderr,
        )
        return EXIT_INFRA_ERROR


if __name__ == "__main__":
    raise SystemExit(main())
