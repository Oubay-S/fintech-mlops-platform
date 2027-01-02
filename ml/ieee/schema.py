"""Schema and feature-contract constants for the IEEE-CIS V3 checkout model.

Authoritative contract: ``IEEE_FEATURE_CONTRACT_V1.md`` (v1.0, approved by
Role 1 on 2 Jan 2027). The model uses only features with an IEEE-CIS training
analogue and an approved V3 checkout source; masked Vesta groups are excluded.
"""

from __future__ import annotations

import re

import pandas as pd

IEEE_TARGET = "isFraud"

# Raw columns needed for the served V3 contract mapping + PIT history.
IEEE_RAW_REQUIRED_COLUMNS = [
    "TransactionID",
    "isFraud",
    "TransactionDT",
    "TransactionAmt",
    "ProductCD",
    "card1",
    "card4",
    "card6",
    "addr1",
    "addr2",
    "P_emaildomain",
]

IEEE_IDENTITY_COLUMNS = ["DeviceType", "DeviceInfo"]

IEEE_LOAD_COLUMNS = IEEE_RAW_REQUIRED_COLUMNS + IEEE_IDENTITY_COLUMNS

# Raw training column -> contract feature name (special mappings such as
# addr2/country and DeviceInfo/OS family are handled in preprocessing.py).
RAW_TO_CONTRACT = {
    "TransactionAmt": "amount",
    "ProductCD": "product_code",
    "P_emaildomain": "billing_email_domain",
    "addr2": "billing_country",
    "DeviceType": "device_type",
    "card4": "card_network",
    "card6": "card_type",
    "addr1": "billing_region",
    "DeviceInfo": "device_info",
}

# Flattened request/contract fields that enter the model feature frame.
# ``event_time`` is an API input consumed to derive ``hour_of_day``; it is not
# a model feature column (so it is not in CONTRACT_FEATURES/FEATURE_COLUMNS).
CONTRACT_FEATURES = [
    "amount",
    "product_code",
    "billing_email_domain",
    "billing_country",
    "device_type",
    "card_network",
    "card_type",
    "billing_region",
    "device_info",
    "buyer_tx_count",
    "buyer_tx_count_24h",
    "buyer_tx_count_7d",
    "days_since_prev_tx",
    "mean_amount_before",
    "buyer_has_history",
]

# Deterministic row-wise features computed inside ML Serving/processing.
# (Frequency encoding of email domain/region is learned inside the fitted
# preprocessor on the fit split, so train/serve parity is guaranteed.)
DERIVED_FEATURES = [
    "hour_of_day",
    "log_amount",
    "amount_vs_buyer_mean",
]

FEATURE_COLUMNS = CONTRACT_FEATURES + DERIVED_FEATURES

# Six base aggregates supplied by Risk from risk.decisions (contract §3).
BUYER_HISTORY_BASE_FIELDS = [
    "buyer_tx_count",
    "buyer_tx_count_24h",
    "buyer_tx_count_7d",
    "days_since_prev_tx",
    "mean_amount_before",
    "buyer_has_history",
]

# Nested buyer_history request keys (snake_case and camelCase aliases) ->
# flattened contract feature names.
BUYER_HISTORY_REQUEST_TO_FEATURE = {
    "tx_count": "buyer_tx_count",
    "txCount": "buyer_tx_count",
    "tx_count_24h": "buyer_tx_count_24h",
    "txCount24h": "buyer_tx_count_24h",
    "tx_count_7d": "buyer_tx_count_7d",
    "txCount7d": "buyer_tx_count_7d",
    "days_since_prev_tx": "days_since_prev_tx",
    "daysSincePrevTx": "days_since_prev_tx",
    "mean_amount": "mean_amount_before",
    "meanAmount": "mean_amount_before",
    "has_history": "buyer_has_history",
    "hasHistory": "buyer_has_history",
}

# Canonical categorical values.
PRODUCT_CODES = ["C", "H", "R", "S", "W"]
DEVICE_TYPES = ["desktop", "mobile"]
CARD_NETWORKS = ["visa", "mastercard", "american express", "discover"]
CARD_TYPES = ["debit", "credit", "charge card", "debit or credit"]
DEVICE_INFO_FAMILIES = ["windows", "macos", "ios", "android", "other"]
BILLING_COUNTRY_BUCKETS = ["US", "OTHER"]

MISSING_CATEGORY = "__missing__"

# Vesta addr2 numeric country code. EDA confirms/reports the mapping; only
# US is mapped in v1. Unmapped non-US values map to MISSING/null in serving
# (never to the rare high-risk OTHER bucket).
ADDR2_US_CODE = 87.0
ISO_TO_ADDR2 = {"US": ADDR2_US_CODE}
ADDR2_TO_COUNTRY_BUCKET = {ADDR2_US_CODE: "US"}

# Raw/leakage/masked columns that must never enter the model feature frame.
FORBIDDEN_FEATURES = [
    "isFraud",
    "TransactionID",
    "TransactionDT",
    "TransactionAmt",
    "ProductCD",
    "card1",
    "card2",
    "card3",
    "card4",
    "card5",
    "card6",
    "addr1",
    "addr2",
    "dist1",
    "dist2",
    "P_emaildomain",
    "R_emaildomain",
    "DeviceType",
    "DeviceInfo",
    "event_time",
    "isFlaggedFraud",
]

FORBIDDEN_COLUMN_PATTERNS = (
    r"^V\d+$",
    r"^C\d+$",
    r"^D\d+$",
    r"^M\d+$",
    r"^id_\d+",
)


def assert_no_forbidden_columns(df: pd.DataFrame) -> None:
    """Raise if any raw/leakage/masked column is present in a feature frame."""
    leaked = [c for c in FORBIDDEN_FEATURES if c in df.columns]
    compiled = [re.compile(pattern) for pattern in FORBIDDEN_COLUMN_PATTERNS]
    for col in df.columns:
        if col in leaked:
            continue
        if any(pattern.match(str(col)) for pattern in compiled):
            leaked.append(col)
    if leaked:
        raise ValueError(f"Forbidden columns in IEEE feature matrix: {leaked}")
