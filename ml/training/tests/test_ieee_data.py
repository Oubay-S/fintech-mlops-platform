"""IEEE-CIS cache/loader tests with tiny synthetic CSVs (no real data needed)."""
from __future__ import annotations

import json

import pandas as pd
import pytest

from ml.ieee.data import assert_ieee_schema, build_cache, load_ieee
from ml.ieee.schema import IEEE_LOAD_COLUMNS


def _write_synthetic_raw(raw_dir) -> None:
    raw_dir.mkdir(parents=True, exist_ok=True)
    tx = pd.DataFrame(
        {
            "TransactionID": [1, 2, 3],
            "isFraud": [0, 1, 0],
            "TransactionDT": [86400, 90000, 100000],
            "TransactionAmt": [10.0, 20.0, 30.0],
            "ProductCD": ["W", "C", "S"],
            "card1": [111, 111, 222],
            "card4": ["visa", "discover", None],
            "card6": ["credit", "credit", "debit"],
            "addr1": [299.0, None, 325.0],
            "addr2": [87.0, 60.0, None],
            "P_emaildomain": ["gmail.com", None, "yahoo.com"],
        }
    )
    identity = pd.DataFrame(
        {
            "TransactionID": [1, 3],
            "DeviceType": ["desktop", "mobile"],
            "DeviceInfo": ["Windows", "iOS Device"],
        }
    )
    tx.to_csv(raw_dir / "train_transaction.csv", index=False)
    identity.to_csv(raw_dir / "train_identity.csv", index=False)


def test_build_cache_and_load_joined(tmp_path) -> None:
    raw_dir = tmp_path / "raw"
    cache_dir = tmp_path / "cache"
    _write_synthetic_raw(raw_dir)

    manifest = build_cache(raw_dir=raw_dir, cache_dir=cache_dir)
    assert manifest["transaction_rows"] == 3
    assert manifest["transaction_columns"] == 11
    assert manifest["fraud_count"] == 1
    assert manifest["duplicate_transaction_ids"] == 0
    assert (cache_dir / "train_transaction.parquet").exists()
    assert (cache_dir / "train_identity.parquet").exists()
    assert (cache_dir / "cache_manifest.json").exists()

    df = load_ieee(cache_dir=cache_dir, raw_dir=raw_dir)
    assert list(df.columns) == list(IEEE_LOAD_COLUMNS)
    assert len(df) == 3
    assert df.loc[df.TransactionID == 1, "DeviceType"].iloc[0] == "desktop"
    assert pd.isna(df.loc[df.TransactionID == 2, "DeviceType"].iloc[0])
    assert_ieee_schema(df)

    # Cached manifest is reused unless force=True.
    manifest_again = build_cache(raw_dir=raw_dir, cache_dir=cache_dir)
    assert manifest_again["generated_at"] == manifest["generated_at"]
    json.dumps(manifest_again)


def test_load_directly_from_raw_when_cache_missing(tmp_path) -> None:
    raw_dir = tmp_path / "raw"
    _write_synthetic_raw(raw_dir)
    df = load_ieee(
        cache_dir=tmp_path / "missing_cache",
        raw_dir=raw_dir,
        use_cache=True,
    )
    assert len(df) == 3
    assert "DeviceInfo" in df.columns


def test_missing_raw_raises(tmp_path) -> None:
    with pytest.raises(FileNotFoundError):
        build_cache(raw_dir=tmp_path / "nope", cache_dir=tmp_path / "cache")
