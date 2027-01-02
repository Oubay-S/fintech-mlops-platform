# IEEE-CIS P5 Robustness Report — Temporal + Entity-Disjoint

**Generated:** 2027-01-02T16:47:05.225889+00:00 · **Champion:** `v3_optional` / XGBoost · **Role 4, Part 2**

## 1. Protocols

- **Temporal:** chronological 60% fit / 20% calibration / 20% test (same as P5 conformal); calibration split further chronologically split 25/10/65 for probability-fit/eval/conformal.
- **Entity-disjoint:** global causal PIT features, then 60/20/20 split by `card1` groups; no card1 overlap across fit/calibration/test. Calibration rows split chronologically 25/10/65.
- Both use the same XGBoost config and calibration selection (Brier then ECE); standard Mondrian reference at 0.95/0.99 plus budget-constrained risk band (E4 ≤10%, E3 ≤0.5%, no R5).

### Split sizes

| Split | Fit rows | Cal rows | Test rows | Fit fraud | Cal fraud | Test fraud |
|---|---:|---:|---:|---:|---:|---:|
| temporal | 354,324 | 118,108 | 118,108 | 3.38% | 3.90% | 3.44% |
| entity_disjoint | 345,365 | 142,624 | 102,551 | 3.71% | 3.45% | 2.88% |

Entity-disjoint groups: **13,553** unique `card1`; fit/cal/test groups 8,131/2,711/2,711; overlap **0 / 0 / 0**.

## 2. Base test performance

| Split | Calibrator | ROC-AUC | PR-AUC | F1@0.5 | Precision | Recall | MCC | Brier | ECE |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| temporal | platt | 0.7891 | 0.1725 | 0.0952 | 0.3817 | 0.0544 | 0.1337 | 0.0311 | 0.0046 |
| entity_disjoint | identity | 0.7913 | 0.1790 | 0.0706 | 0.5022 | 0.0380 | 0.1322 | 0.0258 | 0.0041 |

## 3. Decision-level metrics — standard conformal reference vs budget risk band

| Split | Policy | E3 reject | E4 review | E5 approve | Fraud caught | Fraud missed | Legit E3 rejected | Coverage legit | Coverage fraud |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| temporal | conformal 0.95 | 5.64% | 66.70% | 27.65% | 3,849/4,064 | 215 | 5,299 | 95.35% | 94.71% |
| temporal | conformal 0.99 | 1.38% | 88.94% | 9.68% | 4,024/4,064 | 40 | 1,100 | 99.04% | 99.02% |
| temporal | budget risk band | 0.46% | 8.90% | 90.64% | 1,777/4,064 | 2,287 | 331 | 99.71% | 43.73% |
| entity_disjoint | conformal 0.95 | 5.62% | 72.70% | 21.69% | 2,813/2,951 | 138 | 4,662 | 95.32% | 95.32% |
| entity_disjoint | conformal 0.99 | 0.94% | 93.52% | 5.54% | 2,925/2,951 | 26 | 629 | 99.37% | 99.12% |
| entity_disjoint | budget risk band | 0.26% | 9.17% | 90.56% | 1,388/2,951 | 1,563 | 132 | 99.87% | 47.03% |

## 4. Budget risk-band slices (test) — cold-start/history and country

### `temporal`

| Slice | Rows | Frauds | Fraud rate | E3 reject | E4 review | E5 approve | Fraud caught | Missed fraud | Legit false reject | Coverage fraud |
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

### `entity_disjoint`

| Slice | Rows | Frauds | Fraud rate | E3 reject | E4 review | E5 approve | Fraud caught | Missed fraud | Legit false reject | Coverage fraud |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| history:cold_start | 2,711 | 75 | 2.77% | 0.11% | 6.12% | 93.77% | 35/75 | 40 | 0 | 46.67% |
| history:1_prior | 2,007 | 52 | 2.59% | 0.30% | 6.58% | 93.12% | 26/52 | 26 | 2 | 50.00% |
| history:2_5 | 5,585 | 126 | 2.26% | 0.34% | 5.44% | 94.22% | 53/126 | 73 | 9 | 42.06% |
| history:6_20 | 10,529 | 278 | 2.64% | 0.26% | 5.81% | 93.93% | 124/278 | 154 | 10 | 44.60% |
| history:21_plus | 81,719 | 2,420 | 2.96% | 0.26% | 10.03% | 89.71% | 1,150/2,420 | 1,270 | 111 | 47.52% |
| country:US | 90,116 | 1,877 | 2.08% | 0.15% | 3.50% | 96.35% | 519/1,877 | 1,358 | 54 | 27.65% |
| country:MISSING | 11,709 | 1,014 | 8.66% | 1.03% | 51.68% | 47.29% | 825/1,014 | 189 | 69 | 81.36% |
| country:OTHER | 726 | 60 | 8.26% | 2.20% | 27.82% | 69.97% | 44/60 | 16 | 9 | 73.33% |
| country:non_us_or_missing | 12,435 | 1,074 | 8.64% | 1.10% | 50.29% | 48.61% | 869/1,074 | 205 | 78 | 80.91% |

## 5. Observations and limitations

- **Temporal** is the realistic drift check (fraud rate differs across periods); **entity-disjoint** measures generalization to unseen card1 clusters (no card overlap).
- Model strength remains the dominant limitation: temporal test PR-AUC ~0.17; standard conformal at high confidence yields huge E4 review rates; the budget risk band keeps E4 ≤10% but misses a large share of frauds (documented in P5 conformal report).
- `card1` is an issuer/card-range cluster, not a single buyer; serving `senderId` has low history. Cold-start/history slices are reported above and must be re-checked in model monitoring.
- Non-US/MISSING country path (e.g. MA) has elevated review/reject under the current feature; if demo calibration is unstable, drop `billing_country` from the served feature set (API unchanged) and document.
- No R5 rule; V3 E1–E5 only. PaySim R1–R6 untouched.

## 6. Artifacts

- Metrics: `ml/training/results/ieee_robustness_metrics.json`.
- Reproduce: `python -m ml.training.scripts.run_ieee_robustness`.
