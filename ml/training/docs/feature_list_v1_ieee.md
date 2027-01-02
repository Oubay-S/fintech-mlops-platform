# Feature Contract v1.0 — IEEE-CIS E-Com Checkout (`ECOM_PAYMENT`)

**Owner:** ML Training (Role 4) · **Status:** **v1.0 approved by Backend (2 Jan 2027)**; Role 5 serving-schema acknowledgement pending · **Date:** 2 January 2027
**Authority:** Application boundary is `APPLICATION_UPGRADE_PLAN_V3.md` §10; ML/data design is owned by Role 4.
**Supersedes for V3:** `archive/FEATURE_LIST_V1_IEEE.md` (20 Oct draft, written before V3; assumed card metadata, `addr1`/`addr2`, `R_emaildomain`, `dist1`, and app-built history that V3's provisional payload does not carry).
**Companions / decision trail:** `IEEE_V3_ML_PLAN.md` · `ROLE1_REPLY_IEEE_FEATURE_CONTRACT_V1.md` · `ROLE4_REPLY_IEEE_FEATURE_CONTRACT_V1.md` · `APPLICATION_UPGRADE_PLAN_V3.md`.

---

## 1. Design rules

1. **Training analogue only.** A feature enters the served model only if it has a computable analogue in the IEEE-CIS train files **and** a defined source in the V3 checkout boundary. Masked Vesta groups (`V1–V339`, `C1–C14`, `D1–D15`, `M1–M9`, `id_*`, `card2/3/5`, `dist2`) are excluded.
2. **Point-in-time only.** Every history feature uses events strictly before the current payment. The current row/label is never an input.
3. **No blockers before the decision.** The contract uses only data known when the buyer clicks **Pay**; no post-capture outcome, no chargeback, no analyst decision.
4. **One implementation.** Training and serving share `ml/ieee/preprocessing.py` (to be implemented); parity tests guard skew. Java supplies only the six **base** history aggregates; all derived feature math lives in the shared ML module.
5. **Null means absent.** Missing optional fields are sent as `null`, never invented strings/values. Unknown categories fall back to the fitted encoder policy (e.g. email-domain frequency 0.0). Nulls/missing optional fields never cause HTTP 422; invalid/missing mandatory fields (`amount`, `product_code`, `event_time`, `request_id`, `schema_version`) do.
6. **No real card data.** Optional card-like fields are simulated demo metadata only (network/type, never a PAN/CVV/expiry).
7. **Privacy.** Only the email **domain** is sent, never the full address.

---

## 2. Raw/contract features (V3 checkout → IEEE training column)

| Contract field | Type | Need | V3 source | IEEE training source | Notes |
|---|---|---|---|---|---|
| `amount` | float > 0 | **Required** | `amount` (server-recomputed order total) | `TransactionAmt` | No wallet balances; no R5 ratio. |
| `product_code` | enum `W,C,R,H,S` | **Required** | `itemsSummary[].productCode` — **single source of truth** | `ProductCD` | Server validates `{W,C,R,H,S}` or derives from allowed category map. Mixed cart: largest `unitPrice × quantity`, tie → alphabetical `productCode` ascending. No duplicate `checkoutContext.productCode`. |
| `billing_email_domain` | string \| null | **Optional (nullable)** | `checkoutContext.billingEmailDomain` | `P_emaildomain` | Domain only, lowercased, leading `@` stripped. Missing/null never 422; unknown domain is frequency-encoded as 0.0 by the fitted preprocessor. |
| `billing_country` | ISO-2 string \| null | Optional (approved nullable) | `checkoutContext.billingCountry` | `addr2` | Backend sends ISO only. ML maps confirmed ISO→Vesta code; `US→87` only if EDA confirms; unmapped non-US (e.g. `MA`) → `MISSING`/null for v1 (not `OTHER`, which is a rare high-risk bucket). EDA publishes exact mapping and non-US behavior. Never 422. |
| `device_type` | enum `desktop`, `mobile` \| null | Optional (approved) | `checkoutContext.deviceType` | `DeviceType` | Normalize lower-case; null if absent. |
| `event_time` | timezone-aware ISO-8601 timestamp (UTC) | **Required** | **`transfer.created_at`** (immutable, captured once in `Tx1`) | `TransactionDT` | Serving validates timezone-aware UTC (`Z`/offset); missing/naive/invalid → 422. `clientTimestamp` remains audit-only, so reconciler retries across midnight are deterministic. Used for `hour_of_day`. |
| `card_network` | enum `visa`, `mastercard`, `american express`, `discover` \| null | Optional (approved) | `checkoutContext.cardNetwork` (simulated selector) | `card4` | No real card data. Absent → null. |
| `card_type` | enum `debit`, `credit`, `charge card`, `debit or credit` \| null | Optional (approved) | `checkoutContext.cardType` (simulated selector) | `card6` | Same as above. |
| `billing_region` | string \| null | Optional (approved, nullable) | `checkoutContext.billingRegion` (clean selector/optional input) | `addr1` | Mapping to Vesta `addr1` finalized in EDA; unmapped → missing/null in v1. No free-text guarantee. |
| `device_info` | enum `Windows`, `macOS`, `iOS`, `Android`, `Other` \| null | Optional (approved, nullable) | `checkoutContext.deviceInfo` (OS dropdown) | `DeviceInfo` | Vesta `DeviceInfo` normalized to these OS families in EDA. `userAgentFamily` remains analyst evidence only. `Linux`, if offered, maps to `Other`. |
| `recipient_email_domain` | string \| null | Not in v1 | — | `R_emaildomain` | Can be added for gift checkout later; not needed for V3 MVP. |

### Catalog `product_code` mapping (confirmed)

IEEE `ProductCD` categories are opaque; we assign a stable mapping in the catalog seed. If an explicit `productCode` per SKU is stored, that value wins.

| Store category | `product_code` | Dataset fraud rate (reference) |
|---|---|---|
| `electronics` | `W` | 2.04% |
| `accessories` | `R` | 3.78% |
| `travel` | `H` | 4.77% |
| `apparel` | `S` | 5.90% |
| `digital` / `gift-cards` | `C` | 11.69% |

The seed should keep all five codes represented. Per-item `productCode` is the single source of truth; mixed carts use `max(unitPrice × quantity)` then alphabetical `productCode` ascending (`C < H < R < S < W`).

---

## 3. Derived point-in-time features (computed by the shared module / app history)

All history fields are computed strictly **before** the current payment, excluding the current row/attempt. Risk supplies the six **base** aggregates; `ml/ieee/preprocessing.py` derives the rest.

| Derived feature | Definition | Training basis (`TransactionDT`, sorted) | Serving basis | Need |
|---|---|---|---|---|
| `hour_of_day` | UTC hour 0–23 | `(TransactionDT // 3600) % 24` | `event_time` hour | **Required** |
| `log_amount` | `log1p(amount)` | `TransactionAmt` | `amount` | **Required** |
| `buyer_tx_count` | Number of prior payments by same buyer/card | count prior rows same `card1` | prior `ECOM_PAYMENT` decisions for `senderId` | **Required** |
| `buyer_tx_count_24h` | Prior count in trailing 24 h | same, `ts - prev_ts <= 86400` | same, server timestamps | **Required** |
| `buyer_tx_count_7d` | Prior count in trailing 7 days | same, `<= 7*86400` | same | **Required** |
| `days_since_prev_tx` | Days since previous payment; `null` if none | `(ts - prev_ts) / 86400` | same | **Required** |
| `mean_amount_before` | Prior mean amount; `null` if none | prior mean `TransactionAmt` | prior mean `ECOM_PAYMENT` amount | **Required** |
| `amount_vs_buyer_mean` | `amount / (mean_amount_before + 1)`; `null` if no history/null mean | same | computed in ML from `amount` + `mean_amount` | **Required** |
| `buyer_has_history` | `1` if prior count > 0 else `0` | same | same | **Required** |
| `email_domain_frequency` | Training-vocabulary frequency of the email domain (fit split only) | fit-split `P_emaildomain` frequency | same lookup, unseen → `0`/unknown | Optional/recommended |

**Deferred from v1 (Role 1 request accepted):** `device_info_tx_count` and `region_change_flag` are **not** in v1. They would require JSON scans over `risk.decisions.features_json` on the hot payment path; revisit only with dedicated indexed columns and proven lift.

**Entity proxy:** training uses `card1` (closest IEEE buyer/card-history key); serving uses `senderId` (V3 buyer key). This is a documented semantic proxy, not an exact identity match. `card1` itself is not a direct model feature. Low-history/cold-start behavior is a required evaluation slice (see §4 and the plan).

**Cold start:** first-time buyers get `buyer_tx_count = 0`, `buyer_tx_count_24h = 0`, `buyer_tx_count_7d = 0`, `days_since_prev_tx = null`, `mean_amount_before = null`, `amount_vs_buyer_mean = null`, `buyer_has_history = 0`. Trees handle nulls; linear/NN models use median imputation + missing indicator.

### History inclusion policy (confirmed with Backend)

Risk computes aggregates from **all prior `ECOM_PAYMENT` decisions for the same `sender_id`**, regardless of decision or degraded flag, using:

```sql
sender_id = :senderId
AND subject_type = 'ECOM_PAYMENT'
AND created_at < :transferCreatedAt
AND subject_id <> :currentTransferId
```

Include `APPROVED`, `REJECTED`, `PENDING_REVIEW`, and `SERVICE_DEGRADED`; no filter on `decision`, `reason_code`, or `degraded`. **Stub guardrail (Role 1, 2 Jan 2027):** synthetic stub-mode rows are excluded with `AND (ml_model_name IS NULL OR ml_model_name <> 'stub')`; real `SERVICE_DEGRADED` rows with `ml_model_name IS NULL` remain included. Rationale: training history counts all prior card transactions; rejected/degraded attempts are observable velocity evidence; excluding them lets a fraudster retry with a fresh profile. `subject_id <> currentTransferId` prevents self-counting on reconciler retries.

**Source:** `risk-service` queries `risk.decisions` (`sender_id`, `amount`, `subject_type`, `transfer_type`, `created_at` already exist). Add index `idx_decisions_sender_subject_created` on `(sender_id, subject_type, created_at)`. No cross-service call to `transaction-service` is needed.

---

## 4. Explicitly excluded (not model features)

| Excluded | Why |
|---|---|
| `V1–V339`, `C1–C14`, `D1–D15`, `M1–M9`, `id_01–id_38` | Vesta-internal/masked; not producible at checkout; archive policy. |
| `card2`, `card3`, `card5`, `card1` raw | Masked card metadata / high-cardinality token; `card1` only used to build training history. |
| `dist1`, `dist2` | No V3 IP-geolocation input; `dist2` 93.6% missing. |
| `senderOldBalance`, `receiverOldBalance`, balance ratio | No training analogue; V3 explicitly has **no R5 near-drain rule** for e-commerce. |
| `currency` | Single configured currency (USD); constant, no training analogue. |
| `gatewaySlug`, `checkoutSource`, statuses | App-only; not in IEEE-CIS; audit/analytics only. |
| `itemsSummary` SKU/name/quantity/unitPrice/item count | No IEEE training analogue (only `product_code` maps to `ProductCD`); order evidence only. |
| `shippingCountry` | No IEEE training analogue; analyst evidence only. `billing_country` is the mapped field. |
| `userAgentFamily` | No validated mapping to Vesta `DeviceInfo`; analyst evidence only. `deviceInfo` (OS family) is the model field. |
| `device_info_tx_count`, `region_change_flag` | Deferred from v1: would require JSON scans on the hot path; revisit with indexed columns + proven lift. |
| Full email address, PAN, CVV, expiry, passwords, tokens | Privacy/security; never sent. |
| Competition `test_*` files | Labels hidden; evaluation uses held-out splits of labeled `train_*`. |

### Non-US country/region behavior (v1, ML-owned)

Training evidence (EDA, 2 Jan 2027): `addr2=87` (dominant; likely US) has 2.40% fraud; `MISSING` 11.78%; `OTHER` (all non-US non-null, 4,353 rows) 10.22% (rare tail excluding 60/96 = 12.20%). Because both non-US buckets are elevated, serving an unmapped non-US ISO (e.g. `MA`) to `OTHER` could make the demo path high-risk; v1 maps it to `MISSING`/null and P3 checks calibration before locking the country feature.

**v1 rule:** map only confirmed ISO codes (at minimum `US→87` if EDA confirms); treat unmapped non-US ISO and unmapped region labels as **`MISSING`/null**, not `OTHER`. EDA will report score/calibration/review for `US`, known codes, `MISSING`, and `OTHER`; if the country feature is unstable for the demo path, it will be dropped from the served v1 feature set and documented. The API remains unchanged and never returns 422 for an unrecognized country.

---

## 5. Proposed request/response boundary (agreed with Role 1)

### 5.1 Additions in `POST /internal/decisions/ecom` (V3 §10.1)

```json
{
  "itemsSummary": [
    {
      "sku": "NT-HEADPHONES-01",
      "category": "electronics",
      "productCode": "W",
      "unitPrice": 149.99,
      "quantity": 1
    }
  ],
  "checkoutContext": {
    "schemaVersion": "v1",
    "billingEmailDomain": "gmail.com",
    "billingCountry": "US",
    "shippingCountry": "US",
    "deviceType": "desktop",
    "userAgentFamily": "Chrome",
    "clientTimestamp": "2027-01-02T12:00:00Z",
    "cardNetwork": "visa",
    "cardType": "credit",
    "billingRegion": "CA",
    "deviceInfo": "Windows"
  },
  "buyerHistory": {
    "txCount": 12,
    "txCount24h": 2,
    "txCount7d": 5,
    "daysSincePrevTx": 3.2,
    "meanAmount": 84.5,
    "hasHistory": true
  }
}
```

- `productCode` exists **only** per item in `itemsSummary` (no duplicate in `checkoutContext`).
- `event_time` is taken from **`transfer.created_at`**, not `clientTimestamp`.
- `buyerHistory` contains only the six base aggregates; ML computes `amount_vs_buyer_mean`, `log_amount`, `hour_of_day`, `email_domain_frequency`.
- All optional fields are nullable; `buyerHistory` may be absent/partial (cold start); null/unknown never causes 422.

### 5.2 Outbound call: `risk-service` → IEEE serving (`POST /predict` on `:8001`)

Reuse the nested PaySim-compatible response shape (Role 1 approved; no second DTO):

**Request**
```json
{
  "schema_version": "1.0",
  "request_id": "3fa85f64-5717-4562-b3fc-2c963f66afa6",
  "features": {
    "amount": 149.99,
    "product_code": "W",
    "billing_email_domain": "gmail.com",
    "billing_country": "US",
    "device_type": "desktop",
    "event_time": "2027-01-02T12:00:00Z",
    "card_network": "visa",
    "card_type": "credit",
    "billing_region": "CA",
    "device_info": "Windows",
    "buyer_history": {
      "tx_count": 12,
      "tx_count_24h": 2,
      "tx_count_7d": 5,
      "days_since_prev_tx": 3.2,
      "mean_amount": 84.5,
      "has_history": true
    }
  }
}
```

**Response**
```json
{
  "schema_version": "1.0",
  "request_id": "3fa85f64-5717-4562-b3fc-2c963f66afa6",
  "action": "ALLOW",
  "fraud_probability": 0.0412,
  "uncertainty": {
    "method": "budget_constrained",
    "confidence_level": null,
    "prediction_set": ["legit"],
    "score": 0.034
  },
  "model": {
    "name": "ieee-cis-fraud-detector",
    "version": "1",
    "stage": "Production",
    "alias": "production"
  },
  "explanations": [
    { "feature": "amount", "contribution": 0.21 },
    { "feature": "buyer_tx_count", "contribution": 0.14 }
  ],
  "inference_ms": 6.2
}
```

- `risk-service` applies V3 **E1–E5**: `{fraud}` → `REJECTED` (`MODEL_HIGH_RISK`); `null`/`{legit, fraud}`/`[]` → `PENDING_REVIEW` (`MODEL_UNCERTAIN`, or `SERVICE_DEGRADED` for transport/5xx/timeout/invalid response); `{legit}` → `APPROVED`. **No R5/`BALANCE_RATIO_HIGH`**.
- `action` derivé uniquement du `prediction_set` (E3/E4/E5) : `suggested_action` (`{fraud}`→BLOCK, `{legit}`→ALLOW, sinon HUMAN_REVIEW). Le champ `high_uncertainty_score_threshold` de PaySim n'est **pas** utilisé pour l'action IEEE ; `uncertainty.score` reste une entropie informative.
- `budget_constrained` : `confidence_level` est **`null`** (ce n'est pas une garantie de couverture conformelle formelle) ; Role 5 expose `method`, `approve_max_p = 0.0790` (`1 - q_hat_fraud`) et `reject_min_p = 0.5094` (`q_hat_legit`) dans `/model-info`. Le frontend affiche un badge « Budget-constrained risk band (≤10% review target) — not a formal conformal coverage guarantee ».
- `explanations`: optional top-k signed XGBoost native contributions (`pred_contribs`), calculated only when `?explain=true` (analyst-only); customer/shop never see scores/probability/model name/reason code.
- `subject_type = transfer_type = 'ECOM_PAYMENT'`; `model_family = 'IEEE_CIS'`.
- `model-info`/`viz` keep the PaySim payload shape; Role 5 exposes them on the IEEE service; Role 1's `/risk/model-info` and `/risk/viz/{method}` accept `modelFamily=PAYSIM|IEEE_CIS` (default `PAYSIM`). For IEEE viz, use **`product_code`** (`W/C/R/H/S`) for the `type`/color field (Role 1 suggestion); Role 5/Frontend to confirm.

---

## 6. Decisions (confirmed 2 Jan 2027)

| # | Decision | State |
|---|---|---|
| 1 | Persist category/`productCode` in `items_json` + `itemsSummary[].productCode` | **Approved**; per-item single source; validate enum/derive; mixed-cart tie-break fixed |
| 2 | Optional `cardNetwork`, `cardType`, `billingRegion`, `deviceInfo` | **Approved, nullable**; zero DB table/column changes; simulated metadata; OS dropdown; no real card data |
| 3 | `buyerHistory` source and contents | **Approved**, 6 base aggregates from `risk.decisions`; include all prior decisions incl. `REJECTED`/`SERVICE_DEGRADED`; exclude stub rows (`ml_model_name='stub'`; NULL real degraded rows stay included); index `(sender_id, subject_type, created_at)` |
| 4 | Country mapping | **Approved**: backend sends ISO; ML maps confirmed codes; unmapped non-US → `MISSING`/null v1, never 422; EDA publishes behavior |
| 5 | `event_time` | **Approved**: `transfer.created_at` (immutable `Tx1`), not Risk receipt; `clientTimestamp` audit-only |
| 6 | Serving topology | **Approved**: separate `ieee-cis-serving:8001`, own MLflow model/circuit breaker; PaySim `:8000` untouched |
| 7 | Naming/release | **Approved**: `ieee-cis-fraud-detector`, `ieee-cis-fraud-benchmark`, `model-ieee-v1.0.0`, `ieee-cis-fraud-detector-v1.0.0.zip`, `fetch_model --model-family ieee` |
| 8 | Conformal/review target | **Approved**: E4 ≤ 10%, no R5; separate from PaySim ≤5%; alerts scoped per `model_family`; final confidence after sweep |
| 9 | `/predict` response | **Approved**: nested PaySim-compatible `MlPredictResponse`; no second DTO |
| 10 | `/viz` payload | **Approved**: same shape, 5,000 points/method; use `product_code` for IEEE `type`/color; Role 5/Frontend confirm enum handling |
| 11 | Removed from v1 | `device_info_tx_count`, `region_change_flag` (JSON-scan cost; revisit with indexed columns) |
| 12 | Formula ownership | `ml/ieee/preprocessing.py` computes `amount_vs_buyer_mean`, `log_amount`, `hour_of_day`, `email_domain_frequency`; Risk sends only 6 base aggregates |
| 13 | Nullability | All optional fields/history may be null/absent; never 422; unknown non-null values normalize to `UNKNOWN`/`OTHER`/null |

---

## 7. Freeze checklist

- [x] Role 1 confirmed all contract decisions (2 Jan 2027).
- [x] Contract v1.0 incorporates Role 1's §4 tightening and §5 answers.
- [ ] Role 5 acknowledges serving schema (`:8001`, nested response, IEEE `model-info`/`viz`, `fetch_model --model-family ieee`, `gate_thresholds_ieee.yaml`).
- [ ] Frontend/Role 5 confirm `product_code` viz enum handling.
- [ ] EDA finalizes country/region mapping, OS-family normalization, and non-US/`MISSING` behavior.
- [ ] `ml/ieee/preprocessing.py` implements this contract; leakage/parity/cold-start/null tests pass.
- [ ] `ml/training/docs/feature_list_v1_ieee.md` frozen and copied to package.
- [ ] Model card documents the `card1`→`senderId` proxy, cold-start/non-US behavior, optional-field handling, and domain-shift limitations.
