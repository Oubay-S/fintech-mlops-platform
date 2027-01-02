"""Centralized multi-family registry for MLOps pipeline tools (Role 5).

Isolates PaySim (`paysim`, default) and IEEE-CIS (`ieee`) configuration so:
1. PaySim behavior, paths, tags, thresholds, and OpenAPI contract remain 100% unchanged.
2. IEEE-CIS never silently falls back to PaySim schemas, thresholds, or contracts:
   if `ml.ieee.artifact_contract` or any unfrozen IEEE package artifact/path is missing,
   pipeline commands fail fast with `PipelineInfraError` (exit code 2).
"""

from __future__ import annotations

import importlib
import re
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from typing import Any

REPO_ROOT: Path = Path(__file__).resolve().parents[2]
PIPELINE_DIR: Path = Path(__file__).resolve().parent

DEFAULT_MODEL_FAMILY: str = "paysim"


@dataclass(frozen=True)
class ModelFamilySpec:
    """Immutable per-model-family configuration shared across all pipeline CLIs."""

    name: str
    model_name: str
    experiment_name: str
    data_source: str
    release_tag_prefix: str
    release_tag_pattern: str
    archive_prefix: str
    model_zip_suffix: str | None
    package_dir: Path
    uncertainty_json_path: Path
    local_model_path: Path | None
    benchmark_csv_path: Path | None
    statistics_json_path: Path | None
    thresholds_path: Path
    contract_module: str
    allow_legacy_review_metric_alias: bool
    allow_uncertainty_metrics_fallback: bool
    champion_run_name: str
    benchmark_protocol: str = "contract"
    artifact_model_key: str = "pipeline"
    model_family_tag_value: str | None = None

    def compiled_tag_pattern(self) -> re.Pattern[str]:
        return re.compile(self.release_tag_pattern)


@dataclass(frozen=True)
class FamilyContractAdapter:
    """Resolved contract adapter loaded strictly from the model family's module."""

    family: ModelFamilySpec
    model_artifact_path: str
    uncertainty_config_artifact: str
    uncertainty_sha256_tag: str
    statistical_validation_artifact: str
    parse_uncertainty_config: Callable[[dict[str, Any]], Any]
    compute_uncertainty_sha256: Callable[[Any], str]
    verify_uncertainty_sha256: Callable[..., bool]
    expected_transformed_features: tuple[str, ...] | None
    validate_pipeline: Callable[[Any, Path, Path], None] | None


MODEL_FAMILIES: dict[str, ModelFamilySpec] = {
    "paysim": ModelFamilySpec(
        name="paysim",
        model_name="fraud-detector",
        experiment_name="paysim-fraud-benchmark",
        data_source="paysim",
        release_tag_prefix="model-",
        release_tag_pattern=r"^model-v\d+\.\d+\.\d+$",
        archive_prefix="fraud-detector-",
        model_zip_suffix="model/final_contract_model.joblib",
        package_dir=REPO_ROOT / "ml" / "training" / "package",
        uncertainty_json_path=(
            REPO_ROOT / "ml" / "training" / "package" / "uncertainty_config.json"
        ),
        local_model_path=(
            REPO_ROOT / "ml" / "data" / "processed" / "final_contract_model.joblib"
        ),
        benchmark_csv_path=(
            REPO_ROOT / "ml" / "training" / "results" / "benchmark_runs.csv"
        ),
        statistics_json_path=(
            REPO_ROOT / "ml" / "training" / "results" / "statistical_validation.json"
        ),
        thresholds_path=PIPELINE_DIR / "gate_thresholds.yaml",
        contract_module="ml.common.artifact_contract",
        allow_legacy_review_metric_alias=True,
        allow_uncertainty_metrics_fallback=True,
        champion_run_name="champion-xgboost-candidate",
    ),
    "ieee": ModelFamilySpec(
        name="ieee",
        model_name="ieee-cis-fraud-detector",
        experiment_name="ieee-cis-fraud-benchmark",
        data_source="ieee-cis",
        release_tag_prefix="model-ieee-",
        release_tag_pattern=r"^model-ieee-v\d+\.\d+\.\d+$",
        archive_prefix="ieee-cis-fraud-detector-",
        model_zip_suffix="model/final_ieee_contract_model.joblib",
        package_dir=REPO_ROOT / "ml" / "training" / "package_ieee",
        uncertainty_json_path=(
            REPO_ROOT / "ml" / "training" / "package_ieee" / "uncertainty_config.json"
        ),
        local_model_path=(
            REPO_ROOT
            / "ml"
            / "data"
            / "processed"
            / "ieee"
            / "final_ieee_contract_model.joblib"
        ),
        benchmark_csv_path=(
            REPO_ROOT / "ml" / "training" / "results" / "ieee_benchmark_runs.csv"
        ),
        statistics_json_path=(
            REPO_ROOT
            / "ml"
            / "training"
            / "results"
            / "ieee_statistical_validation.json"
        ),
        thresholds_path=PIPELINE_DIR / "gate_thresholds_ieee.yaml",
        contract_module="ml.ieee.artifact_contract",
        allow_legacy_review_metric_alias=False,
        allow_uncertainty_metrics_fallback=False,
        champion_run_name="champion-ieee-candidate",
        benchmark_protocol="v3_optional",
        artifact_model_key="model",
        model_family_tag_value="IEEE_CIS",
    ),
}


def get_model_family(
    family: str | ModelFamilySpec | None = None,
) -> ModelFamilySpec:
    """Resolve a model family spec by name (default: `'paysim'`), failing fast if unknown."""
    from .mlflow_config import PipelineInfraError

    if isinstance(family, ModelFamilySpec):
        return family

    raw = DEFAULT_MODEL_FAMILY if family is None else str(family)
    normalized = raw.strip().lower()
    if normalized not in MODEL_FAMILIES:
        allowed = ", ".join(sorted(MODEL_FAMILIES))
        raise PipelineInfraError(
            f"Unknown model family '{raw}'. Allowed values: {allowed}."
        )
    return MODEL_FAMILIES[normalized]


def load_family_contract(
    family: str | ModelFamilySpec | None = None,
) -> FamilyContractAdapter:
    """Import and validate the family's artifact contract module with zero fallback."""
    from .mlflow_config import PipelineInfraError

    spec = get_model_family(family)
    try:
        mod = importlib.import_module(spec.contract_module)
    except ModuleNotFoundError as exc:
        raise PipelineInfraError(
            f"Artifact contract module '{spec.contract_module}' required for model family "
            f"'{spec.name}' is not available: {exc}. Refusing to fall back to another family's contract."
        ) from exc
    except Exception as exc:
        raise PipelineInfraError(
            f"Failed to import artifact contract module '{spec.contract_module}' "
            f"for model family '{spec.name}': {exc}"
        ) from exc

    def _first_attr(names: tuple[str, ...]) -> Any:
        for attr in names:
            if hasattr(mod, attr):
                return getattr(mod, attr)
        return None

    missing: list[str] = []
    model_artifact_path = _first_attr(
        ("MODEL_ARTIFACT_PATH", "IEEE_MODEL_ARTIFACT_PATH")
    )
    if not model_artifact_path:
        missing.append("MODEL_ARTIFACT_PATH | IEEE_MODEL_ARTIFACT_PATH")

    uncertainty_config_artifact = _first_attr(
        ("UNCERTAINTY_CONFIG_ARTIFACT", "IEEE_UNCERTAINTY_CONFIG_FILENAME")
    )
    if not uncertainty_config_artifact:
        missing.append("UNCERTAINTY_CONFIG_ARTIFACT | IEEE_UNCERTAINTY_CONFIG_FILENAME")

    uncertainty_sha256_tag = (
        _first_attr(("UNCERTAINTY_SHA256_TAG", "IEEE_UNCERTAINTY_SHA256_TAG"))
        or "uncertainty_config_sha256"
    )

    statistical_validation_artifact = _first_attr(
        (
            "STATISTICAL_VALIDATION_ARTIFACT",
            "IEEE_STATISTICAL_VALIDATION_FILENAME",
        )
    )
    if not statistical_validation_artifact:
        missing.append(
            "STATISTICAL_VALIDATION_ARTIFACT | IEEE_STATISTICAL_VALIDATION_FILENAME"
        )

    for fn_name in ("compute_uncertainty_sha256", "verify_uncertainty_sha256"):
        if not callable(getattr(mod, fn_name, None)):
            missing.append(fn_name)

    config_cls = (
        getattr(mod, "UncertaintyConfigContract", None)
        or getattr(mod, "UncertaintyConfig", None)
        or getattr(mod, "IeeeUncertaintyConfig", None)
    )
    if config_cls is None or not callable(getattr(config_cls, "from_dict", None)):
        missing.append("UncertaintyConfig.from_dict | IeeeUncertaintyConfig.from_dict")

    if missing:
        raise PipelineInfraError(
            f"Contract module '{spec.contract_module}' for model family '{spec.name}' "
            f"is missing required attributes: {missing}."
        )

    expected_features_raw = getattr(mod, "EXPECTED_TRANSFORMED_FEATURES", None)
    expected_features = (
        tuple(str(col) for col in expected_features_raw)
        if expected_features_raw is not None
        else None
    )

    validate_pipeline_fn = getattr(mod, "validate_pipeline", None)
    if validate_pipeline_fn is not None and not callable(validate_pipeline_fn):
        raise PipelineInfraError(
            f"Contract module '{spec.contract_module}' attribute 'validate_pipeline' must be callable."
        )

    return FamilyContractAdapter(
        family=spec,
        model_artifact_path=str(model_artifact_path),
        uncertainty_config_artifact=str(uncertainty_config_artifact),
        uncertainty_sha256_tag=str(uncertainty_sha256_tag),
        statistical_validation_artifact=str(statistical_validation_artifact),
        parse_uncertainty_config=config_cls.from_dict,
        compute_uncertainty_sha256=mod.compute_uncertainty_sha256,
        verify_uncertainty_sha256=mod.verify_uncertainty_sha256,
        expected_transformed_features=expected_features,
        validate_pipeline=validate_pipeline_fn,
    )


def validate_no_cross_family_override(
    *,
    family: ModelFamilySpec,
    model_name: str | None = None,
    thresholds_path: str | Path | None = None,
    thresholds: Any | None = None,
) -> None:
    """Reject explicit CLI overrides or YAML files that mix two different model families."""
    from .mlflow_config import PipelineInfraError

    other_families = [s for k, s in MODEL_FAMILIES.items() if k != family.name]

    if model_name is not None:
        clean_model_name = model_name.strip()
        for other in other_families:
            if clean_model_name == other.model_name:
                raise PipelineInfraError(
                    f"Cross-family override rejected: --model-family '{family.name}' "
                    f"cannot be combined with model name '{clean_model_name}' "
                    f"(belongs to family '{other.name}')."
                )

    if thresholds_path is not None:
        resolved_thresholds = Path(thresholds_path).resolve()
        for other in other_families:
            if resolved_thresholds == other.thresholds_path.resolve():
                raise PipelineInfraError(
                    f"Cross-family override rejected: --model-family '{family.name}' "
                    f"cannot use thresholds file '{thresholds_path}' "
                    f"(belongs to family '{other.name}')."
                )

    if thresholds is not None:
        if thresholds.model_name != family.model_name:
            raise PipelineInfraError(
                f"Thresholds model_name mismatch for family '{family.name}': "
                f"expected '{family.model_name}', got '{thresholds.model_name}'."
            )
        if thresholds.experiment_name != family.experiment_name:
            raise PipelineInfraError(
                f"Thresholds experiment_name mismatch for family '{family.name}': "
                f"expected '{family.experiment_name}', got '{thresholds.experiment_name}'."
            )
