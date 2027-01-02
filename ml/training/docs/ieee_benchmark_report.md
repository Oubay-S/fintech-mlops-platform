# IEEE-CIS P4 Benchmark — V3 E-Commerce Checkout (Role 4, Part 2)

**Generated:** 2027-01-02T16:23:31.699676+00:00 · **Config:** `ml/training/configs/ieee_benchmark.yaml`

## Protocol

- Population: first 80% of the chronological timeline (fit + calibration period); final 20% temporal test untouched.
- Paired design: **5 folds × 3 seeds = 15 blocks**; same folds/seeds for every protocol/model.
- Models: lr, rf, xgb, svm, mlp. Metrics at threshold 0.5; PR-AUC primary.
- Feature sets: `v3_core` (14 inputs) and `v3_optional` (18 inputs; adds card_network, card_type, billing_region, device_info).
- PIT features are computed once globally on the chronological timeline (strictly prior timestamps); preprocessor/encoders fit on each fold's training rows only.
- Documented train-row caps (stratified, same for every protocol/fold/seed; test folds never subsampled):

| Model | Cap | Notes |
|---|---:|---|
| lr | full | LogisticRegression, class_weight=balanced |
| rf | 150,000 | 150 trees, max_features=sqrt, class_weight=balanced_subsample |
| xgb | full | 300 trees, depth 6, lr 0.08, hist |
| svm | 40,000 | LinearSVC + 3-fold sigmoid calibration |
| mlp | 60,000 | (64, 32), early stopping, max 40 epochs |

## Results — mean ± std over 15 blocks

### `v3_core`

| Model | PR-AUC | ROC-AUC | F1 | Precision | Recall | MCC | Brier | ECE | Train s | ms/row |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| lr | 0.1158 ± 0.0027 | 0.7404 ± 0.0048 | 0.1504 ± 0.0020 | 0.0855 ± 0.0011 | 0.6218 ± 0.0097 | 0.1603 ± 0.0037 | 0.1977 ± 0.0009 | 0.3809 ± 0.0014 | 1.6488 ± 0.0648 | 0.0012 ± 0.0000 |
| rf | 0.3387 ± 0.0095 | 0.8339 ± 0.0051 | 0.2522 ± 0.0123 | 0.6697 ± 0.0241 | 0.1555 ± 0.0088 | 0.3124 ± 0.0124 | 0.0293 ± 0.0002 | 0.0308 ± 0.0009 | 4.2980 ± 0.0377 | 0.0021 ± 0.0001 |
| xgb | 0.3421 ± 0.0063 | 0.8486 ± 0.0028 | 0.1811 ± 0.0061 | 0.7884 ± 0.0161 | 0.1023 ± 0.0037 | 0.2769 ± 0.0074 | 0.0278 ± 0.0001 | 0.0035 ± 0.0006 | 2.7695 ± 0.8302 | 0.0012 ± 0.0001 |
| svm | 0.1118 ± 0.0031 | 0.7371 ± 0.0051 | 0.0000 ± 0.0000 | 0.0000 ± 0.0000 | 0.0000 ± 0.0000 | -0.0012 ± 0.0008 | 0.0326 ± 0.0000 | 0.0030 ± 0.0003 | 0.3210 ± 0.0185 | 0.0013 ± 0.0000 |
| mlp | 0.0710 ± 0.0067 | 0.6277 ± 0.0096 | 0.0000 ± 0.0000 | 0.0000 ± 0.0000 | 0.0000 ± 0.0000 | 0.0000 ± 0.0000 | 0.0335 ± 0.0001 | 0.0023 ± 0.0023 | 1.0410 ± 0.0593 | 0.0016 ± 0.0000 |

### `v3_optional`

| Model | PR-AUC | ROC-AUC | F1 | Precision | Recall | MCC | Brier | ECE | Train s | ms/row |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| lr | 0.1440 ± 0.0046 | 0.7532 ± 0.0039 | 0.1507 ± 0.0016 | 0.0856 ± 0.0009 | 0.6326 ± 0.0081 | 0.1622 ± 0.0029 | 0.1923 ± 0.0010 | 0.3719 ± 0.0015 | 3.2220 ± 0.1672 | 0.0020 ± 0.0001 |
| rf | 0.3997 ± 0.0108 | 0.8598 ± 0.0046 | 0.3142 ± 0.0108 | 0.6927 ± 0.0248 | 0.2033 ± 0.0083 | 0.3645 ± 0.0114 | 0.0287 ± 0.0002 | 0.0428 ± 0.0015 | 4.2665 ± 0.0546 | 0.0028 ± 0.0001 |
| xgb | 0.3965 ± 0.0076 | 0.8687 ± 0.0029 | 0.2299 ± 0.0059 | 0.8223 ± 0.0176 | 0.1336 ± 0.0038 | 0.3240 ± 0.0071 | 0.0266 ± 0.0002 | 0.0051 ± 0.0005 | 3.1536 ± 0.6843 | 0.0018 ± 0.0001 |
| svm | 0.1364 ± 0.0050 | 0.7495 ± 0.0043 | 0.0000 ± 0.0000 | 0.0000 ± 0.0000 | 0.0000 ± 0.0000 | 0.0000 ± 0.0000 | 0.0323 ± 0.0001 | 0.0030 ± 0.0004 | 0.6458 ± 0.0662 | 0.0020 ± 0.0001 |
| mlp | 0.0734 ± 0.0426 | 0.6018 ± 0.0998 | 0.0020 ± 0.0079 | 0.0385 ± 0.1492 | 0.0010 ± 0.0040 | 0.0061 ± 0.0235 | 0.0337 ± 0.0009 | 0.0094 ± 0.0050 | 1.2589 ± 0.5446 | 0.0023 ± 0.0001 |

## V3-core vs V3-optional ablation (mean PR-AUC)

| Model | v3_core | v3_optional | Δ optional − core |
|---|---:|---:|---:|
| lr | 0.1158 | 0.1440 | +0.0282 |
| rf | 0.3387 | 0.3997 | +0.0610 |
| xgb | 0.3421 | 0.3965 | +0.0544 |
| svm | 0.1118 | 0.1364 | +0.0246 |
| mlp | 0.0710 | 0.0734 | +0.0024 |

**Best mean PR-AUC:** `v3_optional / rf` = **0.3997** (ROC-AUC 0.8598, recall 0.2033, Brier 0.0287).

## Notes and limitations

- Real IEEE-CIS fraud is harder than PaySim; PR-AUC is low and there is **no ceiling effect**. The benchmark is about paired model differences, not a high headline score.
- LR is class-weighted, so its raw probabilities/Brier/ECE are shifted; P5 will calibrate probabilities before conformal.
- MLP showed high fold/seed variance and near-random runs under the 60k cap + early stopping; SVM probabilities are compressed by class weighting/sigmoid calibration so F1@0.5 is 0. Neither is competitive here. RF/SVM/MLP train-row caps are a documented timebox; test folds are always full size and paired folds/seeds are identical across models.
- Global PIT history is computed causally before the CV split; no current/future labels are used. Cross-validation is stratified random on the first 80% timeline, so temporal drift is assessed separately in P3/P5 robustness (the final 20% temporal test is untouched).
- `card1` history proxy is an issuer/card-range cluster (not one user), and serving `senderId` has low history; see P3 slices and P5 robustness.
- No R5 near-drain rule; V3 E1–E5 is evaluated in P5.

## Reproduce

```bash
python -m ml.training.scripts.run_ieee_benchmark
python -m ml.training.scripts.run_ieee_statistics
```

Tidy results: `ml/training/results/ieee_benchmark_runs.csv`.
