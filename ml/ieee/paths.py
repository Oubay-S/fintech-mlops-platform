"""Path resolution for the local IEEE-CIS dataset (git-ignored caches)."""

from __future__ import annotations

import os
from pathlib import Path

ML_DIR = Path(__file__).resolve().parents[1]
REPO_ROOT = ML_DIR.parent

# Raw IEEE-CIS CSVs live beside the repo by default, never inside it.
DEFAULT_RAW_DIR = REPO_ROOT.parent / "ieee-fraud-detection"
DEFAULT_CACHE_DIR = ML_DIR / "data" / "ieee"

TRAIN_TRANSACTION_CSV = "train_transaction.csv"
TRAIN_IDENTITY_CSV = "train_identity.csv"
TRAIN_TRANSACTION_PARQUET = "train_transaction.parquet"
TRAIN_IDENTITY_PARQUET = "train_identity.parquet"
CACHE_MANIFEST_JSON = "cache_manifest.json"

DOCS_DIR = ML_DIR / "training" / "docs"
RESULTS_DIR = ML_DIR / "training" / "results"
FIGURES_DIR = DOCS_DIR / "figures"

EDA_REPORT_PATH = DOCS_DIR / "ieee_eda_report.md"
EDA_SUMMARY_PATH = RESULTS_DIR / "ieee_eda_summary.json"


def get_raw_dir(raw_dir: str | Path | None = None) -> Path:
    """Resolve the directory containing the raw IEEE-CIS CSV files."""
    if raw_dir is not None:
        return Path(raw_dir)
    env = os.environ.get("IEEE_RAW_DIR", "").strip()
    return Path(env) if env else DEFAULT_RAW_DIR


def get_cache_dir(cache_dir: str | Path | None = None) -> Path:
    """Resolve the git-ignored Parquet cache directory."""
    if cache_dir is not None:
        return Path(cache_dir)
    env = os.environ.get("IEEE_CACHE_DIR") or os.environ.get("IEEE_DATA_DIR", "").strip()
    return Path(env) if env else DEFAULT_CACHE_DIR


def transaction_parquet(cache_dir: str | Path | None = None) -> Path:
    return get_cache_dir(cache_dir) / TRAIN_TRANSACTION_PARQUET


def identity_parquet(cache_dir: str | Path | None = None) -> Path:
    return get_cache_dir(cache_dir) / TRAIN_IDENTITY_PARQUET
