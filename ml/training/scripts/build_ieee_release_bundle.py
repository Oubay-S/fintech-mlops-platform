"""Build and verify the self-contained IEEE-CIS v1.0.0 release bundle (P6).

Creates:
    dist/ieee-cis-fraud-detector-v1.0.0/
        model/final_ieee_contract_model.joblib
        uncertainty_config.json, metrics_summary.json, model_card.md,
        parity_cases.json, feature_list_v1_ieee.md, MANIFEST.json,
        statistical_validation.json, conformal_metrics.json, robustness_metrics.json
        ml/__init__.py, ml/ieee/*.py
        predict_example.py, requirements-inference.txt, README.md, SHA256SUMS
    dist/ieee-cis-fraud-detector-v1.0.0.zip
    dist/ieee-cis-fraud-detector-v1.0.0.zip.sha256
    dist/RELEASE_NOTES_ieee_v1.0.0.md

Run from the repository root:

    python -m ml.training.scripts.build_ieee_release_bundle
"""
from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import zipfile
from pathlib import Path

from ml.ieee.paths import ML_DIR, REPO_ROOT

PACKAGE_DIR = ML_DIR / "training" / "package_ieee"
MODEL_PATH = ML_DIR / "data" / "processed" / "ieee" / "final_ieee_contract_model.joblib"
STATS_PATH = ML_DIR / "training" / "results" / "ieee_statistical_validation.json"
CONFORMAL_PATH = ML_DIR / "training" / "results" / "ieee_conformal_metrics.json"
ROBUSTNESS_PATH = ML_DIR / "training" / "results" / "ieee_robustness_metrics.json"
DEFAULT_DIST = REPO_ROOT / "dist"
BUNDLE_NAME = "ieee-cis-fraud-detector-v1.0.0"

PACKAGE_FILES = [
    "uncertainty_config.json",
    "metrics_summary.json",
    "model_card.md",
    "parity_cases.json",
    "feature_list_v1_ieee.md",
    "MANIFEST.json",
]
IEEE_CODE_FILES = [
    "__init__.py",
    "paths.py",
    "schema.py",
    "data.py",
    "preprocessing.py",
    "artifact_contract.py",
    "calibration.py",
    "evaluation.py",
]


def _sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dist", default=str(DEFAULT_DIST))
    args = parser.parse_args()
    dist = Path(args.dist)
    bundle = dist / BUNDLE_NAME
    if bundle.exists():
        shutil.rmtree(bundle)
    (bundle / "model").mkdir(parents=True)
    (bundle / "ml" / "ieee").mkdir(parents=True)

    shutil.copy2(MODEL_PATH, bundle / "model" / "final_ieee_contract_model.joblib")
    for name in PACKAGE_FILES:
        shutil.copy2(PACKAGE_DIR / name, bundle / name)
    shutil.copy2(STATS_PATH, bundle / "statistical_validation.json")
    shutil.copy2(CONFORMAL_PATH, bundle / "conformal_metrics.json")
    shutil.copy2(ROBUSTNESS_PATH, bundle / "robustness_metrics.json")
    shutil.copy2(ML_DIR / "__init__.py", bundle / "ml" / "__init__.py")
    for name in IEEE_CODE_FILES:
        shutil.copy2(ML_DIR / "ieee" / name, bundle / "ml" / "ieee" / name)

    (bundle / "requirements-inference.txt").write_text(
        "numpy==1.26.4\n"
        "pandas==2.2.3\n"
        "scipy==1.14.1\n"
        "scikit-learn==1.6.1\n"
        "xgboost==2.1.4\n"
        "joblib==1.4.2\n",
        encoding="utf-8",
    )
    (bundle / "predict_example.py").write_text(
        '''"""Load the bundled IEEE-CIS model and verify all parity cases."""
from __future__ import annotations

import json
import sys
from pathlib import Path

import joblib

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))

from ml.ieee.artifact_contract import IeeeUncertaintyConfig, prediction_set
from ml.ieee.preprocessing import build_ieee_features, contract_frame_from_request


def main() -> None:
    artifact = joblib.load(ROOT / "model" / "final_ieee_contract_model.joblib")
    model = artifact["model"]
    config = IeeeUncertaintyConfig.from_dict(artifact["config"])
    payload = json.loads((ROOT / "parity_cases.json").read_text(encoding="utf-8"))
    failures = 0
    for case in payload["cases"]:
        features = contract_frame_from_request(case["request"]["features"])
        engineered = build_ieee_features(features)
        p = float(model.predict_proba(engineered)[:, 1][0])
        labels = prediction_set(p, config)
        expected = case["expected"]
        ok = (
            abs(p - expected["fraud_probability"]) <= 1e-6
            and labels == expected["prediction_set"]
        )
        failures += 0 if ok else 1
        print(f"{'OK ' if ok else 'BAD'} {case['name']}: p={p:.6f} set={labels}")
    if failures:
        raise SystemExit(f"{failures} parity case(s) failed")
    print(f"All {len(payload['cases'])} parity cases passed.")


if __name__ == "__main__":
    main()
''',
        encoding="utf-8",
    )

    readme = """# ieee-cis-fraud-detector — V3 E-Commerce Checkout Model Bundle v1.0.0

Public, self-contained model artifact for the FinTech Risk Platform (Role 4, Part 2).
Trained on the **IEEE-CIS Fraud Detection** labeled train set (Vesta card-not-present
data); it is a V3 checkout proxy, **not validated on real money, real users, or
real chargeback labels**.

## Contents

| File | Purpose |
|---|---|
| `model/final_ieee_contract_model.joblib` | `IeeeCalibratedModel` (fitted sklearn Pipeline + Platt calibrator) + embedded config |
| `uncertainty_config.json` | `budget_constrained` thresholds (`q_hat_legit`, `q_hat_fraud`), feature contract, metrics |
| `model_card.md` | Intended use, metrics, decision rule, limitations |
| `metrics_summary.json` | Machine-readable metrics/config/splits |
| `parity_cases.json` | 8 expected request/response cases |
| `statistical_validation.json` | P4 Friedman/Wilcoxon-Holm findings |
| `conformal_metrics.json` | P5 calibration/sweep/E1–E5 evidence |
| `robustness_metrics.json` | P5 temporal + entity-disjoint evidence |
| `feature_list_v1_ieee.md` | Frozen feature contract v1.0 |
| `ml/ieee/` | Shared preprocessing/calibration/artifact contract code |
| `predict_example.py` | Load bundle and verify all parity cases |
| `requirements-inference.txt` | Minimal inference pins |
| `SHA256SUMS` | File checksums |

## Quick start

Python **3.11** is required (scikit-learn 1.6.1, XGBoost 2.1.4).

```bash
python3.11 -m venv .venv && source .venv/bin/activate
pip install -r requirements-inference.txt
python predict_example.py
```

## Policy and metrics (temporal test, 118,108 rows / 4,064 frauds)

- Champion `v3_optional` / XGBoost + Platt calibration; ROC-AUC 0.7891, PR-AUC 0.1725,
  Brier 0.0311, ECE 0.0046.
- V3 E1–E5 only (no R5): E3 `{fraud}` reject, E4 ambiguous review, E5 `{legit}` approve.
- **Interim budget-constrained risk band** (`method=budget_constrained`): t_low = 0.0790,
  t_high = 0.5094; test E3 0.46%, E4 8.90%, E5 90.64%; frauds caught 1,777/4,064 (43.7%),
  missed 2,287 (56.3%); legit false rejects 331 (0.29%).
- **Important limitation:** this is not a standard high-confidence conformal coverage guarantee.
  Standard Mondrian at 0.99 gives 88.94% E4 review; at 0.70 it rejects 27,830 legit rows.
  The budget band was adopted after Backend/Product did not respond to the P5 decision
  request; product sign-off and better servable features/model are required before
  real deployment. See `model_card.md` for the full limitation list.

## Provenance

- Repository: `Oubay-S/fintech-mlops-platform`, branch `feat/role4-ieee-v3`
- Feature contract: `IEEE_FEATURE_CONTRACT_V1.md` v1.0 / `feature_list_v1_ieee.md`
- Dataset: IEEE-CIS Fraud Detection labeled train (590,540 rows; 20,663 frauds)
- Model SHA-256 and file checksums: `SHA256SUMS` / `MANIFEST.json`
- No real card data/PAN; only email domain is sent, never full addresses.
"""
    (bundle / "README.md").write_text(readme, encoding="utf-8")

    release_notes = """# ieee-cis-fraud-detector — V3 E-Commerce Checkout Model v1.0.0

First public model bundle for the V3 `ECOM_PAYMENT` e-commerce checkout flow
(separate from PaySim `fraud-detector`).

## Highlights

- **Family:** `IEEE_CIS` · **Model:** `ieee-cis-fraud-detector` v1.0.0
- **Algorithm:** XGBoost (`v3_optional`, 18 model inputs) + Platt probability calibration
- **Trained on:** IEEE-CIS Fraud Detection labeled train set (plain chronological
  60/20/20 fit/calibration/test; 590,540 rows / 20,663 frauds)
- **Temporal test:** ROC-AUC **0.7891**, PR-AUC **0.1725**, Brier 0.0311, ECE 0.0046
- **Uncertainty/policy:** `budget_constrained` risk band (not standard high-confidence
  conformal): t_low=0.0790, t_high=0.5094; test E3 reject 0.46%, E4 review 8.90%,
  E5 approve 90.64%; frauds caught 43.7%, missed 56.3%
- **V3 policy:** E3 `{fraud}` reject, E4 ambiguous review, E5 `{legit}` approve;
  **no R5 near-drain rule**. PaySim R1–R6 untouched.
- **Parity:** 8/8 golden cases verified locally (`predict_example.py`).

## Why the budget-constrained method

Standard Mondrian conformal on this temporal model cannot meet the approved E4 ≤10%
budget safely: 0.99 confidence → 88.94% E4 review and 1,100 legitimate rejects;
0.70 confidence → 5.16% review but 27,830 legitimate rejects. The P5 decision document
was sent to Backend/Product; with no response, Role 4 adopted the recommended interim
option 1 (budget-constrained risk band) for this demo/prototype package with explicit
limitations in the model card. Before real deployment: improve servable features/model
and obtain product sign-off / monitor drift. See `model_card.md`.

## Contents

`model/final_ieee_contract_model.joblib`, `uncertainty_config.json`, `metrics_summary.json`,
`model_card.md`, `parity_cases.json`, `feature_list_v1_ieee.md`, `statistical_validation.json`,
`conformal_metrics.json`, `robustness_metrics.json`, `ml/ieee/`, `predict_example.py`,
`requirements-inference.txt`, `README.md`, `MANIFEST.json`, `SHA256SUMS`.

## Quick start

```bash
unzip ieee-cis-fraud-detector-v1.0.0.zip
cd ieee-cis-fraud-detector-v1.0.0
python3.11 -m venv .venv && source .venv/bin/activate
pip install -r requirements-inference.txt
python predict_example.py
```

Expected: all 8 parity cases pass.

## Provenance

- Repository: `Oubay-S/fintech-mlops-platform`, branch `feat/role4-ieee-v3`
- Feature contract: v1.0 (`IEEE_FEATURE_CONTRACT_V1.md`)
- Dataset: IEEE-CIS Fraud Detection (Vesta), labeled train only
- Model SHA-256: see `MANIFEST.json` / `SHA256SUMS`
"""
    (dist / "RELEASE_NOTES_ieee_v1.0.0.md").write_text(release_notes, encoding="utf-8")

    # SHA256SUMS for all bundle files except itself.
    lines = []
    for path in sorted(bundle.rglob("*")):
        if path.is_file() and path.name != "SHA256SUMS":
            lines.append(f"{_sha256(path)}  {path.relative_to(bundle).as_posix()}")
    (bundle / "SHA256SUMS").write_text("\n".join(lines) + "\n", encoding="utf-8")

    zip_path = dist / f"{BUNDLE_NAME}.zip"
    if zip_path.exists():
        zip_path.unlink()
    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for path in sorted(bundle.rglob("*")):
            if path.is_file():
                zf.write(path, arcname=f"{BUNDLE_NAME}/{path.relative_to(bundle).as_posix()}")
    (dist / f"{BUNDLE_NAME}.zip.sha256").write_text(
        f"{_sha256(zip_path)}  {zip_path.name}\n", encoding="utf-8"
    )
    print(json.dumps({
        "bundle": str(bundle),
        "zip": str(zip_path),
        "zip_size_bytes": zip_path.stat().st_size,
        "zip_sha256": _sha256(zip_path),
        "model_sha256": _sha256(bundle / "model" / "final_ieee_contract_model.joblib"),
        "release_notes": str(dist / "RELEASE_NOTES_ieee_v1.0.0.md"),
    }, indent=2))


if __name__ == "__main__":
    main()
