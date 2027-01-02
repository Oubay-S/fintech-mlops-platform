"""IEEE-CIS V3 preprocessing / PIT / parity guards (Part 2, P2)."""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from ml.ieee.preprocessing import (
    FEATURE_SETS,
    add_point_in_time_history,
    build_ieee_features,
    build_ieee_preprocessor,
    contract_frame_from_request,
    entity_disjoint_split_ieee,
    temporal_feature_splits,
    temporal_split_ieee,
)
from ml.ieee.schema import (
    CONTRACT_FEATURES,
    DERIVED_FEATURES,
    FEATURE_COLUMNS,
    assert_no_forbidden_columns,
)


def _pit_frame() -> pd.DataFrame:
    return pd.DataFrame(
        {
            "TransactionID": [1, 2, 3, 4, 5],
            "TransactionDT": [0.0, 3600.0, 86400.0, 86400.0, 100.0],
            "TransactionAmt": [10.0, 20.0, 30.0, 40.0, 5.0],
            "card1": ["A", "A", "A", "A", "B"],
        }
    )


def test_pit_history_strictly_prior_and_windows() -> None:
    out = add_point_in_time_history(_pit_frame())

    assert out["buyer_tx_count"].tolist() == [0, 1, 2, 2, 0]
    assert out["buyer_has_history"].tolist() == [0, 1, 1, 1, 0]
    assert out["buyer_tx_count_24h"].tolist() == [0, 1, 2, 2, 0]
    assert out["buyer_tx_count_7d"].tolist() == [0, 1, 2, 2, 0]

    # Row 2 mean prior amount=10; row 3/4 mean prior amounts=(10+20)/2=15.
    assert out.loc[0, "mean_amount_before"] != out.loc[0, "mean_amount_before"]  # NaN
    assert out.loc[1, "mean_amount_before"] == pytest.approx(10.0)
    assert out.loc[2, "mean_amount_before"] == pytest.approx(15.0)
    assert out.loc[3, "mean_amount_before"] == pytest.approx(15.0)
    assert out.loc[1, "days_since_prev_tx"] == pytest.approx(3600 / 86400)
    assert out.loc[2, "days_since_prev_tx"] == pytest.approx((86400 - 3600) / 86400)
    # Same timestamp row 4 must not count row 3 (strict created_at <).
    assert out.loc[3, "days_since_prev_tx"] == pytest.approx((86400 - 3600) / 86400)
    assert out.loc[4, "buyer_tx_count"] == 0


def test_pit_does_not_leak_future_rows() -> None:
    full = add_point_in_time_history(_pit_frame())
    # Changing a later row's amount must not change earlier row features.
    changed = _pit_frame()
    changed.loc[4, "TransactionAmt"] = 999999.0
    out = add_point_in_time_history(changed)
    cols = ["buyer_tx_count", "buyer_tx_count_24h", "mean_amount_before"]
    pd.testing.assert_frame_equal(full.loc[:3, cols], out.loc[:3, cols])


def _training_frame() -> pd.DataFrame:
    return pd.DataFrame(
        [
            {
                "TransactionID": 1,
                "isFraud": 0,
                "TransactionDT": 86400.0,
                "TransactionAmt": 50.0,
                "ProductCD": "W",
                "card1": 123,
                "card4": "visa",
                "card6": "credit",
                "addr1": 299,
                "addr2": 87,
                "P_emaildomain": "Gmail.com",
                "DeviceType": "desktop",
                "DeviceInfo": "Windows",
            },
            {
                "TransactionID": 2,
                "isFraud": 1,
                "TransactionDT": 86400.0 + 14 * 3600,
                "TransactionAmt": 100.0,
                "ProductCD": "C",
                "card1": 123,
                "card4": "discover",
                "card6": "credit",
                "addr1": 325,
                "addr2": 60,
                "P_emaildomain": "Yahoo.com",
                "DeviceType": "mobile",
                "DeviceInfo": "SM-J700M Build/MMB29K",
            },
        ]
    )


def test_build_features_training_and_exact_columns() -> None:
    features = build_ieee_features(_training_frame())
    assert list(features.columns) == list(FEATURE_COLUMNS)
    assert_no_forbidden_columns(features)
    assert features.loc[1, "hour_of_day"] == 14
    assert features.loc[1, "buyer_tx_count"] == 1
    assert features.loc[1, "mean_amount_before"] == pytest.approx(50.0)
    assert features.loc[1, "amount_vs_buyer_mean"] == pytest.approx(100 / 51)
    assert features.loc[1, "billing_country"] == "OTHER"
    assert features.loc[1, "device_info"] == "android"
    assert np.isnan(features.loc[0, "amount_vs_buyer_mean"])


def test_training_serving_parity_for_mapped_rows() -> None:
    training_features = build_ieee_features(_training_frame())

    # Row 1 (cold start, US, desktop, no optional card/deviceInfo fields missing)
    serving_row1 = {
        "amount": 50.0,
        "product_code": "W",
        "billing_email_domain": "gmail.com",
        "billing_country": "US",
        "device_type": "desktop",
        "event_time": "1970-01-01T00:00:00Z",
        "card_network": "visa",
        "card_type": "credit",
        "billing_region": "299",
        "device_info": "Windows",
    }
    serving1 = build_ieee_features(
        contract_frame_from_request(serving_row1)
    )
    for col in FEATURE_COLUMNS:
        a, b = training_features.loc[0, col], serving1.loc[0, col]
        if isinstance(a, (float, np.floating)) or isinstance(b, (float, np.floating)):
            if pd.isna(a) and pd.isna(b):
                continue
            assert float(a) == pytest.approx(float(b)), col
        else:
            assert a == b, col

    # Row 2 (has history, OTHER country, android, hour 14)
    serving_row2 = {
        "amount": 100.0,
        "product_code": "C",
        "billing_email_domain": "yahoo.com",
        "billing_country": "OTHER",
        "device_type": "mobile",
        "event_time": "1970-01-02T14:00:00Z",
        "card_network": "discover",
        "card_type": "credit",
        "billing_region": "325",
        "device_info": "Android",
        "buyer_history": {
            "tx_count": 1,
            "tx_count_24h": 1,
            "tx_count_7d": 1,
            "days_since_prev_tx": (14 * 3600) / 86400,
            "mean_amount": 50.0,
            "has_history": True,
        },
    }
    serving2 = build_ieee_features(
        contract_frame_from_request(serving_row2)
    )
    for col in FEATURE_COLUMNS:
        a, b = training_features.loc[1, col], serving2.loc[0, col]
        if isinstance(a, (float, np.floating)) or isinstance(b, (float, np.floating)):
            if pd.isna(a) and pd.isna(b):
                continue
            assert float(a) == pytest.approx(float(b)), col
        else:
            assert a == b, col


def test_optional_nulls_and_unknown_country_are_safe() -> None:
    request = {
        "amount": 25.0,
        "product_code": "W",
        "billing_email_domain": None,
        "billing_country": "MA",
        "device_type": None,
        "event_time": "2027-01-02T12:00:00Z",
        "card_network": None,
        "card_type": None,
        "billing_region": None,
        "device_info": None,
        "buyer_history": None,
    }
    features = build_ieee_features(contract_frame_from_request(request))
    assert features.loc[0, "hour_of_day"] == 12
    # Unmapped non-US ISO -> missing/null in v1 (not OTHER).
    assert pd.isna(features.loc[0, "billing_country"])
    assert pd.isna(features.loc[0, "amount_vs_buyer_mean"])
    assert features.loc[0, "buyer_tx_count"] == 0
    assert features.loc[0, "buyer_has_history"] == 0


def test_preprocessor_deterministic_and_handles_nulls_unknowns() -> None:
    train_features = build_ieee_features(_training_frame())
    pre = build_ieee_preprocessor()
    transformed = pre.fit_transform(train_features)
    names_1 = list(pre.get_feature_names_out())
    assert transformed.shape[0] == 2
    assert transformed.shape[1] == len(names_1)
    assert any(name.endswith("_frequency") for name in names_1)
    assert np.isfinite(transformed).all()

    # Deterministic fit/transform on same input.
    pre2 = build_ieee_preprocessor()
    transformed2 = pre2.fit_transform(train_features)
    assert list(pre2.get_feature_names_out()) == names_1
    np.testing.assert_allclose(transformed, transformed2)

    # All-null optional + unknown email domain + unseen region.
    request = {
        "amount": 19.99,
        "product_code": "S",
        "billing_email_domain": "brand-new-domain.example",
        "billing_country": "MA",
        "device_type": None,
        "event_time": "2027-01-02T23:00:00Z",
        "card_network": None,
        "card_type": None,
        "billing_region": "CA",
        "device_info": None,
    }
    one = build_ieee_features(contract_frame_from_request(request))
    out = pre.transform(one)
    assert out.shape == (1, transformed.shape[1])
    assert np.isfinite(out).all()


def test_forbidden_columns_detected() -> None:
    with pytest.raises(ValueError, match="Forbidden"):
        assert_no_forbidden_columns(pd.DataFrame({"isFraud": [0]}))
    with pytest.raises(ValueError, match="Forbidden"):
        assert_no_forbidden_columns(pd.DataFrame({"V14": [1.2]}))
    with pytest.raises(ValueError, match="Forbidden"):
        assert_no_forbidden_columns(pd.DataFrame({"card1": [123]}))


def test_temporal_and_entity_disjoint_splits() -> None:
    df = pd.DataFrame(
        {
            "TransactionID": list(range(10)),
            "TransactionDT": [i * 100.0 for i in range(10)],
            "isFraud": [0, 0, 1, 0, 0, 1, 0, 0, 1, 0],
            "card1": [i // 2 for i in range(10)],
        }
    )
    fit, cal, test = temporal_split_ieee(df, fit_frac=0.6, cal_frac=0.2)
    assert len(fit) == 6 and len(cal) == 2 and len(test) == 2
    assert fit["TransactionDT"].max() < cal["TransactionDT"].min()
    assert cal["TransactionDT"].max() < test["TransactionDT"].min()
    assert len(fit) + len(cal) + len(test) == len(df)

    train, unseen = entity_disjoint_split_ieee(df, test_frac=0.2, random_state=42)
    assert set(train["card1"]) & set(unseen["card1"]) == set()
    assert len(train) + len(unseen) == len(df)

def test_temporal_feature_splits_preserve_cross_split_history() -> None:
    rows = []
    for i in range(10):
        rows.append(
            {
                "TransactionID": i,
                "isFraud": 1 if i == 9 else 0,
                "TransactionDT": i * 100.0,
                "TransactionAmt": 10.0 + i,
                "ProductCD": "W",
                "card1": 1 if i < 9 else 2,
                "card4": "visa",
                "card6": "credit",
                "addr1": 299,
                "addr2": 87,
                "P_emaildomain": "gmail.com",
                "DeviceType": "desktop",
                "DeviceInfo": "Windows",
            }
        )
    df = pd.DataFrame(rows)
    (fit_X, fit_y), (cal_X, cal_y), (test_X, test_y) = temporal_feature_splits(
        df, fit_frac=0.6, cal_frac=0.2
    )
    assert len(fit_X) == 6 and len(cal_X) == 2 and len(test_X) == 2
    assert len(fit_y) == 6 and len(cal_y) == 2 and len(test_y) == 2
    # The test row with card1=1? card1=2 at i=9 has no prior card1=2 -> cold start;
    # cal row i=7/8 with card1=1 must retain history from fit rows (6 prior rows).
    assert test_X.loc[1, "buyer_tx_count"] == 0
    assert int(cal_X["buyer_tx_count"].iloc[0]) == 6


def test_v3_core_preprocessor_subset() -> None:
    assert "card_network" not in FEATURE_SETS["v3_core"]
    assert "card_network" in FEATURE_SETS["v3_optional"]
    train_features = build_ieee_features_safe()
    core = build_ieee_preprocessor("v3_core")
    transformed = core.fit_transform(train_features)
    assert transformed.shape[0] == len(train_features)
    assert transformed.shape[1] > 0
    optional = build_ieee_preprocessor("v3_optional")
    transformed_optional = optional.fit_transform(train_features)
    assert transformed_optional.shape[1] >= transformed.shape[1]
    with pytest.raises(ValueError, match="Unknown feature_set"):
        build_ieee_preprocessor("nope")


def build_ieee_features_safe() -> pd.DataFrame:
    return build_ieee_features(_training_frame())

