# IEEE-CIS P5 Calibration, Conformal Sweep & E1–E5 Decision Report

**Generated:** 2027-01-02T18:22:18.963244+00:00 · **Champion:** `v3_optional` / **XGBoost** (from P4) · **Role 4, Part 2**

## 1. Champion and protocol

- Champion: **`v3_optional` / XGBoost**. P4 result: RF had slightly higher mean PR-AUC (0.3997 vs 0.3965) but the difference was not significant (Holm p=0.229); XGB had significantly better ROC-AUC (0.8687 vs 0.8598), trained on full data, and supports native `pred_contribs` explanations. This is documented in the model card/P6.
- Temporal 60/20/20 split; calibration split further split chronologically into probability-fit (25%), calibration-eval (10%), conformal-calibration (65%). The final test split is untouched.
- Probability calibration is fit on probability-fit, chosen on calibration-eval (Brier then ECE), refit on probability-fit+eval, and applied to conformal-calibration + test.
- Policy: V3 **E1–E5** only (`E3` `{fraud}` reject; `E4` ambiguous/empty review; `E5` `{legit}` approve). **No R5 near-drain rule.** E1 account status and E2 transport/degraded are outside the dataset/model simulation.

### Splits

| Split | Rows | Frauds | Fraud rate |
|---|---:|---:|---:|
| fit | 354,324 | 11,988 | 3.38% |
| calibration | 118,108 | 4,611 | 3.90% |
| prob_fit | 29,527 | 1,138 | 3.85% |
| prob_eval | 11,810 | 543 | 4.60% |
| conformal_cal | 76,771 | 2,930 | 3.82% |
| test | 118,108 | 4,064 | 3.44% |

## 2. Probability calibration diagnostics

| Candidate | Calibration-eval Brier | Calibration-eval ECE |
|---|---:|---:|
| identity | 0.03780 | 0.00764 |
| isotonic | 0.03776 | 0.00598 |
| platt | 0.03772 | 0.00593 |

**Chosen calibrator:** `platt` (refit on probability-fit+eval).

| Test metric | Raw XGB | Calibrated |
|---|---:|---:|
| roc_auc | 0.78906 | 0.78906 |
| pr_auc | 0.17252 | 0.17252 |
| brier | 0.03093 | 0.03110 |
| ece | 0.00490 | 0.00460 |

![Calibration](figures/ieee_conformal_calibration.png)

## 3. Standard Mondrian split-conformal sweep (temporal test)

| Confidence | q_legit | q_fraud | Coverage legit | Coverage fraud | Avg set | Empty | Both | E3 reject | E4 review | E5 approve | Frauds caught | Frauds missed | Legit rejected (E3) |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 0.50 | 0.0159 | 0.9273 | 50.36% | 45.52% | 0.594 | 47,932 | 0 | 10.31% | 40.58% | 49.10% | 3,499/4,064 | 565 | 10,331 |
| 0.60 | 0.0204 | 0.9525 | 60.24% | 56.55% | 0.759 | 28,484 | 0 | 17.01% | 24.12% | 58.87% | 3,234/4,064 | 830 | 17,796 |
| 0.70 | 0.0270 | 0.9677 | 70.42% | 67.57% | 0.948 | 6,092 | 0 | 25.89% | 5.16% | 68.95% | 2,936/4,064 | 1,128 | 27,830 |
| 0.75 | 0.0318 | 0.9737 | 75.19% | 72.76% | 1.055 | 0 | 6,531 | 26.29% | 5.53% | 68.18% | 2,957/4,064 | 1,107 | 28,291 |
| 0.80 | 0.0387 | 0.9791 | 80.20% | 78.96% | 1.189 | 0 | 22,287 | 21.24% | 18.87% | 59.89% | 3,209/4,064 | 855 | 22,577 |
| 0.85 | 0.0497 | 0.9832 | 85.32% | 84.55% | 1.326 | 0 | 38,517 | 16.08% | 32.61% | 51.31% | 3,436/4,064 | 628 | 16,745 |
| 0.90 | 0.0696 | 0.9873 | 90.42% | 90.06% | 1.490 | 0 | 57,917 | 10.86% | 49.04% | 40.10% | 3,660/4,064 | 404 | 10,929 |
| 0.95 | 0.1191 | 0.9909 | 95.35% | 94.71% | 1.667 | 0 | 78,783 | 5.64% | 66.70% | 27.65% | 3,849/4,064 | 215 | 5,299 |
| 0.99 | 0.3312 | 0.9953 | 99.04% | 99.02% | 1.889 | 0 | 105,048 | 1.38% | 88.94% | 9.68% | 4,024/4,064 | 40 | 1,100 |

![Trade-off](figures/ieee_conformal_tradeoff.png)

### Finding: standard conformal cannot satisfy the E4 <=10% budget safely

- At high confidence (0.95/0.99), coverage is good but most transactions become **E4 review** (66.7% / 88.9% on test), overloading the queue.
- At lower confidence (e.g. 0.70), E4 review drops to 5.2% but **27,830 legitimate rows are rejected** and 1,128/4,064 frauds are auto-approved.
- This is a model-strength limitation on the V3 servable feature set (temporal test PR-AUC ~0.17), not a tuning artifact. It must be surfaced to Backend/Product; do not silently ship high-confidence conformal with a 60–90% review rate.

## 4. Recommended interim operating point — budget-constrained calibrated risk band

Because no standard confidence meets the approved **E4 ≤ 10%** budget with acceptable false rejects, this is a **budget-constrained risk band** (method `budget_constrained`) calibrated on the conformal split:

- E5 approve if `p <= t_low`; E4 review if `t_low < p < t_high` (prediction set `{legit,fraud}`); E3 reject if `p >= t_high` (`{fraud}`).
- Thresholds: **t_low = 0.0790**, **t_high = 0.5094** → q_hat_legit = **0.5094**, q_hat_fraud = **0.9210**.
- **This is NOT a standard high-confidence conformal coverage guarantee**; it trades fraud coverage for the ≤10% review budget. It requires Backend/Product sign-off before P6 packaging, or a decision to raise the review budget / improve the model.
- Note: on test, `country:MISSING` (where unmatched non-US/MA maps) has **44.10% E4 review** vs `US` **4.87%** under the budget band; this must be considered for the demo path and may justify dropping `billing_country` from the served feature set (API unchanged).

| Split | E3 reject | E4 review | E5 approve | Frauds caught | Frauds missed | Legit rejected (E3) | Coverage legit | Coverage fraud |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| calibration_conformal | 0.50% | 9.50% | 90.00% | 1,400/2,930 (47.8%) | 1,530 (52.2%) | 169 (0.23%) | 99.77% | 47.78% |
| test | 0.46% | 8.90% | 90.64% | 1,777/4,064 (43.7%) | 2,287 (56.3%) | 331 (0.29%) | 99.71% | 43.73% |

### Decision needed from Backend/Product

1. **Accept the budget-constrained risk band** with the observed missed-fraud / low fraud coverage trade-off (operating point above), or
2. **Raise the E4 review budget** and use higher-coverage conformal thresholds (table in §3), or
3. **Improve the model/features** before real deployment (more servable history/card features, app-specific calibration data); keep V3 stub mode for the demo meanwhile.

No R5 near-drain rule is added. PaySim R1–R6 remains untouched.

## 5. Budget operating point — required slices (temporal test)

| Slice | Rows | Frauds | Fraud rate | E3 reject | E4 review | E5 approve | Frauds caught | Missed frauds | Legit false reject | Coverage fraud |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| history:cold_start | 823 | 38 | 4.62% | 0.12% | 6.80% | 93.07% | 16/38 | 22 | 0 | 42.11% |
| history:1_prior | 759 | 25 | 3.29% | 0.53% | 6.72% | 92.75% | 7/25 | 18 | 3 | 28.00% |
| history:2_5 | 2,659 | 71 | 2.67% | 0.15% | 6.69% | 93.16% | 32/71 | 39 | 1 | 45.07% |
| history:6_20 | 7,026 | 181 | 2.58% | 0.30% | 6.13% | 93.57% | 76/181 | 105 | 8 | 41.99% |
| history:21_plus | 106,841 | 3,749 | 3.51% | 0.48% | 9.17% | 90.35% | 1,646/3,749 | 2,103 | 319 | 43.91% |
| country:US | 105,741 | 2,414 | 2.28% | 0.23% | 4.87% | 94.90% | 516/2,414 | 1,898 | 137 | 21.38% |
| country:MISSING | 11,945 | 1,613 | 13.50% | 2.54% | 44.10% | 53.36% | 1,241/1,613 | 372 | 194 | 76.94% |
| country:OTHER | 422 | 37 | 8.77% | 0.00% | 23.22% | 76.78% | 20/37 | 17 | 0 | 54.05% |
| country:non_us_or_missing | 12,367 | 1,650 | 13.34% | 2.45% | 43.39% | 54.16% | 1,261/1,650 | 389 | 194 | 76.42% |

## 6. Artifacts

- Config: `ml/training/docs/uncertainty_config_ieee.json` (method `budget_constrained`; q-hats above).
- Metrics: `ml/training/results/ieee_conformal_metrics.json`.
- Figures: `ml/training/docs/figures/ieee_conformal_{calibration,tradeoff}.png`.
- Reproduce: `python -m ml.training.scripts.run_ieee_conformal`.
