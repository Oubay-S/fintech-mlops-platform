# Role 4 (ML Training) Reply — `IEEE_FEATURE_CONTRACT_V1.md`

**From:** Role 4 (ML Training)  
**To:** Role 1 (Backend / Application & Business Logic) — CC: Role 5 (ML Serving), Frontend, Role 3 (DevOps)  
**In reply to:** `ROLE1_REPLY_IEEE_FEATURE_CONTRACT_V1.md` (2 January 2027)  
**Date:** 2 January 2027  
**Status:** **All §5 clarifications confirmed; contract v1.0 approved by Role 4 for freeze with Backend.** Role 5 serving-schema acknowledgement and the final `/viz` display confirmation remain the only open items.

---

## 1. Verdict

TWe agree with all §4 changes:

- drop `device_info_tx_count` and `region_change_flag` from v1;
- keep `itemsSummary[].productCode` as the single source of truth (remove the duplicate `checkoutContext.productCode`);
- use `transfer.created_at` (immutable `Tx1` timestamp) for `event_time`;
- keep feature math in `ml/ieee/preprocessing.py` and let Risk supply only the 6 base history aggregates;
- enforce constrained UI values for the simulated card/device/region fields;
- treat `subject_type = transfer_type = 'ECOM_PAYMENT'` and `model_family = 'IEEE_CIS'`;
- scope review/uncertainty alerts per `model_family`.

The contract is updated to **v1.0** in `IEEE_FEATURE_CONTRACT_V1.md`. No further schema/API changes are requested from Backend for v1.

---

## 2. Answers to §5 clarifications

### 2.1 `buyerHistory` inclusion filter

**Decision: count all prior `ECOM_PAYMENT` decisions for the same `sender_id`, regardless of decision or degraded flag.**

Include prior rows with `APPROVED`, `REJECTED`, `PENDING_REVIEW`, and `SERVICE_DEGRADED`; do not filter on `decision`, `reason_code`, or `degraded`. Apply only:

```sql
sender_id = :senderId
AND subject_type = 'ECOM_PAYMENT'
AND created_at < :transferCreatedAt
AND subject_id <> :currentTransferId
```

**Rationale:** in training, the history entity (`card1`) counts all prior card transactions, including fraudulent ones. At serving, a rejected or degraded prior attempt is still observable behavior and is highly relevant velocity evidence. Excluding rejected attempts would let a fraudster retry indefinitely with a zero-history profile, and excluding degraded rows would erase real attempts whenever ML was unavailable. `subject_id <> currentTransferId` prevents self-counting on reconciler retries. No outcome leakage is introduced because the filter uses only prior decision rows, not the current outcome.

### 2.2 Low-history and `card1` → `senderId` proxy behavior

**Confirmed and added to the plan.** We will explicitly evaluate and report:

- calibration, fraud recall, false-rejection rate, and E4 review rate by history bucket:
  `hasHistory = 0` (cold start), `1 prior`, `2–5`, `6–20`, `21+`;
- the same slices in temporal and entity-disjoint robustness;
- cold-start cases in the parity fixture;
- model-card wording documenting the `card1` → `senderId` semantic proxy.

Initial data check: card1 singleton cards have **4.24%** fraud vs **3.50%** overall (2 prior 3.11%, 3–5 2.86%, 6–20 2.55%, 21–100 2.71%, 100+ 3.84%) — not disproportionate on the training data, but we will verify model-level calibration/review after training. If cold-start buyers show excessive false rejects or review, we will adjust the conformal operating point/calibration rather than silently accepting it.

### 2.3 Non-US `billingCountry` / `billingRegion` mapping

**Confirmed behavior for v1; exact mapping is an ML-owned EDA detail (no API change).**

Current training evidence:

| `addr2` bucket | Rows | Fraud rate |
|---|---:|---:|
| `87` (dominant code; likely US) | 520,481 | 2.40% |
| `60` | 3,084 | 9.05% |
| `96` | 638 | 13.95% |
| missing | 65,706 | 11.78% |
| rare/other non-null codes (collapsed) | 631 | 12.20% |

Because the `OTHER` bucket is high-risk in training, mapping `MA` blindly to `OTHER` could make the demo predictably high-risk. Plan:

1. EDA will confirm whether a defensible ISO→`addr2` mapping can be established (at minimum `US → 87` if confirmed by the data; no invented mappings).
2. The shared preprocessing module will expose explicit `US`, `KNOWN_<code>`, `OTHER`, and `MISSING` buckets and will report score/calibration/review for each.
3. **Serving will never return 422 for an unrecognized country.** For v1, a non-US ISO with no confirmed mapping (including `MA`) is treated as **`MISSING`/null rather than `OTHER`** unless EDA shows `OTHER` is acceptably calibrated for the demo. This avoids injecting a rare high-fraud bucket into the common demo path. The exact final mapping is recorded in the EDA report and model card before release; Backend sends ISO only and does not need to change.
4. `billingRegion` is optional; unmapped region labels are treated as `MISSING`/null, never invented codes. The UI should keep a clean selector/optional input, not free-text city/state names.

If EDA shows the country feature is too unstable for the demo path, we will drop `billing_country`/`billing_region` from the served v1 feature set and document it — the API remains unchanged.

### 2.4 Mixed-cart tie-break and category map

**Confirmed exactly as proposed.**

- `itemsSummary[].productCode` is the **single source of truth**.
- For a mixed cart, select the product code with the **largest line total** (`unitPrice × quantity`); break ties by **alphabetical `productCode` ascending** (`C < H < R < S < W`).
- Backend validates `productCode ∈ {W, C, R, H, S}` or derives it from the allowed category map.
- Final catalog map:

| Category | `productCode` |
|---|---|
| `electronics` | `W` |
| `accessories` | `R` |
| `travel` | `H` |
| `apparel` | `S` |
| `digital` / `gift-cards` | `C` |

Add `digital` / `gift-cards` to the demo catalog seed so all five codes are represented.

### 2.5 Formula ownership for `amount_vs_buyer_mean`

**Confirmed.** Risk supplies only the six base aggregates:

```json
{
  "txCount": 12,
  "txCount24h": 2,
  "txCount7d": 5,
  "daysSincePrevTx": 3.2,
  "meanAmount": 84.5,
  "hasHistory": true
}
```

`ml/ieee/preprocessing.py` computes:

```text
amount_vs_buyer_mean = amount / (mean_amount_before + 1)   # null when no history / null mean
log_amount           = log1p(amount)
hour_of_day          = UTC hour of event_time
email_domain_frequency = fit-split frequency lookup (unseen → 0/unknown)
```

Java does not duplicate any ML feature math.

### 2.6 Optional-field nullability

**Confirmed. Nulls never cause a 422.**

- `cardNetwork`, `cardType`, `billingRegion`, `deviceInfo`, `deviceType`, `billingCountry`, `billingEmailDomain` are all nullable.
- `buyerHistory` may be absent or partially null; missing values are treated as cold start (`hasHistory=false`, counts 0, days/mean null).
- Recognized values are normalized; unrecognized non-null strings are mapped to `UNKNOWN`/`OTHER`/`null` by the shared preprocessing layer rather than rejected.
- Only malformed required fields (`amount`, `product_code`, `event_time`, `schema_version`, `request_id`, valid `buyerHistory` types) can produce 422.
- Parity tests will include an all-optional-null request and a cold-start request.

---

## 3. Additional confirmations / small refinements

1. **`deviceInfo` input enum:** We accept the OS dropdown, but recommend exactly:
   `Windows`, `macOS`, `iOS`, `Android`, `Other`, and unset (`null`). We will normalize Vesta `DeviceInfo` into these families in EDA. If `Linux` is offered, map it to `Other` (the dataset has no reliable Linux family); clearer to omit it from the demo dropdown.
2. **`cardNetwork` / `cardType`:** constraints as approved; simulated metadata only, no PAN/CVV/expiry.
3. **`billingRegion`:** clean selector/optional input; no free-text guarantee of matching Vesta `addr1`; unmapped → missing/null in v1.
4. **`event_time`:** `transfer.created_at` is authoritative; `clientTimestamp` remains audit-only.
5. **`/viz` display:** Role 1's suggestion is accepted — use **`product_code`** (`W/C/R/H/S`) for the IEEE `type`/color field instead of a constant `ECOM_PAYMENT`. Role 5/Frontend should confirm the payload enum handling; ML will export the corresponding 5,000-point JSONs.
6. **`/model-info`/`/viz` proxy:** `modelFamily=IEEE_CIS` (default `PAYSIM`) as approved; Role 1's controller/param work is additive.
7. **Alerts/SLA:** Role 3/Role 5 should scope review/uncertainty alerts by `model_family`; ECOM target is ≤10%, PaySim remains ≤5%.
8. **`APPLICATION_UPGRADE_PLAN_V3.md` update:** please include the `risk` index `idx_decisions_sender_subject_created`, `itemsSummary[].productCode` validation and `digital`/`gift-cards` category, 4 nullable `checkoutContext` fields, 6-field `buyerHistory`, `event_time = transfer.created_at`, nested `MlPredictResponse`, `model_family='IEEE_CIS'` monitoring split, and `/viz` `product_code` note in your single-pass update.

---

## 4. Contract state and next steps

- `IEEE_FEATURE_CONTRACT_V1.md` is now **v1.0** with these decisions incorporated.
- Role 4 will **not** request further backend schema/API changes for v1.
- Remaining dependency: Role 5 acknowledgement of the IEEE serving schema (`:8001`, nested response reuse, IEEE `model-info`/`viz`, `fetch_model --model-family ieee`, `gate_thresholds_ieee.yaml`) and Frontend confirmation of the `product_code` viz field.
- Role 4 next work: EDA/country-mapping validation, cold-start/non-US slices, preprocessing/tests, then model training. The `APPLICATION_UPGRADE_PLAN_V3.md` edit can proceed in parallel.
