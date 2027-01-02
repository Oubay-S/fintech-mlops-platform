## 🤖 ML Training, Conformal Decision Policy & Load Testing (Role 4)

**Dataset / population:** PaySim synthetic data, evaluated on the app-valid
`TRANSFER` + `CASH_OUT` traffic the application can produce (`amount > 0`,
`amount <= sender_old_balance`; 281,759 rows / 8,168 frauds / 2.899%). The app
computes both post-transfer balances; raw-PaySim results are reported only as a
sensitivity.

**Model:** XGBoost, contract protocol, **10 input features → 14 transformed
features** (all five PaySim types accepted; app sends `TRANSFER`/`CASH_OUT`),
Mondrian 99% split-conformal calibration.

### Benchmark (5 models × 3 protocols × 5 folds × 3 seeds)

| Protocol | Best PR-AUC | Notes |
|---|---:|---|
| contract (served) | 0.9998 (LR/RF/SVM/XGB) | near-ceiling; drain rule dominates |
| restricted | 0.9600 (MLP), XGB 0.9457 | without new-balance/equality features |
| rule-blind | 0.7904 (XGB), MLP 0.7821 | serving-consistent hard recall differentiates models |

Paired Friedman/Wilcoxon-Holm validation: min Friedman p = **2.9×10⁻¹²**, min
Holm p = **0.00061** (restricted and rule-blind protocols). Full tables:
`ml/training/docs/benchmark_report.md` and `statistical_validation.md`.

### Conformal + R5 near-drain decision policy (V2.3)

V2.3 R5 is **rule-driven**: a confident-legit prediction with
`amount / sender_old_balance >= 0.95` goes to review with reason
`BALANCE_RATIO_HIGH`. The threshold was validated on the app-valid test split:

| R5 ratio | Total review | MODEL_UNCERTAIN | BALANCE_RATIO_HIGH | Missed frauds |
|---:|---:|---:|---:|---:|
| 0.80 (previous default) | 15.574% | 0.935% | 14.638% | 0 |
| 0.94 | 5.128% | 0.935% | 4.193% | 0 |
| **0.95 (validated)** | **4.399%** | **0.935%** | **3.464%** | **0** |
| 0.96 | 3.700% | 0.935% | 2.765% | 0 |

Coverage: legit **99.07%**, fraud **98.96%**; all 1,634 test frauds were caught
(0 missed, 0 legitimate rejected in R3). Ratio 0.95 keeps the queue under the
5% target; 0.80 is 3× the budget and catches zero extra frauds.
Report: `ml/training/docs/conformal_decision_report.md`.

### Robustness (R5 ratio 0.95)

- Temporal holdout (steps 1–355 → 356–743; fraud 1.753% → 7.361%): PR-AUC
  1.0000, hard recall 0.9714, coverage fraud 98.47%, review **3.702%**, all
  4,237 frauds caught.
- Destination-disjoint (40,353 unseen receivers): PR-AUC 1.0000, hard recall
  1.0000, coverage fraud 98.94%, review **4.322%**, all 1,608 frauds caught.

### Handoff artifacts

- Model card / package: `ml/training/package/` (`model_card.md`,
  `uncertainty_config.json`, `parity_cases.json`, `metrics_summary.json`).
- Feature contract: `ml/training/docs/feature_list_v1.md` (v1.2, frozen; V2.3
  companion).
- Public model releases: **`model-v1.0.0`** and **`model-v1.1.0`** (V2.3 R5
  metrics/config; latest) — see
  `https://github.com/Oubay-S/fintech-mlops-platform/releases/tag/model-v1.1.0`.
- Serving parity: 6/6 golden cases, `max |Δ| = 0.0`; serving docs:
  `docs/mlops-serving-team-handoff.md`.
- Visualisations: `ml/visualization/data/{pca,tsne,umap}.json` (5,000 points).

### Limitations (must be read with every result)

1. **Trivial PaySim rule:** `amount == oldbalanceOrg` is 100% fraud and covers
   ~98% of frauds; the headline score reflects the simulator, not model skill.
2. **Broken PaySim balances:** the accounting identity holds on only ~20% of
   rows; the app computes consistent balances, so original-balance scores are
   optimistic.
3. **No sender history:** 99.85% of originators appear once; velocity features
   are impossible.
4. **Single fraud pattern:** account-drain takeover in two transaction types.
5. **Temporal drift:** the late-period fraud rate is ~7.36%; the temporal
   holdout is the realistic drift check.
6. **Prevalence shift:** app-valid traffic has a ~2.9% fraud rate, not the
   0.129% all-types / 0.297% in-scope rate.
7. **Full-drain UX (decided):** keep R3 reject for a whole-balance drain and
   document the limitation; near-drain R5 covers 95–99% at ratio 0.95. The
   legitimate-user UX is deferred to a future product iteration.
8. **Synthetic data only:** not validated on real money, real users, or unseen
   real-world mule behaviour.

### Load testing (Locust)

`ml/load-tests/locustfile.py` implements **Normal 20 RPS → High 100 RPS →
Overload 300 RPS → Recovery 20 RPS** against the public API, with fresh
`Idempotency-Key` per logical request and a V2.3 amount-ratio distribution
(including 2% near-drain). First run completed on local Docker Compose:
23,949 requests, 0 server 5xx, but ML Serving's single worker saturated at
High/Overload and **83.5%** of transfers fell back to `SERVICE_DEGRADED`; the
report identifies sizing and scenario fixes (now committed) and recommends a
Kubernetes/gateway re-run. See `docs/load-test-report.md`.
