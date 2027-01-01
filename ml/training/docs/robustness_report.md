# Temporal + Destination-Disjoint Robustness — Role 4

**Model:** XGBoost, contract protocol, serving-consistent balances  
**Conformal:** Mondrian 99%; **R5:** near-drain ratio ≥ 0.95 (`BALANCE_RATIO_HIGH`)

## Splits

| Split | Train rows | Train fraud rate | Test rows | Test fraud rate | Notes |
|---|---:|---:|---:|---:|---|
| primary_random | 225,407 | 2.899% | 56,352 | 2.900% |  |
| temporal | 224,198 | 1.753% | 57,561 | 7.361% | steps 1–355 → 356–743 |
| destination_disjoint | 225,541 | 2.909% | 56,218 | 2.860% | 161,408 train / 40,353 test destinations; overlap 0 |

## Test metrics

| Split | ROC-AUC | PR-AUC | F1 | Precision | Recall | Hard recall | Rule recall | Coverage legit | Coverage fraud | Review % | Missed frauds |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| primary_random | 1.0000 | 1.0000 | 1.0000 | 1.0000 | 1.0000 | 1.0000 | 0.9810 | 99.07% | 98.96% | 4.399% | 0 |
| temporal | 1.0000 | 1.0000 | 0.9996 | 1.0000 | 0.9993 | 0.9714 | 0.9752 | 99.52% | 98.47% | 3.702% | 0 |
| destination_disjoint | 1.0000 | 1.0000 | 0.9997 | 0.9994 | 1.0000 | 1.0000 | 0.9838 | 98.97% | 98.94% | 4.322% | 0 |

## R1–R6 decision mix (R5 near-drain ratio = 0.95)

| Split | R3 rejected | R4 model-uncertain | R5 near-drain | R6 approved | Review | Model-driven | Rule-driven | Frauds caught / missed | Legit in R3 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| primary_random | 2.869% | 0.935% | 3.464% | 92.731% | **4.399%** | 0.935% | 3.464% | 1634/1634 (missed 0) | 0 |
| temporal | 7.248% | 0.554% | 3.148% | 89.050% | **3.702%** | 0.554% | 3.148% | 4237/4237 (missed 0) | 0 |
| destination_disjoint | 2.830% | 1.033% | 3.289% | 92.847% | **4.322%** | 1.033% | 3.289% | 1608/1608 (missed 0) | 0 |

## Notes

- **Temporal** is the drift check: later PaySim steps have a much higher fraud rate and lower volume.
- **Destination-disjoint** is the generalization check: the test receivers are unseen; sender-disjoint
  is trivial on PaySim (99.85% of senders appear once).
- The app-valid filter (`amount <= sender_old_balance`) is a biased serving proxy; the primary
  random split is in `conformal_decision_report.md`.
- The app-valid hard subset is small (~31 frauds per test); treat hard-recall differences as noisy.
- R5 is the V2.3 near-drain rule; the review rate can move under drift even if the model is stable.
