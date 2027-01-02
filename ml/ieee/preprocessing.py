"""Shared IEEE-CIS preprocessing for training and serving (V3 checkout).

Zero training-serving skew:
- ``build_ieee_features`` maps raw IEEE training rows or contract frames to the
  exact ``FEATURE_COLUMNS`` used by the model.
- Point-in-time history is computed causally for training (``card1`` proxy);
  serving supplies the six base aggregates from ``risk.decisions``.
- Categorical encoders/scalers are fit on the fit split only inside
  ``build_ieee_preprocessor``.
"""

from __future__ import annotations

import re
from collections.abc import Iterable
from typing import Any

import numpy as np
import pandas as pd
from sklearn.base import BaseEstimator, TransformerMixin
from sklearn.compose import ColumnTransformer
from sklearn.impute import SimpleImputer
from sklearn.model_selection import GroupShuffleSplit
from sklearn.pipeline import Pipeline
from sklearn.preprocessing import OneHotEncoder, StandardScaler

from .schema import (
    ADDR2_US_CODE,
    BUYER_HISTORY_BASE_FIELDS,
    BUYER_HISTORY_REQUEST_TO_FEATURE,
    CARD_NETWORKS,
    CARD_TYPES,
    CONTRACT_FEATURES,
    DERIVED_FEATURES,
    DEVICE_INFO_FAMILIES,
    DEVICE_TYPES,
    FEATURE_COLUMNS,
    IEEE_TARGET,
    MISSING_CATEGORY,
    PRODUCT_CODES,
    assert_no_forbidden_columns,
)

# ---------------------------------------------------------------------------
# Normalization helpers
# ---------------------------------------------------------------------------

_EMAIL_RE = re.compile(r"^[^@\s]+@([^@\s]+)$")


def _clean_text(value: Any) -> str | None:
    if value is None or (isinstance(value, float) and np.isnan(value)):
        return None
    if pd.isna(value):
        return None
    text = str(value).strip()
    return text or None


def normalize_email_domain(value: Any) -> str | None:
    """Domain only, lowercased; full addresses are reduced to their domain."""
    text = _clean_text(value)
    if text is None:
        return None
    text = text.lstrip("@").lower()
    if "@" in text:
        text = text.rsplit("@", 1)[-1]
    match = _EMAIL_RE.match(text)
    if match:
        return match.group(1).lower()
    return text or None


def normalize_product_code(value: Any) -> str | None:
    text = _clean_text(value)
    if text is None:
        return None
    code = text.upper()
    return code if code in PRODUCT_CODES else None


def normalize_device_type(value: Any) -> str | None:
    text = _clean_text(value)
    if text is None:
        return None
    text = text.lower()
    return text if text in DEVICE_TYPES else None


def normalize_card_network(value: Any) -> str | None:
    text = _clean_text(value)
    if text is None:
        return None
    text = text.lower()
    aliases = {"amex": "american express", "american_express": "american express"}
    text = aliases.get(text, text)
    return text if text in CARD_NETWORKS else None


def normalize_card_type(value: Any) -> str | None:
    text = _clean_text(value)
    if text is None:
        return None
    text = text.lower()
    return text if text in CARD_TYPES else None


def normalize_device_info(value: Any) -> str | None:
    """Map Vesta DeviceInfo / V3 OS dropdown to a small OS family."""
    text = _clean_text(value)
    if text is None:
        return None
    low = text.lower()
    if low in DEVICE_INFO_FAMILIES:
        return low
    if "windows" in low:
        return "windows"
    if "macos" in low or "mac os" in low or "macintosh" in low:
        return "macos"
    if "ios" in low or "iphone" in low or "ipad" in low:
        return "ios"
    if "android" in low or "build/" in low or low.startswith(("sm-", "gt-", "ale-")):
        return "android"
    if "linux" in low:
        return "other"
    return "other"


def normalize_region(value: Any) -> str | None:
    text = _clean_text(value)
    if text is None:
        return None
    # Numeric Vesta addr1 codes stay numeric strings; app region labels are
    # upper-cased. Unmatched serving values are frequency-encoded as unknown.
    if re.fullmatch(r"\d+(\.0+)?", text):
        try:
            return str(int(float(text)))
        except ValueError:
            return text.upper()
    return text.upper()


def training_billing_country(value: Any) -> str | None:
    """Training addr2 numeric code -> v1 country bucket (US / OTHER / null)."""
    if value is None or pd.isna(value):
        return None
    try:
        code = float(value)
    except (TypeError, ValueError):
        return None
    if code == ADDR2_US_CODE:
        return "US"
    return "OTHER"


def serving_billing_country(value: Any) -> str | None:
    """Serving ISO-2 country -> v1 bucket; unmapped non-US -> null (MISSING).

    Per the approved contract, unknown non-US codes (e.g. MA) are not mapped
    to the rare high-risk OTHER training bucket.
    """
    text = _clean_text(value)
    if text is None:
        return None
    iso = text.upper()
    if iso in ("US", "OTHER"):
        return iso
    return None


def event_time_to_hour(series: pd.Series) -> pd.Series:
    """UTC hour 0-23 from Vesta seconds (training) or ISO timestamp (serving)."""
    if pd.api.types.is_numeric_dtype(series):
        hours = np.floor(series.astype(float) / 3600.0) % 24
        return hours.astype(int)
    parsed = pd.to_datetime(series, utc=True, errors="coerce")
    if parsed.notna().any():
        return parsed.dt.hour.astype("Int64")
    # Mixed/edge fallback: try numeric conversion.
    numeric = pd.to_numeric(series, errors="coerce")
    if numeric.notna().any():
        return (np.floor(numeric.astype(float) / 3600.0) % 24).astype("Int64")
    return pd.Series([pd.NA] * len(series), index=series.index, dtype="Int64")


# ---------------------------------------------------------------------------
# Point-in-time history (training; strictly prior timestamps)
# ---------------------------------------------------------------------------


def add_point_in_time_history(df: pd.DataFrame) -> pd.DataFrame:
    """Add the six base buyer-history aggregates causally for training.

    Entity proxy: ``card1`` (closest IEEE card/buyer history key). Only rows
    with ``TransactionDT < current TransactionDT`` count; same-timestamp rows
    are excluded so the training definition matches the serving SQL
    ``created_at < transfer.created_at`` semantics.
    """
    required = ["TransactionID", "TransactionDT", "TransactionAmt", "card1"]
    missing = [c for c in required if c not in df.columns]
    if missing:
        raise ValueError(f"Missing columns for PIT history: {missing}")

    work = df.copy()
    work["_ieee_orig_order"] = np.arange(len(work))
    keys = work["card1"].astype("string")
    # Missing card1 must not create artificial shared history.
    missing_mask = keys.isna() | (keys.str.strip() == "")
    keys = keys.mask(
        missing_mask,
        "__missing__" + work["TransactionID"].astype("string"),
    )

    order = np.lexsort(
        (
            work["TransactionID"].astype(str).to_numpy(),
            work["TransactionDT"].to_numpy(dtype=float),
        )
    )
    sorted_keys = keys.iloc[order].to_numpy()
    times = work["TransactionDT"].to_numpy(dtype=float)[order]
    amounts = work["TransactionAmt"].to_numpy(dtype=float)[order]
    n = len(work)

    count = np.zeros(n, dtype=float)
    count_24h = np.zeros(n, dtype=float)
    count_7d = np.zeros(n, dtype=float)
    days_since = np.full(n, np.nan, dtype=float)
    mean_before = np.full(n, np.nan, dtype=float)

    positions = np.arange(n)
    for _, pos_series in pd.Series(positions).groupby(sorted_keys, sort=False):
        pos = pos_series.to_numpy()
        t = times[pos]
        a = amounts[pos]
        # Prior rows are those with time strictly less than current time.
        k = np.searchsorted(t, t, side="left")
        count[pos] = k
        prefix = np.concatenate(([0.0], np.cumsum(a)))
        prev_sum = prefix[k]
        mean_before[pos] = np.divide(
            prev_sum,
            k,
            out=np.full(len(pos), np.nan),
            where=k > 0,
        )
        has_prev = k > 0
        days_since[pos[has_prev]] = (
            t[has_prev] - t[k[has_prev] - 1]
        ) / 86400.0
        left_24 = np.searchsorted(t, t - 86400.0, side="left")
        left_7d = np.searchsorted(t, t - 7 * 86400.0, side="left")
        count_24h[pos] = k - left_24
        count_7d[pos] = k - left_7d

    sorted_out = pd.DataFrame(
        {
            "_ieee_orig_order": work["_ieee_orig_order"].iloc[order].to_numpy(),
            "buyer_tx_count": count,
            "buyer_tx_count_24h": count_24h,
            "buyer_tx_count_7d": count_7d,
            "days_since_prev_tx": days_since,
            "mean_amount_before": mean_before,
            "buyer_has_history": (count > 0).astype("int8"),
        }
    )
    result = work.drop(columns=[c for c in BUYER_HISTORY_BASE_FIELDS if c in work.columns])
    result = result.merge(sorted_out, on="_ieee_orig_order", how="left")
    result = result.sort_values("_ieee_orig_order").drop(columns=["_ieee_orig_order"])
    return result.reset_index(drop=True)


# ---------------------------------------------------------------------------
# Contract mapping + feature builder
# ---------------------------------------------------------------------------


def _is_contract_frame(df: pd.DataFrame) -> bool:
    return "amount" in df.columns and "product_code" in df.columns


def _map_contract_series(df: pd.DataFrame) -> pd.DataFrame:
    out = pd.DataFrame(index=df.index)
    out["amount"] = pd.to_numeric(df["amount"], errors="coerce")

    for col, func in (
        ("product_code", normalize_product_code),
        ("billing_email_domain", normalize_email_domain),
        ("billing_country", serving_billing_country),
        ("device_type", normalize_device_type),
        ("card_network", normalize_card_network),
        ("card_type", normalize_card_type),
        ("billing_region", normalize_region),
        ("device_info", normalize_device_info),
    ):
        out[col] = df[col].map(func) if col in df.columns else None

    # Flattened or missing buyer-history fields -> cold-start defaults.
    defaults = {
        "buyer_tx_count": 0.0,
        "buyer_tx_count_24h": 0.0,
        "buyer_tx_count_7d": 0.0,
        "days_since_prev_tx": np.nan,
        "mean_amount_before": np.nan,
        "buyer_has_history": 0,
    }
    for col in BUYER_HISTORY_BASE_FIELDS:
        if col in df.columns:
            out[col] = pd.to_numeric(df[col], errors="coerce")
        else:
            out[col] = defaults[col]
    out["buyer_has_history"] = (
        pd.to_numeric(out["buyer_has_history"], errors="coerce").fillna(0).gt(0).astype("int8")
    )

    if "event_time" in df.columns:
        out["event_time"] = df["event_time"]
    return out


def to_contract_frame(df: pd.DataFrame) -> pd.DataFrame:
    """Map training IEEE columns or serving contract fields to contract names.

    Returns ``CONTRACT_FEATURES`` plus an ``event_time`` column when available
    (used to derive ``hour_of_day``). Idempotent for contract-style frames.
    """
    if _is_contract_frame(df):
        out = _map_contract_series(df)
        ordered = list(CONTRACT_FEATURES) + (["event_time"] if "event_time" in out else [])
        return out[ordered]

    required = ["TransactionID", "TransactionDT", "TransactionAmt", "ProductCD", "card1"]
    missing = [c for c in required if c not in df.columns]
    if missing:
        raise ValueError(f"Missing IEEE columns for contract mapping: {missing}")

    out = pd.DataFrame(index=df.index)
    out["amount"] = pd.to_numeric(df["TransactionAmt"], errors="coerce")
    out["product_code"] = df["ProductCD"].map(normalize_product_code)
    out["billing_email_domain"] = (
        df["P_emaildomain"].map(normalize_email_domain)
        if "P_emaildomain" in df.columns
        else None
    )
    out["billing_country"] = (
        df["addr2"].map(training_billing_country) if "addr2" in df.columns else None
    )
    out["device_type"] = (
        df["DeviceType"].map(normalize_device_type) if "DeviceType" in df.columns else None
    )
    out["card_network"] = (
        df["card4"].map(normalize_card_network) if "card4" in df.columns else None
    )
    out["card_type"] = (
        df["card6"].map(normalize_card_type) if "card6" in df.columns else None
    )
    out["billing_region"] = (
        df["addr1"].map(normalize_region) if "addr1" in df.columns else None
    )
    out["device_info"] = (
        df["DeviceInfo"].map(normalize_device_info) if "DeviceInfo" in df.columns else None
    )

    history = add_point_in_time_history(df)
    for col in BUYER_HISTORY_BASE_FIELDS:
        out[col] = history[col].to_numpy()

    out["event_time"] = pd.to_numeric(df["TransactionDT"], errors="coerce")
    return out[list(CONTRACT_FEATURES) + ["event_time"]].reset_index(drop=True)


def add_derived_features(df: pd.DataFrame) -> pd.DataFrame:
    """Compute the deterministic row-wise derived columns."""
    missing = [c for c in CONTRACT_FEATURES if c not in df.columns]
    if missing:
        raise ValueError(f"Missing contract columns: {missing}")
    out = df.copy()
    if "hour_of_day" not in out.columns:
        if "event_time" not in out.columns:
            raise ValueError("Missing event_time (or precomputed hour_of_day)")
        out["hour_of_day"] = event_time_to_hour(out["event_time"]).astype("float64")

    amount = pd.to_numeric(out["amount"], errors="coerce")
    out["log_amount"] = np.log1p(amount.clip(lower=0))

    mean_before = pd.to_numeric(out["mean_amount_before"], errors="coerce")
    has_history = pd.to_numeric(out["buyer_has_history"], errors="coerce").fillna(0) > 0
    ratio = amount / (mean_before + 1.0)
    out["amount_vs_buyer_mean"] = ratio.where(has_history & mean_before.notna(), np.nan)
    return out


def build_ieee_features(df: pd.DataFrame) -> pd.DataFrame:
    """Raw IEEE columns or serving contract frame -> exact FEATURE_COLUMNS."""
    contract = to_contract_frame(df)
    engineered = add_derived_features(contract)
    features = engineered.reindex(columns=FEATURE_COLUMNS).copy()
    assert_no_forbidden_columns(features)
    return features


def build_ieee_serving_features(df: pd.DataFrame) -> pd.DataFrame:
    """Alias for contract-style serving frames."""
    return build_ieee_features(df)


def contract_frame_from_request(features: dict[str, Any]) -> pd.DataFrame:
    """Convert a V3 IEEE-serving request ``features`` dict to a contract frame.

    Accepts either the nested ``buyer_history`` block (snake/camelCase keys) or
    already-flattened ``buyer_*`` fields. Missing optional fields/history are
    allowed and become null/cold-start values; never raises for null optional.
    """
    row: dict[str, Any] = {
        col: features.get(col)
        for col in (
            "amount",
            "product_code",
            "billing_email_domain",
            "billing_country",
            "device_type",
            "event_time",
            "card_network",
            "card_type",
            "billing_region",
            "device_info",
        )
    }
    history = features.get("buyer_history") or features.get("buyerHistory") or {}
    if not isinstance(history, dict):
        history = {}
    flattened: dict[str, Any] = {}
    for key, value in history.items():
        feature_name = BUYER_HISTORY_REQUEST_TO_FEATURE.get(key)
        if feature_name is not None:
            flattened[feature_name] = value
    for col in BUYER_HISTORY_BASE_FIELDS:
        if features.get(col) is not None:
            flattened[col] = features.get(col)
    # Cold-start defaults for missing history fields.
    defaults = {
        "buyer_tx_count": 0.0,
        "buyer_tx_count_24h": 0.0,
        "buyer_tx_count_7d": 0.0,
        "days_since_prev_tx": None,
        "mean_amount_before": None,
        "buyer_has_history": False,
    }
    for col, default in defaults.items():
        row[col] = flattened.get(col, default)
    return pd.DataFrame([row])


# ---------------------------------------------------------------------------
# Preprocessor (fit on fit split only)
# ---------------------------------------------------------------------------

NUMERIC_FEATURES = [
    "amount",
    "buyer_tx_count",
    "buyer_tx_count_24h",
    "buyer_tx_count_7d",
    "days_since_prev_tx",
    "mean_amount_before",
    "buyer_has_history",
    "hour_of_day",
    "log_amount",
    "amount_vs_buyer_mean",
]

LOW_CARDINALITY_FEATURES = [
    "product_code",
    "billing_country",
    "device_type",
    "card_network",
    "card_type",
    "device_info",
]

FREQUENCY_FEATURES = ["billing_email_domain", "billing_region"]

# Approved v3 ablation sets: v3_core excludes the four optional enrichment
# fields; v3_optional is the full served feature set.
OPTIONAL_ENRICHMENT_FEATURES = [
    "card_network",
    "card_type",
    "billing_region",
    "device_info",
]
FEATURE_SETS = {
    "v3_core": [c for c in FEATURE_COLUMNS if c not in OPTIONAL_ENRICHMENT_FEATURES],
    "v3_optional": list(FEATURE_COLUMNS),
}


class FrequencyEncoder(BaseEstimator, TransformerMixin):
    """Fit-split frequency encoding with 0.0 for unseen/missing categories."""

    def fit(self, X: Any, y: Any = None) -> "FrequencyEncoder":
        frame = X if isinstance(X, pd.DataFrame) else pd.DataFrame(X)
        self.feature_names_in_ = np.asarray(
            [str(c) for c in frame.columns], dtype=object
        )
        self.n_features_in_ = len(self.feature_names_in_)
        self.frequencies_: dict[str, dict[str, float]] = {}
        n = max(len(frame), 1)
        for idx, col in enumerate(self.feature_names_in_):
            series = frame.iloc[:, idx]
            normalized = series.astype("string").fillna(MISSING_CATEGORY).str.strip()
            counts = normalized.value_counts(normalize=False)
            self.frequencies_[str(col)] = {
                str(k): float(v) / n for k, v in counts.items()
            }
        return self

    def transform(self, X: Any) -> np.ndarray:
        frame = X if isinstance(X, pd.DataFrame) else pd.DataFrame(X)
        columns = []
        for idx, col in enumerate(self.feature_names_in_):
            series = frame.iloc[:, idx].astype("string").fillna(MISSING_CATEGORY).str.strip()
            mapping = self.frequencies_.get(str(col), {})
            columns.append(series.map(mapping).fillna(0.0).astype(float).to_numpy())
        if not columns:
            return np.zeros((len(frame), 0), dtype=float)
        return np.column_stack(columns)

    def get_feature_names_out(self, input_features: Iterable[str] | None = None) -> np.ndarray:
        names = input_features if input_features is not None else self.feature_names_in_
        return np.asarray([f"{col}_frequency" for col in names], dtype=object)


def build_ieee_preprocessor(feature_set: str = "v3_optional") -> ColumnTransformer:
    """Single fitted preprocessor shared by benchmark and serving.

    ``feature_set`` supports the P3/P4 ablation: ``v3_core`` (without the
    four optional enrichment fields) and ``v3_optional`` (full contract).
    """
    if feature_set not in FEATURE_SETS:
        raise ValueError(
            f"Unknown feature_set '{feature_set}'. Expected one of {sorted(FEATURE_SETS)}"
        )
    selected = set(FEATURE_SETS[feature_set])
    numeric_features = [c for c in NUMERIC_FEATURES if c in selected]
    low_card_features = [c for c in LOW_CARDINALITY_FEATURES if c in selected]
    frequency_features = [c for c in FREQUENCY_FEATURES if c in selected]
    covered = set(numeric_features) | set(low_card_features) | set(frequency_features)
    if covered != selected:
        missing = sorted(selected - covered)
        raise ValueError(f"Preprocessor does not cover feature_set '{feature_set}': missing {missing}")

    numeric_pipe = Pipeline(
        steps=[
            (
                "imputer",
                SimpleImputer(
                    strategy="median",
                    add_indicator=True,
                    keep_empty_features=True,
                ),
            ),
            ("scaler", StandardScaler()),
        ]
    )
    categorical_pipe = Pipeline(
        steps=[
            (
                "imputer",
                SimpleImputer(
                    strategy="constant",
                    fill_value=MISSING_CATEGORY,
                    keep_empty_features=True,
                ),
            ),
            (
                "onehot",
                OneHotEncoder(
                    handle_unknown="ignore",
                    sparse_output=False,
                    dtype=np.float64,
                ),
            ),
        ]
    )
    transformers = []
    if numeric_features:
        transformers.append(("num", numeric_pipe, numeric_features))
    if low_card_features:
        transformers.append(("cat", categorical_pipe, low_card_features))
    if frequency_features:
        transformers.append(("freq", FrequencyEncoder(), frequency_features))
    return ColumnTransformer(
        transformers=transformers,
        remainder="drop",
        verbose_feature_names_out=False,
    )


# ---------------------------------------------------------------------------
# Splits
# ---------------------------------------------------------------------------


def temporal_split_ieee(
    df: pd.DataFrame,
    *,
    fit_frac: float = 0.6,
    cal_frac: float = 0.2,
    time_col: str = "TransactionDT",
    tie_col: str = "TransactionID",
) -> tuple[pd.DataFrame, pd.DataFrame, pd.DataFrame]:
    """Chronological fit / calibration / test split with timestamp boundaries.

    Rows with the same timestamp stay in the same split (no boundary mixing).
    """
    fit_valid = 0.0 < fit_frac < 1.0
    cal_valid = 0.0 < cal_frac < 1.0
    if (not fit_valid) or (not cal_valid) or (fit_frac + cal_frac >= 1.0):
        raise ValueError("fit_frac and cal_frac must be in (0, 1) and sum < 1")
    if time_col not in df.columns:
        raise ValueError(f"Missing time column: {time_col}")
    sort_cols = [time_col] + ([tie_col] if tie_col in df.columns else [])
    ordered = df.sort_values(sort_cols, kind="mergesort").reset_index(drop=True)
    n = len(ordered)
    if n < 3:
        raise ValueError("Need at least 3 rows for temporal split")

    times = ordered[time_col].to_numpy()
    i1 = min(n - 1, max(1, int(n * fit_frac)))
    i2 = min(n - 1, max(i1 + 1, int(n * (fit_frac + cal_frac))))
    t1 = times[i1]
    t2 = times[i2]
    if t1 == t2:
        # Fall back to row-index split if timestamps are degenerate.
        fit = ordered.iloc[:i1]
        cal = ordered.iloc[i1:i2]
        test = ordered.iloc[i2:]
    else:
        fit = ordered[times < t1]
        cal = ordered[(times >= t1) & (times < t2)]
        test = ordered[times >= t2]
        if min(len(fit), len(cal), len(test)) < 1:
            fit = ordered.iloc[:i1]
            cal = ordered.iloc[i1:i2]
            test = ordered.iloc[i2:]
    return (
        fit.reset_index(drop=True),
        cal.reset_index(drop=True),
        test.reset_index(drop=True),
    )


def temporal_feature_splits(
    df: pd.DataFrame,
    *,
    fit_frac: float = 0.6,
    cal_frac: float = 0.2,
) -> tuple[
    tuple[pd.DataFrame, pd.Series],
    tuple[pd.DataFrame, pd.Series],
    tuple[pd.DataFrame, pd.Series],
]:
    """Chronological fit/cal/test split with globally causal PIT features.

    PIT history is computed once on the full ordered timeline (each row uses
    only strictly prior rows), then the feature frame is split by the same
    timestamp boundaries. This preserves history across split boundaries
    without leaking future rows/labels.
    """
    required = ["TransactionID", "TransactionDT", IEEE_TARGET]
    missing = [c for c in required if c not in df.columns]
    if missing:
        raise ValueError(f"Missing columns for temporal feature splits: {missing}")
    ordered = df.sort_values(
        ["TransactionDT", "TransactionID"], kind="mergesort"
    ).reset_index(drop=True)
    features = build_ieee_features(ordered)
    meta = ordered[["TransactionID", "TransactionDT", IEEE_TARGET]].copy()
    meta["_ieee_pos"] = np.arange(len(ordered))
    fit_meta, cal_meta, test_meta = temporal_split_ieee(
        meta, fit_frac=fit_frac, cal_frac=cal_frac
    )

    def take(part: pd.DataFrame) -> tuple[pd.DataFrame, pd.Series]:
        idx = part["_ieee_pos"].to_numpy(dtype=int)
        x = features.iloc[idx].reset_index(drop=True)
        y = ordered.iloc[idx][IEEE_TARGET].reset_index(drop=True)
        return x, y

    return take(fit_meta), take(cal_meta), take(test_meta)


def entity_disjoint_split_ieee(
    df: pd.DataFrame,
    *,
    entity_col: str = "card1",
    test_frac: float = 0.2,
    random_state: int = 42,
) -> tuple[pd.DataFrame, pd.DataFrame]:
    """Group split by entity (``card1``) with no overlap."""
    if entity_col not in df.columns:
        raise ValueError(f"Missing entity column: {entity_col}")
    splitter = GroupShuffleSplit(
        n_splits=1, test_size=test_frac, random_state=random_state
    )
    groups = df[entity_col].astype("string").fillna(MISSING_CATEGORY).to_numpy()
    train_idx, test_idx = next(splitter.split(df, groups=groups))
    train = df.iloc[train_idx].reset_index(drop=True)
    test = df.iloc[test_idx].reset_index(drop=True)
    if set(groups[train_idx]) & set(groups[test_idx]):
        raise AssertionError("Entity overlap between train and test split")
    return train, test


def history_bucket(series: pd.Series) -> pd.Series:
    """Coarse history buckets used for EDA/robustness slices."""
    values = pd.to_numeric(series, errors="coerce").fillna(0)
    return pd.cut(
        values,
        bins=[-1, 0, 1, 5, 20, 1e12],
        labels=["cold_start", "1_prior", "2_5", "6_20", "21_plus"],
    )


def target_series(df: pd.DataFrame) -> pd.Series:
    if IEEE_TARGET not in df.columns:
        raise ValueError(f"Missing target column: {IEEE_TARGET}")
    return df[IEEE_TARGET].reset_index(drop=True)
