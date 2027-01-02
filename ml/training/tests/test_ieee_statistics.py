"""Data-light tests for IEEE P4 statistical helpers (Part 2, P4)."""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from ml.training.scripts.run_ieee_statistics import (
    EXPECTED_BLOCKS,
    MODEL_ORDER,
    analyse,
    holm,
    validate_benchmark,
)


def _synthetic_results() -> pd.DataFrame:
    rng = np.random.default_rng(0)
    rows = []
    for protocol in ("v3_core", "v3_optional"):
        for mi, model in enumerate(MODEL_ORDER):
            for fold in range(5):
                for seed in (42, 43, 44):
                    rows.append(
                        {
                            "protocol": protocol,
                            "model": model,
                            "fold": fold,
                            "seed": seed,
                            "pr_auc": float(0.1 + 0.05 * mi + rng.normal(0, 0.001)),
                            "roc_auc": float(0.7 + 0.02 * mi + rng.normal(0, 0.001)),
                        }
                    )
    return pd.DataFrame(rows)


def test_validate_benchmark_full_and_partial() -> None:
    df = _synthetic_results()
    validate_benchmark(
        df,
        expected_models=MODEL_ORDER,
        expected_protocols=["v3_core", "v3_optional"],
        expected_blocks=EXPECTED_BLOCKS,
    )
    validate_benchmark(
        df.head(10),
        expected_models=MODEL_ORDER,
        expected_protocols=["v3_core", "v3_optional"],
        expected_blocks=EXPECTED_BLOCKS,
        allow_partial=True,
    )
    with pytest.raises(ValueError, match="missing protocols"):
        validate_benchmark(
            df[df["protocol"] == "v3_core"],
            expected_models=MODEL_ORDER,
            expected_protocols=["v3_core", "v3_optional"],
            expected_blocks=EXPECTED_BLOCKS,
        )
    with pytest.raises(ValueError, match="duplicate"):
        validate_benchmark(
            pd.concat([df, df.head(1)]),
            expected_models=MODEL_ORDER,
            expected_protocols=["v3_core", "v3_optional"],
            expected_blocks=EXPECTED_BLOCKS,
        )


def test_holm_and_analyse() -> None:
    adjusted = holm([0.01, 0.04, 0.2])
    assert adjusted[0] == pytest.approx(0.03)
    assert adjusted[1] == pytest.approx(0.08)
    assert adjusted[2] == pytest.approx(0.2)

    findings = analyse(_synthetic_results(), ["pr_auc", "roc_auc"])
    assert len(findings) == 4
    protocols = {f["protocol"] for f in findings}
    assert protocols == {"v3_core", "v3_optional"}
    for finding in findings:
        assert finding["blocks"] == 15
        assert len(finding["pairs"]) == 10
        assert finding["friedman_p"] < 0.05
        assert all("holm_p" in pair for pair in finding["pairs"])
