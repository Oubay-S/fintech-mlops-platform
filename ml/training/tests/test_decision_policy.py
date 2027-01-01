"""V2.3 near-drain R5 decision-policy tests."""
from __future__ import annotations

import numpy as np

from ml.training.scripts.run_conformal import decision_mix


def test_near_drain_r5_uses_ratio_threshold() -> None:
    y = np.array([0, 0, 0, 1])
    sets = [("legit",), ("legit",), ("legit",), ("fraud",)]
    amounts = np.array([100.0, 800.0, 950.0, 1000.0])
    old_balances = np.array([1000.0, 1000.0, 1000.0, 1000.0])

    mix_80 = decision_mix(y, sets, amounts, old_balances, 0.80)
    assert mix_80["R5_balance_ratio_high"] == 2  # 80% and 95%
    assert mix_80["R4_model_uncertain"] == 0
    assert mix_80["frauds_R6_missed"] == 0

    mix_95 = decision_mix(y, sets, amounts, old_balances, 0.95)
    assert mix_95["R5_balance_ratio_high"] == 1  # only 95%
    assert mix_95["R6_approved"] == 2  # 10% and 80%
    assert mix_95["review"] == 1  # R5 only (R3 is rejected, not review)
    assert mix_95["frauds_R3"] == 1


def test_near_drain_rejects_invalid_ratio() -> None:
    import pytest

    with pytest.raises(ValueError, match="r5_ratio"):
        decision_mix(
            np.array([0]),
            [("legit",)],
            np.array([100.0]),
            np.array([1000.0]),
            0.0,
        )
