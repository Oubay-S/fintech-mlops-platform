# Conformal + Decision-Level Evaluation — Role 4

**Model:** XGBClassifier (contract protocol, serving-consistent balances)  
**Confidence:** 99% (Mondrian, class-conditional)  
**Parent population:** app-valid `TRANSFER` + `CASH_OUT`  
**R5:** near-drain ratio ≥ **0.95** (alternative 0.96); reason `BALANCE_RATIO_HIGH`

## Data

| Split | Rows | Frauds | Fraud rate |
|---|---:|---:|---:|
| Fit | 180,325 | 5,227 | 2.899% |
| Calibration | 45,082 | 1,307 | 2.899% |
| Test | 56,352 | 1,634 | 2.900% |

The app computes both new balances, so fit/calibration/test use `new = old ± amount`;
the raw PaySim view is reported as a sensitivity.

## Conformal thresholds

- q̂_fraud = **0.000105**
- q̂_legit = **0.000045**

## Test coverage and set size

| Metric | Value |
|---|---:|
| Coverage — legit | 99.07% |
| Coverage — fraud | 98.96% |
| Average set size | 0.991 |
| Empty / singleton / both | 527 / 55,825 / 0 |

## Model metrics (test, 0.5 threshold)

| Metric | Value |
|---|---:|
| ROC-AUC | 1.0000 |
| PR-AUC | 1.0000 |
| F1 | 1.0000 |
| Precision | 1.0000 |
| Recall | 1.0000 |
| MCC | 1.0000 |
| Brier | 0.000000 |
| Hard-subset rows / frauds | 54,749 / 31 |
| Hard-subset recall | 1.0000 |
| Rule baseline recall | 0.9810 |
| Inference p95 | 8.056 ms |

**Read this as the PaySim ceiling:** the model is the drain rule plus the hard subset;
the decision mix below is the meaningful result.

## Decision mix — R1–R6

| R5 ratio | R3 rejected | R4 model-uncertain | R5 near-drain | R6 approved | Review | Model-driven | Rule-driven | Frauds caught / missed | Legit in R3 |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 0.95 | 2.869% | 0.935% | 3.464% | 92.731% | **4.399%** | 0.935% | 3.464% | 1634/1634 (missed 0) | 0 |
| 0.96 | 2.869% | 0.935% | 2.765% | 93.431% | **3.700%** | 0.935% | 2.765% | 1634/1634 (missed 0) | 0 |

R5 is **rule-driven**: every transfer is scored first; a confident-legit result with
`amount / sender_old_balance >= review_balance_ratio` goes to review (`BALANCE_RATIO_HIGH`).
R4 is **model-driven** (`MODEL_UNCERTAIN`).
R2 (`SERVICE_DEGRADED`) and R1b (`TYPE_NOT_SCORED`) are not simulated; the app only
creates TRANSFER/CASH_OUT and the ML service is assumed available.

**R5 validation:** ratio **0.95** → **4.399%** total review (0.935% model + 3.464% rule),
all 1,634 frauds caught, 0 legitimate rejected. ratio 0.96 → **3.700%** total review
(0.935% + 2.765%), same frauds.

| R5 ratio | Review % | Model-driven % | Near-drain % | Missed frauds |
|---:|---:|---:|---:|---:|
| 0.80 | 15.574% | 0.935% | 14.638% | 0 |
| 0.90 | 8.076% | 0.935% | 7.141% | 0 |
| 0.94 | 5.128% | 0.935% | 4.193% | 0 |
| 0.95 | 4.399% | 0.935% | 3.464% | 0 |
| 0.96 | 3.700% | 0.935% | 2.765% | 0 |
| 0.99 | 1.570% | 0.935% | 0.635% | 0 |

The previous default 0.80 sends too many confident-legit rows to review; 0.95 keeps the
total review rate under the 5% target. R5 catches zero frauds in this test split.

**Coverage note:** 17/1,634 frauds fall outside the prediction set (coverage 98.96%,
close to the 99% target); all uncovered frauds are empty-set R4 review, so no fraud is auto-approved.
If strict coverage is required, raise the confidence or enlarge the calibration set.

## Raw-PaySim sensitivity (same model/q-hats)

| View | Coverage legit | Coverage fraud | R4 % | R5 % | Review % |
|---|---:|---:|---:|---:|---:|
| Serving-consistent | 99.07% | 98.96% | 0.935% | 3.464% | 4.399% |
| Raw PaySim | 99.08% | 98.10% | 0.946% | 3.464% | 4.410% |

**Full-drain note:** a legitimate whole-balance transfer is flagged `{fraud}` and rejected by R3.
V2.3 uses this as the demo `REJECTED` case; near-drain R5 covers 95–99% of balance at ratio 0.95.
The legitimate-user UX remains open.

**Artifact:** `ml/training/docs/uncertainty_config.json`; model `ml/data/processed/final_contract_model.joblib` (git-ignored).