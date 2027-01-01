# Team Docs Drift Report — Historical, Resolved by V2.3

**Original date:** 1 November 2026 · **Status:** **Closed** after V2.3 and
`docs/conventions.md` alignment (November 2026).

The original report compared V2.2, the rewritten conventions, the OpenAPI, and
the Role 5 branch. The items below are now resolved or superseded:

| Original issue | Resolution |
|---|---|
| `docs/conventions.md` §4 flat `transaction_id` contract | Conventions §4 now matches V2.3 §17 / OpenAPI: nested `schema_version`, `request_id`, `features{}`; response echoes `request_id` with nested `uncertainty`/`model`/`explanations`/`inference_ms`. |
| 11 vs 14 features | Role 5 reverted to the canonical five-category 14-feature signature; tests pass. |
| Amount serialization string vs number | V2.3 §11.1 resolved to JSON numbers (2 decimals) with BigDecimal in Java. |
| `request_id` missing/renamed | V2.3 §17.2 echoes `request_id`; conventions/OpenAPI aligned. |
| Model name `fraud-xgb` | V2.3 uses `fraud-detector` everywhere. |
| `CASH_OUT` / type set | Both core MUST; API accepts all five; app sends TRANSFER + CASH_OUT. |
| Scale / R5 | 1,000,000 / 10,000,000 / near-drain ratio **0.95** (validated; see `conformal_decision_report.md`). |
| Reason labels / alert | `fintech_decisions_total{reason}` with `MODEL_UNCERTAIN` / `BALANCE_RATIO_HIGH`; alert on `MODEL_UNCERTAIN` only. |
| MLflow ownership | Role 3 hosts server; Role 5 registers/loads; Role 4 supplies artifact; `@candidate` → gate → `@production`. |
| Viz point count | 5,000 points per method delivered; serving caps at 2,000. |
| Feature-list date | Feature contract v1.2 frozen 29 Oct; team freeze 20 Dec; V2.3 dates updated. |
| Full-drain product policy | Still open (legitimate full-balance UX); demo uses R3 reject. |

**Current source of truth:** `APPLICATION_CONCEPTION_PLAN V2.3.md`,
`docs/conventions.md`, `docs/mlflow-artifact-contract.md`,
`ml/training/docs/conformal_decision_report.md`, and
`ml/training/docs/team_decisions_role4.md`.
