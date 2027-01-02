# IEEE-CIS EDA Report — V3 E-Com Checkout (Role 4, Part 2)

**Generated:** 2027-01-02T16:02:31.539084+00:00 · **Dataset:** IEEE-CIS train (transaction + identity join) · **Scope:** `ECOM_PAYMENT` V3 proxy

## 1. Overview

| Metric | Value |
|---|---:|
| Source transaction rows × cols | 590,540 × 394 |
| Identity rows × cols | 144,233 × 41 |
| Selected joined rows × cols | 590,540 × 13 |
| Fraud / rate | 20,663 / 3.50% |
| Duplicate TransactionID | 0 |
| TransactionDT span | 182.00 days |
| Amount mean / median / p95 / p99 | 135.03 / 68.77 / 445.00 / 1104.00 |
| Amount ≤ 2,500 | 99.83% |
| Identity coverage — DeviceType / DeviceInfo | 23.84% / 20.09% |

Competition `test_*` labels are hidden; only labeled train files are used.

## 2. Missingness and cardinality (selected servable columns)

| Column | Missing % | Unique |
|---|---:|---:|
| `DeviceInfo` | 79.91% | 1,786 |
| `DeviceType` | 76.16% | 2 |
| `P_emaildomain` | 15.99% | 59 |
| `addr1` | 11.13% | 332 |
| `addr2` | 11.13% | 74 |
| `card4` | 0.27% | 4 |
| `card6` | 0.27% | 4 |
| `TransactionID` | 0.00% | 590,540 |
| `isFraud` | 0.00% | 2 |
| `TransactionDT` | 0.00% | 573,349 |
| `TransactionAmt` | 0.00% | 20,902 |
| `ProductCD` | 0.00% | 5 |
| `card1` | 0.00% | 13,553 |

## 3. Temporal drift

| Quintile | Rows | Fraud rate | Day range |
|---:|---:|---:|---:|
| 1 | 118,108 | 2.39% | 1.0–26.7 |
| 2 | 118,108 | 4.01% | 26.7–64.7 |
| 3 | 118,108 | 3.75% | 64.7–101.2 |
| 4 | 118,108 | 3.90% | 101.2–141.1 |
| 5 | 118,108 | 3.44% | 141.1–183.0 |

![Temporal fraud](figures/ieee_temporal_fraud.png)

## 4. Fraud by category / product / device

### ProductCD

| ProductCD | rows | frauds | fraud_rate |
|---|---|---|---|
| W | 439670 | 8969 | 2.04% |
| C | 68519 | 8008 | 11.69% |
| R | 37699 | 1426 | 3.78% |
| H | 33024 | 1574 | 4.77% |
| S | 11628 | 686 | 5.90% |

### Card network (`card4`)

| card4 | rows | frauds | fraud_rate |
|---|---|---|---|
| visa | 384767 | 13373 | 3.48% |
| mastercard | 189217 | 6496 | 3.43% |
| american express | 8328 | 239 | 2.87% |
| discover | 6651 | 514 | 7.73% |
| MISSING | 1577 | 41 | 2.60% |

### Card type (`card6`)

| card6 | rows | frauds | fraud_rate |
|---|---|---|---|
| debit | 439938 | 10674 | 2.43% |
| credit | 148986 | 9950 | 6.68% |
| MISSING | 1571 | 39 | 2.48% |
| debit or credit | 30 | 0 | 0.00% |
| charge card | 15 | 0 | 0.00% |

### Device type (identity join; missing is large)

| DeviceType | rows | frauds | fraud_rate |
|---|---|---|---|
| MISSING | 449730 | 9452 | 2.10% |
| desktop | 85165 | 5554 | 6.52% |
| mobile | 55645 | 5657 | 10.17% |

DeviceType fraud rate: mobile **10.17%**, desktop **6.52%**, missing **2.10%** — identity-presence coverage shift is material.

### DeviceInfo OS families (normalized)

| OS family | rows | frauds | fraud_rate |
|---|---|---|---|
| MISSING | 471874 | 12056 | 2.55% |
| windows | 47775 | 3131 | 6.55% |
| android | 24586 | 3411 | 13.87% |
| ios | 19783 | 1241 | 6.27% |
| other | 13949 | 546 | 3.91% |
| macos | 12573 | 278 | 2.21% |

Raw `DeviceInfo` top values:

| Value | Rows |
|---|---:|
| `MISSING` | 471,874 |
| `Windows` | 47,722 |
| `iOS Device` | 19,782 |
| `MacOS` | 12,573 |
| `Trident/7.0` | 7,440 |
| `rv:11.0` | 1,901 |
| `rv:57.0` | 962 |
| `SM-J700M Build/MMB29K` | 549 |
| `SM-G610M Build/MMB29K` | 461 |
| `SM-G531H Build/LMY48B` | 410 |
| `rv:59.0` | 362 |
| `SM-G935F Build/NRD90M` | 334 |
| `SM-G955U Build/NRD90M` | 328 |
| `SM-G532M Build/MMB29T` | 316 |
| `ALE-L23 Build/HuaweiALE-L23` | 312 |

## 5. Country (`addr2`) and email domain

`addr2` is a Vesta numeric code. v1 maps only `87` (dominant; likely US) → `US`; other non-null codes collapse to `OTHER` in training. **Serving unmapped non-US ISO (e.g. `MA`) → `MISSING`/null** in v1 to avoid mapping to a rare bucket; note that in this train data both `OTHER` and `MISSING` are elevated-risk relative to `US` (see table), so non-US demo behaviour must be checked in the P3 baseline and the country feature may be dropped if it destabilises calibration.

### Country buckets

| bucket | rows | frauds | fraud_rate |
|---|---|---|---|
| US | 520481 | 12477 | 2.40% |
| MISSING | 65706 | 7741 | 11.78% |
| OTHER | 4353 | 445 | 10.22% |

### Top `addr2` raw codes

| addr2 | rows | frauds | fraud_rate |
|---|---|---|---|
| 87.0 | 520481 | 12477 | 2.40% |
| -1.0 | 65706 | 7741 | 11.78% |
| 60.0 | 3084 | 279 | 9.05% |
| 96.0 | 638 | 89 | 13.95% |
| 32.0 | 91 | 6 | 6.59% |
| 65.0 | 82 | 44 | 53.66% |
| 16.0 | 55 | 0 | 0.00% |
| 31.0 | 47 | 0 | 0.00% |
| 19.0 | 33 | 0 | 0.00% |
| 26.0 | 25 | 0 | 0.00% |

### Top purchaser email domains

| P_emaildomain | rows | frauds | fraud_rate |
|---|---|---|---|
| gmail.com | 228355 | 9943 | 4.35% |
| yahoo.com | 100934 | 2297 | 2.28% |
| MISSING | 94456 | 2790 | 2.95% |
| hotmail.com | 45250 | 2396 | 5.30% |
| anonymous.com | 36998 | 859 | 2.32% |
| aol.com | 28289 | 617 | 2.18% |
| comcast.net | 7888 | 246 | 3.12% |
| icloud.com | 6267 | 197 | 3.14% |
| outlook.com | 5096 | 482 | 9.46% |
| msn.com | 4092 | 90 | 2.20% |
| att.net | 4033 | 30 | 0.74% |
| live.com | 3041 | 84 | 2.76% |
| sbcglobal.net | 2970 | 12 | 0.40% |
| verizon.net | 2705 | 22 | 0.81% |
| ymail.com | 2396 | 50 | 2.09% |

## 6. Card history / cold-start feasibility (`card1` proxy)

`card1`: **13,553** unique cards; max **14,932** rows/card; **25.41%** of cards appear once.

### Total card1 transaction count buckets (descriptive)

| card total bucket | rows | frauds | fraud_rate |
|---|---|---|---|
| 100_plus | 459983 | 17104 | 3.72% |
| 21_100 | 77812 | 2106 | 2.71% |
| 6_20 | 36287 | 926 | 2.55% |
| 3_5 | 9634 | 276 | 2.86% |
| 1_prior | 3444 | 146 | 4.24% |
| 2_prior | 3380 | 105 | 3.11% |

### Causal point-in-time history buckets (strictly prior timestamps)

| history bucket | rows | frauds | fraud_rate |
|---|---|---|---|
| 21_plus | 484560 | 17912 | 3.70% |
| 6_20 | 54175 | 1446 | 2.67% |
| 2_5 | 28143 | 706 | 2.51% |
| cold_start | 13553 | 348 | 2.57% |
| 1_prior | 10109 | 251 | 2.48% |

PIT stats: cold-start share **2.30%**, mean prior count **1263.91**, p95 **6110.0**, missing days-since-prev **2.30%**.

**Proxy interpretation:** `card1` has only 13,553 values but one value can cover up to 14,932 rows (mean prior count ~1,264), so it behaves like a card-range/issuer cluster rather than a single user/card. In the V3 demo `senderId` is one buyer with typically 0–5 purchases. This is a material history-distribution shift; P3/P5 must report low-history/cold-start calibration and review rates, and the model card must document the proxy. Cold-start rows here have 2.57% fraud vs 3.50% overall (descriptive only; model check follows).

## 7. Amount distribution

![Amount distribution](figures/ieee_amount_distribution.png)

## 8. V3 mapping and leakage implications

- **Product code**: `ProductCD` → `itemsSummary[].productCode` mapping (`electronics→W, accessories→R, travel→H, apparel→S, digital/gift-cards→C`); mixed-cart tie-break max line total then alphabetical.
- **Email**: domain only (`P_emaildomain`); full address never sent.
- **Country**: ISO sent by app; ML owns map; `US→87` only if confirmed; unmapped non-US → missing/null v1; never 422.
- **Device**: `DeviceType` direct; `DeviceInfo` normalized to `Windows/macOS/iOS/Android/Other`; `userAgentFamily` excluded from v1 model.
- **Event time**: `hour_of_day` only (UTC); day-of-week is not used because the dataset epoch/timezone reference is not confirmed. Serving uses `transfer.created_at`; `clientTimestamp` is audit-only.
- **History**: training entity `card1`; serving `senderId` from `risk.decisions` (all prior `ECOM_PAYMENT` decisions, current excluded, strict `created_at < transfer.created_at`). Cold-start/low-history slices required in model evaluation.
- **Leakage**: PIT features computed strictly from prior timestamps (no same-timestamp or future rows); raw IDs/labels/masked Vesta groups never enter the feature matrix; encoders fit on fit split only.
- **Tests**: `ml/training/tests/test_ieee_*.py` cover PIT leakage, parity, cold-start, nullable optional fields and artifact contract.

## 9. Figures

- `figures/ieee_fraud_by_product.png`
- `figures/ieee_fraud_by_device_type.png`
- `figures/ieee_temporal_fraud.png`
- `figures/ieee_amount_distribution.png`

