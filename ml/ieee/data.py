"""IEEE-CIS raw loader and Parquet cache builder.

Raw CSVs live outside the repository (default ``../ieee-fraud-detection``).
The build script writes git-ignored Parquet caches under ``ml/data/ieee/``.
Tests use tiny synthetic CSVs / frames and never require the real data.
"""

from __future__ import annotations

import json
from datetime import UTC, datetime
from pathlib import Path

import pandas as pd

from .paths import (
    CACHE_MANIFEST_JSON,
    TRAIN_IDENTITY_CSV,
    TRAIN_IDENTITY_PARQUET,
    TRAIN_TRANSACTION_CSV,
    TRAIN_TRANSACTION_PARQUET,
    get_cache_dir,
    get_raw_dir,
)
from .schema import IEEE_IDENTITY_COLUMNS, IEEE_LOAD_COLUMNS, IEEE_TARGET


def _csv_usecols(wanted: list[str], path: Path) -> list[str]:
    header = pd.read_csv(path, nrows=0).columns
    return [c for c in wanted if c in header]


def build_cache(
    *,
    raw_dir: str | Path | None = None,
    cache_dir: str | Path | None = None,
    force: bool = False,
) -> dict:
    """Convert the raw train CSVs into git-ignored Parquet caches.

    Returns the cache manifest. Existing caches are kept unless ``force``.
    """
    raw = get_raw_dir(raw_dir)
    cache = get_cache_dir(cache_dir)
    tx_csv = raw / TRAIN_TRANSACTION_CSV
    id_csv = raw / TRAIN_IDENTITY_CSV
    missing = [str(p) for p in (tx_csv, id_csv) if not p.exists()]
    if missing:
        raise FileNotFoundError(
            "Missing IEEE-CIS raw file(s): " + ", ".join(missing)
        )

    cache.mkdir(parents=True, exist_ok=True)
    tx_pq = cache / TRAIN_TRANSACTION_PARQUET
    id_pq = cache / TRAIN_IDENTITY_PARQUET
    manifest_path = cache / CACHE_MANIFEST_JSON

    if not force and tx_pq.exists() and id_pq.exists() and manifest_path.exists():
        return json.loads(manifest_path.read_text(encoding="utf-8"))

    tx = pd.read_csv(tx_csv, low_memory=False)
    identity = pd.read_csv(id_csv, low_memory=False)
    if "TransactionID" not in tx.columns or "TransactionID" not in identity.columns:
        raise ValueError("Both train CSVs must contain TransactionID")
    if tx["TransactionID"].duplicated().any():
        raise ValueError("Duplicate TransactionID values in train_transaction.csv")

    tx.to_parquet(tx_pq, index=False)
    identity.to_parquet(id_pq, index=False)

    manifest = {
        "dataset": "ieee-cis",
        "generated_at": datetime.now(UTC).isoformat(),
        "raw_transaction_csv": str(tx_csv),
        "raw_identity_csv": str(id_csv),
        "transaction_rows": int(len(tx)),
        "transaction_columns": int(tx.shape[1]),
        "identity_rows": int(len(identity)),
        "identity_columns": int(identity.shape[1]),
        "fraud_count": int(tx[IEEE_TARGET].sum()) if IEEE_TARGET in tx.columns else None,
        "fraud_rate": (
            float(tx[IEEE_TARGET].mean()) if IEEE_TARGET in tx.columns else None
        ),
        "duplicate_transaction_ids": 0,
        "cache_transaction_parquet": str(tx_pq),
        "cache_identity_parquet": str(id_pq),
    }
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return manifest


def _read_source(
    *,
    picked_columns: list[str],
    cache_path: Path,
    raw_path: Path,
    use_cache: bool,
) -> pd.DataFrame:
    if use_cache and cache_path.exists():
        import pyarrow.parquet as pq

        available = pq.read_schema(cache_path).names
        usecols = [c for c in picked_columns if c in available]
        return pd.read_parquet(cache_path, columns=usecols)
    if raw_path.exists():
        usecols = _csv_usecols(picked_columns, raw_path)
        return pd.read_csv(raw_path, usecols=usecols, low_memory=False)
    if cache_path.exists():
        import pyarrow.parquet as pq

        available = pq.read_schema(cache_path).names
        return pd.read_parquet(
            cache_path,
            columns=[c for c in picked_columns if c in available],
        )
    raise FileNotFoundError(
        f"Neither cache '{cache_path}' nor raw file '{raw_path}' exists. "
        "Run python -m ml.training.scripts.build_ieee_cache."
    )


def load_ieee(
    *,
    columns: list[str] | None = None,
    with_identity: bool = True,
    cache_dir: str | Path | None = None,
    raw_dir: str | Path | None = None,
    use_cache: bool = True,
) -> pd.DataFrame:
    """Load the labeled IEEE-CIS train frame (transaction + identity join).

    The default columns are the servable V3 raw schema. Competition test files
    are never used (labels padded/hidden). Set ``IEEE_CACHE_DIR`` or pass
    ``cache_dir``/``raw_dir`` to override paths.
    """
    wanted = list(columns) if columns is not None else list(IEEE_LOAD_COLUMNS)
    if "TransactionID" not in wanted:
        wanted.insert(0, "TransactionID")

    cache = get_cache_dir(cache_dir)
    raw = get_raw_dir(raw_dir)
    tx_wanted = [c for c in wanted if c not in IEEE_IDENTITY_COLUMNS]
    id_wanted = [c for c in wanted if c in IEEE_IDENTITY_COLUMNS]

    tx = _read_source(
        picked_columns=tx_wanted,
        cache_path=cache / TRAIN_TRANSACTION_PARQUET,
        raw_path=raw / TRAIN_TRANSACTION_CSV,
        use_cache=use_cache,
    )
    missing_tx = [c for c in tx_wanted if c not in tx.columns]
    if missing_tx:
        raise ValueError(f"Missing transaction columns in IEEE source: {missing_tx}")

    if with_identity and id_wanted:
        identity = _read_source(
            picked_columns=["TransactionID"] + id_wanted,
            cache_path=cache / TRAIN_IDENTITY_PARQUET,
            raw_path=raw / TRAIN_IDENTITY_CSV,
            use_cache=use_cache,
        )
        missing_id = [c for c in id_wanted if c not in identity.columns]
        if missing_id:
            raise ValueError(f"Missing identity columns in IEEE source: {missing_id}")
        frame = tx.merge(identity, on="TransactionID", how="left", validate="one_to_one")
    else:
        frame = tx.copy()
        for c in id_wanted:
            frame[c] = pd.NA

    ordered = [c for c in wanted if c in frame.columns]
    return frame[ordered].reset_index(drop=True)


def assert_ieee_schema(df: pd.DataFrame, *, require_target: bool = True) -> None:
    """Validate the core IEEE columns used by the V3 servable pipeline."""
    required = ["TransactionID", "TransactionDT", "TransactionAmt", "ProductCD"]
    if require_target:
        required.append(IEEE_TARGET)
    missing = [c for c in required if c not in df.columns]
    if missing:
        raise ValueError(f"Missing IEEE columns: {missing}")
    if df["TransactionID"].duplicated().any():
        raise ValueError("Duplicate TransactionID values in IEEE frame")


def load_cache_manifest(cache_dir: str | Path | None = None) -> dict | None:
    path = get_cache_dir(cache_dir) / CACHE_MANIFEST_JSON
    if not path.exists():
        return None
    return json.loads(path.read_text(encoding="utf-8"))
