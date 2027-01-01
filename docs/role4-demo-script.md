# Role 4 — 5-Minute Demo Script (ML Training, Uncertainty & Load Testing)

**Goal:** explain what the ML model does, why the numbers are honest, and how
the decision policy keeps the review queue under control.

| Time | Beat | What to show / say |
|---:|---|---|
| 0:00 | Problem & data | PaySim synthetic wallet data; app-valid `TRANSFER` + `CASH_OUT` traffic, 281,759 rows / 8,168 frauds / 2.9%. The app sends 6 fields; Serving computes 4 derived features; 10 → 14 transformed columns. |
| 0:45 | Benchmark | 5 models × 3 protocols × 5 folds × 3 seeds. Contract PR-AUC ~0.9998 (ceiling because `amount == oldbalanceOrg` is 100% fraud and covers ~98% of frauds). Rule-blind PR-AUC: XGB 0.790 / MLP 0.782. Statistical validation: Friedman p = 2.9e-12, Holm p = 0.00061. |
| 1:30 | Conformal uncertainty | Mondrian 99% class-conditional q-hats: legit 99.07% / fraud 98.96% coverage. Empty set = review; both classes = review. 17 uncovered frauds are empty-set R4 review, never auto-approved. |
| 2:15 | R5 policy validation | V2.3 near-drain ratio: `amount / sender_old_balance >= 0.95` → `BALANCE_RATIO_HIGH`. At 0.80 review is **15.57%** (3× the 5% target); at **0.95** it is **4.40%** (0.935% model + 3.464% rule), all 1,634 frauds caught, 0 missed. R5 catches zero frauds here — it is queue-shaping. |
| 3:00 | Robustness | Temporal drift (fraud 1.75% → 7.36%): review 3.70%, hard recall 0.9714, all 4,237 frauds caught. Destination-disjoint (40,353 unseen receivers): review 4.32%, hard recall 1.0, all 1,608 caught. |
| 3:30 | Handoff | `model-v1.1.0` release (V2.3 R5-aligned, latest); `fraud-detector` @production via candidate → staging → production gate; 6/6 parity cases `max |Δ| = 0.0`; 5,000-point PCA/t-SNE/UMAP JSON for `/viz`. |
| 4:00 | Load testing | Locust phases 20 → 100 → 300 → 20 RPS; fresh Idempotency-Key; ratio distribution with 2% near-drain; results in `docs/load-test-report.md` (execution pending stack access). |
| 4:30 | Limitations | Synthetic data; trivial drain rule; broken PaySim balances; no sender history; single fraud pattern; prevalence shift; full-drain UX: R3 reject documented (option 1, deferred). |

## Live commands (if a terminal is available)

```bash
# model bundle self-test (6/6 parity)
python predict_example.py            # inside the model release bundle

# regenerate conformal/R5 evidence
python -m ml.training.scripts.run_conformal --model xgb --confidence 0.99 \
  --r5-ratio 0.95 --r5-ratio-alt 0.96

# regenerate robustness
python -m ml.training.scripts.run_robustness

# full test suite
ml/.venv/bin/python -m pytest ml/ -q
```

## Links

- Benchmark: `ml/training/docs/benchmark_report.md`
- Conformal/R5: `ml/training/docs/conformal_decision_report.md`
- Robustness: `ml/training/docs/robustness_report.md`
- Model card: `ml/training/package/model_card.md`
- Serving parity: `docs/mlops-serving-team-handoff.md`
- Load tests: `docs/load-test-report.md`
