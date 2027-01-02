# Role 4 → Backend/Product — P5 IEEE-CIS Conformal Operating-Point Decision

**From:** Role 4 (ML Training) · **To:** Role 1 (Backend) + Product — CC: Role 5, Frontend  
**Date:** 2 January 2027  
**Status:** Decision needed before finalizing the IEEE model package/config (`uncertainty_config_ieee.json`).

---

## 1. What we found

P5 fit the champion **`v3_optional` / XGBoost** on the chronological fit split, calibrated probabilities with Platt, and evaluated **V3 E1–E5** (no R5) on the untouched final 20% temporal test (118,108 rows / 4,064 frauds, 3.44%).

**Standard Mondrian split conformal cannot satisfy the approved E4 ≤10% review budget safely on this model/feature set:**

| Standard confidence | E3 reject | E4 review | E5 approve | Frauds caught | Frauds missed | Legit rejected (E3) |
|---:|---:|---:|---:|---:|---:|---:|
| 0.70 | 25.89% | 5.16% | 68.95% | 2,936/4,064 | 1,128 | 27,830 |
| 0.90 | 10.86% | 49.04% | 40.10% | 3,660/4,064 | 404 | 10,929 |
| 0.95 | 5.64% | 66.70% | 27.65% | 3,849/4,064 | 215 | 5,299 |
| **0.99** | **1.38%** | **88.94%** | **9.68%** | **4,024/4,064** | **40** | **1,100** |

High confidence gives good fraud coverage but sends **67–89% of all checkouts to review** (and still falsely rejects 1,100 legit rows at 99%). Lowering confidence to 0.70 meets review volume but **falsely rejects 27,830 legit rows** and auto-approves 1,128 frauds.

This is a model-strength limitation on the V3 servable feature set (temporal test PR-AUC ~0.17, not a tuning artifact). It is not caused by R5 or PaySim; no R5 is used.

## 2. Interim operating point we computed (needs your decision)

A **budget-constrained calibrated risk band** (`method = budget_constrained`, not a standard high-confidence conformal coverage guarantee) calibrated on the held-out conformal split:

- E5 approve if `p ≤ 0.0790`; E4 review if `0.0790 < p < 0.5094` (`{legit,fraud}`); E3 reject if `p ≥ 0.5094` (`{fraud}`).
- On the temporal test:

| Metric | Value |
|---|---:|
| E3 reject | **0.46%** (211 frauds; 331 legit false rejects ≈ 0.29% legit) |
| E4 review | **8.90%** (≤10% target) |
| E5 approve | 90.64% |
| Frauds caught (E3+E4) | **1,777 / 4,064 (43.7%)** |
| Frauds missed (E5 auto-approved) | **2,287 (56.3%)** |
| Coverage legit / fraud | 99.71% / 43.73% |

Slices under this band: cold start (`history:cold_start`) E4 6.80%, caught 16/38; `country:MISSING` (where unmatched non-US/`MA` maps) E4 **44.10%** vs `US` 4.87% — may justify dropping `billing_country` from the served feature set (API unchanged).

Entity-disjoint robustness is consistent (PR-AUC 0.1790, budget E4 9.17%, caught 1,388/2,951 = 47.0%).

## 3. Options for Backend/Product

1. **Accept the budget-constrained risk band** (E4 8.90%, E3 0.46%) and document the 56.3% missed-fraud / low fraud-coverage trade-off; unblocks P6 package/config.
2. **Raise the E4 review budget** and use a higher-coverage conformal operating point (e.g., 0.90/0.95 confidence → 49%/67% review), accepting queue load for lower missed fraud.
3. **Improve the model/features before real deployment** (more servable history/card/app-specific calibration data); keep V3 stub mode for the demo and ship the current package only as a documented prototype.

Role 4 recommendation for the course demo: **option 1 with explicit limitations** (or option 3 for production), because 60–90% review is not operable and 0.70-level false rejects are unacceptable. No further ML retraining is planned before the 10 Jan deadline unless requested.

**References:** `ml/training/docs/ieee_conformal_decision_report.md` · `ml/training/docs/ieee_robustness_report.md` · `ml/training/docs/uncertainty_config_ieee.json` (draft) · `ml/training/results/ieee_conformal_metrics.json`.

---

## 4. Resolution (Role 4, 2 January 2027)

Backend/Product did not respond to this decision request. Per user instruction to continue independently and use Role 4's recommendation, **Role 4 adopted option 1** for the P6 demo/prototype package: `method = budget_constrained`, `t_low = 0.0790`, `t_high = 0.5094`, documented with explicit limitations (missed fraud 56.3% / fraud coverage 43.7% on temporal test; not a standard conformal coverage guarantee). Option 3 (improve servable features/model and obtain app-specific calibration) remains the recommendation before real deployment. This resolution is recorded in the model card, package config, README, checklist and project context log.

