# IEEE-CIS P3 Baseline Report — V3 E-Commerce Checkout (Role 4, Part 2)

**Generated:** 2027-01-02T16:13:34.312165+00:00 · **Dataset:** IEEE-CIS train (labeled only) · **Protocol:** chronological 60/20/20 temporal split

## 1. Protocol and population

| Split | Rows | Frauds | Fraud rate | Day range |
|---|---:|---:|---:|---:|
| fit | 354,324 | 11,988 | 3.38% | 1.0–101.2 |
| calibration | 118,108 | 4,611 | 3.90% | 101.2–141.1 |
| test | 118,108 | 4,064 | 3.44% | 141.1–183.0 |

- Features are computed once on the full ordered timeline (strictly prior timestamps only; no same-timestamp/future leakage), then split by timestamp boundaries.
- `fit` trains the model + fits preprocessor/scaler/OHE/frequency encoder; `calibration` is held out for P5 probability calibration + conformal; `test` is never used for fitting/selection.
- Models: Logistic Regression (`class_weight=balanced`), HistGradientBoosting, XGBoost. Threshold 0.5 for classification metrics; PR-AUC is the primary ranking metric.
- Raw probabilities are uncalibrated here; P5 will fit isotonic/Platt calibration and conformal q-hats.

### Feature sets

| Feature set | Model inputs |
|---|---|
| v3_core | 14 |
| v3_optional | 18 |

`v3_core` = amount, product_code, billing_email_domain, billing_country, device_type, buyer history (6 base + ratio), hour/log/ratio. `v3_optional` adds card_network, card_type, billing_region, device_info.

## 2. Baseline results (temporal test)

### `v3_core`

| Model | ROC-AUC | PR-AUC | F1@0.5 | Precision | Recall | MCC | Brier | ECE | p95 ms | fit s |
|---|---|---|---|---|---|---|---|---|---|---|
| lr | 0.7353 | 0.1022 | 0.1255 | 0.0688 | 0.7141 | 0.1406 | 0.2397 | 0.4302 | 3.0004 | 1.1724 |
| histgb | 0.7802 | 0.1698 | 0.0574 | 0.4325 | 0.0308 | 0.1082 | 0.0309 | 0.0030 | 6.0508 | 3.4946 |
| xgb | 0.7715 | 0.1616 | 0.0630 | 0.4017 | 0.0342 | 0.1092 | 0.0312 | 0.0055 | 11.1153 | 3.3850 |

### `v3_optional`

| Model | ROC-AUC | PR-AUC | F1@0.5 | Precision | Recall | MCC | Brier | ECE | p95 ms | fit s |
|---|---|---|---|---|---|---|---|---|---|---|
| lr | 0.7391 | 0.1157 | 0.1289 | 0.0710 | 0.7010 | 0.1440 | 0.2307 | 0.4170 | 4.0794 | 2.4618 |
| histgb | 0.7853 | 0.1722 | 0.0682 | 0.3592 | 0.0376 | 0.1072 | 0.0310 | 0.0036 | 10.9337 | 4.6200 |
| xgb | 0.7891 | 0.1725 | 0.0753 | 0.3958 | 0.0416 | 0.1194 | 0.0309 | 0.0049 | 15.7558 | 3.1137 |

## 3. Ablation — V3-core vs V3-optional

| Model | core PR-AUC | optional PR-AUC | Δ PR-AUC | core recall | optional recall | core ROC-AUC | optional ROC-AUC |
|---|---|---|---|---|---|---|---|
| lr | 0.1022 | 0.1157 | 0.0135 | 0.7141 | 0.7010 | 0.7353 | 0.7391 |
| histgb | 0.1698 | 0.1722 | 0.0025 | 0.0308 | 0.0376 | 0.7802 | 0.7853 |
| xgb | 0.1616 | 0.1725 | 0.0109 | 0.0342 | 0.0416 | 0.7715 | 0.7891 |

Best overall: **v3_optional / xgb** with PR-AUC **0.1725** / ROC-AUC **0.7891**.

## 4. Calibration diagnostics (raw probabilities)

| Feature set | Model | Brier | ECE (10 uniform bins) | Mean predicted | Test fraud rate |
|---|---|---:|---:|---:|---:|
| `v3_core` | lr | 0.2397 | 0.4302 | 0.4646 | 3.44% |
| `v3_core` | histgb | 0.0309 | 0.0030 | 0.0338 | 3.44% |
| `v3_core` | xgb | 0.0312 | 0.0055 | 0.0316 | 3.44% |
| `v3_optional` | lr | 0.2307 | 0.4170 | 0.4514 | 3.44% |
| `v3_optional` | histgb | 0.0310 | 0.0036 | 0.0344 | 3.44% |
| `v3_optional` | xgb | 0.0309 | 0.0049 | 0.0331 | 3.44% |

![Calibration](figures/ieee_baseline_calibration.png)

## 5. Required slices — cold-start/history and non-US country (best model per feature set)

### `v3_core` / `histgb`

| Slice | Rows | Frauds | Fraud rate | PR-AUC | ROC-AUC | Recall | Precision | Brier | ECE | Pred +@0.5 | Mean p |
|---|---|---|---|---|---|---|---|---|---|---|---|
| history:cold_start | 823 | 38 | 4.62% | 0.2944 | 0.8447 | 0.0263 | 1.0000 | 0.0395 | 0.0194 | 0.12% | 0.0268 |
| history:1_prior | 759 | 25 | 3.29% | 0.1496 | 0.7876 | 0.0400 | 0.1667 | 0.0324 | 0.0151 | 0.79% | 0.0286 |
| history:2_5 | 2,659 | 71 | 2.67% | 0.2294 | 0.8128 | 0.0423 | 0.6000 | 0.0232 | 0.0039 | 0.19% | 0.0242 |
| history:6_20 | 7,026 | 181 | 2.58% | 0.1672 | 0.8015 | 0.0442 | 0.5714 | 0.0234 | 0.0045 | 0.20% | 0.0251 |
| history:21_plus | 106,841 | 3,749 | 3.51% | 0.1692 | 0.7769 | 0.0299 | 0.4259 | 0.0315 | 0.0029 | 0.25% | 0.0347 |
| country:US | 105,741 | 2,414 | 2.28% | 0.0929 | 0.7129 | 0.0340 | 0.4271 | 0.0218 | 0.0027 | 0.18% | 0.0255 |
| country:MISSING | 11,945 | 1,613 | 13.50% | 0.2761 | 0.7173 | 0.0267 | 0.4526 | 0.1097 | 0.0323 | 0.80% | 0.1059 |
| country:OTHER | 422 | 37 | 8.77% | 0.1713 | 0.7072 | 0.0000 | 0.0000 | 0.0813 | 0.0445 | 0.47% | 0.0652 |
| country:non_us_or_missing | 12,367 | 1,650 | 13.34% | 0.2723 | 0.7177 | 0.0261 | 0.4433 | 0.1087 | 0.0327 | 0.78% | 0.1046 |

### `v3_optional` / `xgb`

| Slice | Rows | Frauds | Fraud rate | PR-AUC | ROC-AUC | Recall | Precision | Brier | ECE | Pred +@0.5 | Mean p |
|---|---|---|---|---|---|---|---|---|---|---|---|
| history:cold_start | 823 | 38 | 4.62% | 0.2902 | 0.8357 | 0.0000 | 0.0000 | 0.0392 | 0.0175 | 0.00% | 0.0287 |
| history:1_prior | 759 | 25 | 3.29% | 0.1092 | 0.8062 | 0.0400 | 0.2500 | 0.0329 | 0.0219 | 0.53% | 0.0273 |
| history:2_5 | 2,659 | 71 | 2.67% | 0.2153 | 0.8016 | 0.0423 | 0.7500 | 0.0234 | 0.0041 | 0.15% | 0.0228 |
| history:6_20 | 7,026 | 181 | 2.58% | 0.1988 | 0.8123 | 0.0608 | 0.5789 | 0.0228 | 0.0051 | 0.27% | 0.0232 |
| history:21_plus | 106,841 | 3,749 | 3.51% | 0.1717 | 0.7862 | 0.0411 | 0.3850 | 0.0316 | 0.0050 | 0.37% | 0.0341 |
| country:US | 105,741 | 2,414 | 2.28% | 0.0955 | 0.7254 | 0.0377 | 0.4573 | 0.0218 | 0.0030 | 0.19% | 0.0241 |
| country:MISSING | 11,945 | 1,613 | 13.50% | 0.2752 | 0.7319 | 0.0484 | 0.3421 | 0.1103 | 0.0401 | 1.91% | 0.1119 |
| country:OTHER | 422 | 37 | 8.77% | 0.1959 | 0.7386 | 0.0000 | 0.0000 | 0.0778 | 0.0408 | 0.00% | 0.0557 |
| country:non_us_or_missing | 12,367 | 1,650 | 13.34% | 0.2735 | 0.7328 | 0.0473 | 0.3421 | 0.1092 | 0.0401 | 1.84% | 0.1100 |

![History slices](figures/ieee_baseline_history_slices.png)

![PR curves](figures/ieee_baseline_pr_curves.png)

## 6. Observations and limitations

- Temporal test fraud rate is **3.44%**; fit/calibration/test are chronological and the test split is untouched.
- Best PR-AUC **0.1725** (v3_optional / xgb); optional enrichment delta PR-AUC is **0.0109** vs v3_core for the same model.
- Archive smoke baseline PR-AUC 0.2196 had mild full-data aggregate leakage; any comparison must keep that caveat.
- **Calibration:** raw probabilities are not calibrated yet (class-weighted LR, unweighted trees); ECE/Brier above are diagnostics only. P5 will calibrate on the calibration split before conformal.
- **Cold-start / history proxy:** `card1` is an issuer/card-range cluster (mean prior count ~1,264 in EDA), not a single user; serving `senderId` usually has 0–5 prior purchases. Check the `history:*` slices — low-history calibration/review must be re-checked after P5 calibration and in P5 robustness.
- **Non-US country:** serving `MA`/unmapped ISO maps to `MISSING`/null in v1; `MISSING` and `OTHER` are elevated-risk in train. Check `country:*` slices; if calibration or demo behaviour is poor, drop `billing_country` from the served feature set and document (API unchanged).
- **Identity coverage shift:** training has 76% missing DeviceType / 80% missing DeviceInfo; the app may collect these more often. Treat test scores as a Vesta proxy, not an app-calibrated truth; no app labels exist.
- **No R5:** metrics are model/ranking/calibration diagnostics only; V3 policy E1–E5 (no near-drain rule) is evaluated in P5.

## 7. Reproduce

```bash
python -m ml.training.scripts.run_ieee_baseline
```

Metrics JSON: `ml/training/results/ieee_baseline_metrics.json`.
