"""Reproducible MLOps governance, validation gate, and registry promotion package (Role 5)."""

from __future__ import annotations

from .mlflow_config import (
    CANDIDATE_ALIAS,
    DEFAULT_MODEL_FAMILY,
    EXIT_GATE_FAILURE,
    EXIT_INFRA_ERROR,
    EXIT_SUCCESS,
    MODEL_FAMILIES,
    PREVIOUS_ALIAS,
    PRODUCTION_ALIAS,
    STAGING_ALIAS,
    GateThresholds,
    ModelFamilySpec,
    get_model_family,
    load_gate_thresholds,
)
from .model_families import FamilyContractAdapter, load_family_contract

__all__ = [
    "CANDIDATE_ALIAS",
    "DEFAULT_MODEL_FAMILY",
    "EXIT_GATE_FAILURE",
    "EXIT_INFRA_ERROR",
    "EXIT_SUCCESS",
    "MODEL_FAMILIES",
    "PREVIOUS_ALIAS",
    "PRODUCTION_ALIAS",
    "STAGING_ALIAS",
    "FamilyContractAdapter",
    "GateThresholds",
    "ModelFamilySpec",
    "get_model_family",
    "load_family_contract",
    "load_gate_thresholds",
]
