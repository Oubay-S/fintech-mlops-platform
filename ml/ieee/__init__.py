"""IEEE-CIS e-commerce checkout fraud model package (V3, separate from PaySim).

This package is intentionally independent from ``ml.common`` (PaySim): the
IEEE contract has a different schema, point-in-time history features and model
artifact contract. Role 5's IEEE serving deployment imports from ``ml.ieee``;
PaySim code remains untouched.
"""

from .schema import (
    CONTRACT_FEATURES,
    DERIVED_FEATURES,
    FEATURE_COLUMNS,
    IEEE_TARGET,
)

__all__ = [
    "CONTRACT_FEATURES",
    "DERIVED_FEATURES",
    "FEATURE_COLUMNS",
    "IEEE_TARGET",
]
