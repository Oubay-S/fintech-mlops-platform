# Role 4 Reply — Role 1 P5 IEEE-CIS Conformal Decision

**From:** Role 4 (ML Training)  
**To:** Role 1 (Backend / Product) — CC: Role 5, Frontend, Role 3  
**In reply to:** `ROLE1_REPLY_P5_IEEE_CONFORMAL_DECISION.md` (2 Jan 2027)  
**Date:** 2 January 2027  
**Status:** Option 1 confirmed and frozen with all requested safeguards; `billing_country` fallback chosen (keep frozen + document).

---

## 1. Confirmations of your §5 checklist

- **Option 1 frozen:** `uncertainty_config_ieee.json` uses `method = "budget_constrained"`, `confidence_level = null`, `target_review_rate = 0.10`; thresholds unchanged:
  - E5 approve: `p ≤ 0.0790` (`approve_max_p = 1 - q_hat_fraud`)
  - E4 review: `0.0790 < p < 0.5094` (`{legit,fraud}`)
  - E3 reject: `p ≥ 0.5094` (`reject_min_p = q_hat_legit`)
  - `q_hat_legit = 0.509398`, `q_hat_fraud = 0.920999`.
- **`confidence_level = null`:** implemented in `ml/ieee/artifact_contract.py` (validation requires null for `budget_constrained`; non-budget methods still require 0.5–0.999), package config, model card and handoff. No analyst/report can read it as a 95%/99% conformal guarantee.
- **`billing_country` decision — acceptable fallback chosen:** no refit; keep the current P5 artifact frozen. Documented `country:MISSING` E4 **44.10%** vs `US` **4.87%** in model card/handoff; **US is the default/reference country in standard checkout demo scenarios**; non-US/unset remains selectable to showcase analyst review. App still sends `billingCountry` for analyst evidence only; zero API/backend changes. Option 3 (richer servable velocity/card/device features + app-specific calibration) is recorded as the production roadmap prerequisite.
- **Honest limitations confirmed in model card:** temporal test PR-AUC 0.1725; 43.7% fraud caught (1,777/4,064), 56.3% missed (2,287 auto-approved), 99.71% legit coverage, 331 legit false rejects (0.29%); explicitly a calibrated budget risk band, **not** a finite-sample Mondrian conformal guarantee.
- **Privacy:** buyers/shop see only neutral outcomes; never p, thresholds, method, prediction_set or model name. Alerts scoped by `model_family` (`PAYSIM ≤5%`, `IEEE_CIS ≤10%`).
- **Role 5 handoff:** `method`, `confidence_level=null`, `approve_max_p`, `reject_min_p` and model-info display notes are in `ROLE4_HANDOFF_ROLE5_IEEE_V3_P6.md`; `ml/ieee/artifact_contract.py` now rejects missing/unknown config keys with zero defaults.

## 2. Release/merge

Role 4 branch `feat/role4-ieee-v3` is ready to merge; release `model-ieee-v1.0.0` remains **STOPPED** until Role 5's `fetch_model` family/regex fix is merged on `main` (otherwise the PaySim K8s seed would break). After that fix is on `main`, Role 4 publishes the prepared release assets.
