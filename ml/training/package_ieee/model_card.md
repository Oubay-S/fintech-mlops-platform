# Model Card — `ieee-cis-fraud-detector` (IEEE-CIS V3 E-Commerce Checkout)

**Generated:** 2027-01-02T18:22:29.266736+00:00 · **Owner:** ML Training (Role 4) · **Model family:** `IEEE_CIS`
**Algorithm:** XGBClassifier + Platt probability calibration
**Contract:** feature list `ieee-v1` · **Dataset:** `ieee_cis_v1`
**Uncertainty method:** `budget_constrained` · `confidence_level`: `null (budget-constrained risk band; NOT a formal conformal coverage guarantee)` · review budget ≤ 10.0% · reject budget ≤ 0.5%
**Band thresholds:** `approve_max_p = 0.0790`, `reject_min_p = 0.5094`

## Intended use

Risk scoring for V3 **`ECOM_PAYMENT`** e-commerce checkouts (hosted payment gateway / shop).
Advisory output only; Risk applies V3 **E1–E5** (no R5 near-drain rule):
E3 `{fraud}` → reject; E4 uncertain/ambiguous → review; E5 `{legit}` → approve.
**Not validated on real money, real users, or real chargeback labels.**

## Champion selection

- Feature set **`v3_optional`** (18 model inputs): amount, product_code, billing_email_domain,
  billing_country, device_type, card_network, card_type, billing_region, device_info,
  6 base buyer-history aggregates, hour_of_day, log_amount, amount_vs_buyer_mean.
- Algorithm **XGBoost** from P4: RF had slightly higher mean PR-AUC (0.3997 vs 0.3965,
  not significant, Holm p=0.229); XGB had significantly better ROC-AUC (0.8687 vs 0.8598),
  trained on full data (RF capped at 150k) and supports native `pred_contribs` explanations.
- Probability calibration: **platt** (selected on chronological calibration-eval
  by Brier/ECE; refit on probability-fit+eval), then budget thresholds calibrated on the
  held-out conformal subset.

## Validated metrics (untouched final 20% temporal test, 118,108 rows / 4,064 frauds = 3.44%)

| Metric | Value |
|---|---:|
| ROC-AUC | 0.7891 |
| PR-AUC | 0.1725 |
| F1 @0.5 | 0.0952 |
| Precision @0.5 | 0.3817 |
| Recall @0.5 | 0.0544 |
| MCC @0.5 | 0.1337 |
| Brier | 0.031101 |
| ECE (10 bins) | 0.004602 |
| E3 reject rate | 0.46% |
| E4 review rate | 8.90% |
| E5 approve rate | 90.64% |
| Frauds caught (E3+E4) | 43.73% |
| Frauds missed (E5 auto-approve) | 56.27% |
| Coverage — legit / fraud | 99.71% / 43.73% |
| Inference p95 (base pipeline) | 7.3 ms |

## Decision rule (`budget_constrained`)

- E5 approve if calibrated `p ≤ t_low = 0.0790` (`approve_max_p`)
- E4 review if `t_low < p < t_high = 0.5094` → prediction set `{legit, fraud}`
- E3 reject if `p ≥ t_high` → prediction set `{fraud}` (`reject_min_p`)
- Equivalent config fields: `q_hat_legit = 0.509398`, `q_hat_fraud = 0.920999`.
- **This is a budget-constrained risk band, NOT a standard high-confidence conformal coverage guarantee.**
  Standard Mondrian at 0.99 would send 88.94% of checkouts to review (and reject 1,100 legit rows);
  at 0.70 review is 5.16% but 27,830 legit rows are rejected. Backend/Product approved **option 1**
  (conditional on honest labeling): method `budget_constrained`, `confidence_level=null`, thresholds
  `p≤0.0790` approve / `0.0790<p<0.5094` review / `p≥0.5094` reject. Role 4 adopted the acceptable
  fallback for `billing_country`: keep the frozen artifact, document the `country:MISSING` review
  rate (see below), and use **US as the default/reference country** in standard checkout demo
  scenarios (non-US/unset remains selectable for the review-flow demo). Option 3 (richer servable
  velocity/card/device signals + app-specific calibration) is the required path before real-money use.

## Required slices (temporal test, budget policy)

- Cold start (`hasHistory=0`): 823 rows / 38 frauds; E4 6.80%, caught 16/38.
- Country `US`: 105,741 rows / 2,414 frauds; E4 4.87%, caught 516/2,414.
- Country `MISSING` (where unmatched non-US/MA maps): 11,945 rows / 1,613 frauds; E4 **44.10%**, caught 1,241/1,613.
  **Demo note:** keep `US` as the default/reference country in standard checkout scenarios; use
  non-US/unset deliberately to showcase analyst review. No backend/API change; app still sends
  `billingCountry` for analyst evidence only.
- Country `OTHER`: 422 rows / 37 frauds; E4 23.22%.
- Entity-disjoint robustness: PR-AUC 0.1790; budget E4 9.17%, fraud caught 1,388/2,951 (47.0%).

## Limitations (must be read with every result)

1. **Weak temporal model:** temporal test PR-AUC ~0.17 (random CV PR-AUC ~0.40; drift/generalization gap). The budget band misses ~56% of test frauds; not production-grade.
2. **Budget band is not conformal coverage:** it trades fraud coverage (43.7%) for E4 ≤10%; requires product sign-off and monitoring.
3. **Vesta → V3 domain shift:** trained on Vesta card-not-present traffic; the app is a simulated wallet checkout with different user/purchase distributions; no app fraud labels exist for recalibration.
4. **History proxy:** training uses `card1` as the buyer-history key, but `card1` behaves like an issuer/card-range cluster (mean prior count ~1,264, max 14,932 rows); serving `senderId` usually has 0–5 prior purchases. Cold-start/low-history behaviour is a required monitoring slice.
5. **Identity coverage shift:** 76% `DeviceType` / 80% `DeviceInfo` missing in training; the app may collect them more often; `userAgentFamily` is excluded and `DeviceInfo` is normalized to OS families.
6. **Country mapping caveat:** `addr2` is a Vesta numeric code; only US→87 is mapped; unmatched non-US (e.g. MA) → missing/null. The MISSING path has very high review under the budget band; consider dropping `billing_country` from the served feature set if demo calibration is unstable.
7. **No R5:** e-commerce has no near-drain rule; E1 account status/E2 degraded handling are Risk-owned and not simulated here.
8. **No real card data/PAN:** optional card metadata is simulated; only email domain is sent, never full addresses.

## Handoff

- Model artifact: `ieee-cis-fraud-detector` v1.0.0 (joblib contains `IeeeCalibratedModel`: base pipeline + Platt calibrator, embedded config).
- Companion config: `uncertainty_config.json` (SHA-256 in MANIFEST).
- Serving path: contract request → `ml.ieee.preprocessing.contract_frame_from_request` → `build_ieee_features` → `model.predict_proba` → `prediction_set(config)`.
- Parity fixture: `parity_cases.json`; release asset `ieee-cis-fraud-detector-v1.0.0.zip`.
- PaySim `fraud-detector`, `ml-serving :8000`, `R1–R6` untouched.
