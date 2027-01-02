# Role 1 (Backend) Reply — `IEEE_FEATURE_CONTRACT_V1.md`

**From:** Role 1 (Backend / Application & Business Logic)  
**To:** Role 4 (ML Training) — CC: Role 5 (ML Serving), Frontend, Role 3 (DevOps)  
**In reply to:** `IEEE_FEATURE_CONTRACT_V1.md` (Draft v0.1, 2 January 2027)  
**Date:** 2 January 2027  
**Status:** Conditional approval — ready to freeze once the minor clarifications in §5 are confirmed. (`APPLICATION_UPGRADE_PLAN_V3.md` will be updated in a single pass after alignment.)

---

## 1. Overall Verdict

The draft contract is solid and aligns cleanly with our V3 application boundary: it preserves PaySim isolation, reuses our existing response schema, keeps privacy/no-card-data rules intact, and introduces minimal backend overhead.

All 4 optional simulated `checkoutContext` fields can be supported with **zero database table or column changes** (they live inside existing/planned JSON `TEXT` columns: `checkout_sessions.checkout_context_json`, `risk.decisions.features_json`, and `review_cases.snapshot_json`). The **only** schema addition requested for this contract is one index on `risk.decisions(sender_id, subject_type, created_at)` for the 7 core `buyerHistory` features.

---

## 2. What Is Good to Keep (Approved As-Is)

- **Exact `MlPredictResponse` reuse (§5.2, Q9):** The proposed nested response matches `services/risk-service/src/main/java/com/fintech/risk/dto/MlPredictResponse.java` field-for-field (`schema_version`, `request_id`, `action`, `fraud_probability`, `uncertainty`, `model`, `explanations`, `inference_ms`). No second response DTO or parser needed.
- **Strict PaySim isolation & separate serving deployment (Q6, Q7):** Deploying `ieee-cis-serving:8001` separately (with its own Resilience4j circuit breaker, bulkhead, and timeout instance `ieeeCisServing`) keeps PaySim `ml-serving:8000` and `POST /internal/decisions` completely untouched.
- **Clean exclusions (§4):** Properly excludes masked Vesta groups (`V1–V339`, `C1–C14`, `D1–D15`, `M1–M9`, `id_01–id_38`, `card1` raw, `card2/3/5`), `dist1/dist2`, balances / R5 near-drain ratio, `currency`, `gatewaySlug`, `checkoutSource`, `shippingCountry`, raw emails, and real card fields (PAN/CVV/expiry).
- **Honest `userAgentFamily` handling (§2, §4):** Keeping `userAgentFamily` (e.g., `"Chrome"`) as analyst evidence instead of pretending it maps to Vesta `DeviceInfo` avoids noisy features.
- **ISO country code at the app boundary (Q4):** Backend sends ISO strings (`billingCountry`), and ML owns mapping to Vesta `addr2` / `OTHER` so opaque dataset codes never leak into Java.
- **`risk.decisions` as the buyer-history source (Q3):** Verified against `Decision.java` — `sender_id`, `amount`, `subject_type`, `transfer_type`, and `created_at` already exist in `risk.decisions`. No cross-service history call to `transaction-service` is needed.
- **Server timestamp over `clientTimestamp` (Q5):** Correct anti-spoofing choice (with the small retry-determinism refinement noted in §4).
- **Privacy & null-semantics rules (§1):** Email domain only (lowercased, leading `@` stripped), `null` for absent optional values (never fake placeholders), and no real card data.

---

## 3. Answers to Open Decisions (§6)

| # | Question | Role 1 Decision | Notes |
|---|---|---|---|
| **1** | Persist category / `productCode` in `checkout_sessions.items_json` & `itemsSummary`? | **Approved** | Per-item `category` + `productCode` (`W, C, R, H, S`), including adding a `digital` / `gift-cards` category (`C`) in the shop catalog seed. Server validates `productCode` against `{W, C, R, H, S}` (or derives it from the catalog category map). See §4 for single source of truth + tie-break. |
| **2** | Add optional `cardNetwork`, `cardType`, `billingRegion`, `deviceInfo` to `checkoutContext`? | **Approved (all 4, nullable)** | Zero DB table/column changes required. UI stays **wallet-only debit**, labels these clearly as *simulated checkout metadata* (never PAN/CVV/expiry), and uses constrained dropdowns (especially OS dropdown for `deviceInfo`, not free text). |
| **3** | Source of point-in-time `buyerHistory` aggregates? | **Approved (7 core features only)** | `risk-service` queries `risk.decisions` for the 6 base aggregates (`txCount`, `txCount24h`, `txCount7d`, `daysSincePrevTx`, `meanAmount`, `hasHistory`) using a new index on `(sender_id, subject_type, created_at)` and `created_at < transfer.created_at AND subject_id <> :transferId`; `ml/ieee/preprocessing.py` computes the 7th (`amount_vs_buyer_mean`). **Excludes** `device_info_tx_count` and `region_change_flag` for v1 (see §4). |
| **4** | `billingCountry`: ISO string vs IEEE `addr2` numeric code? | **Approved (ISO string)** | App sends ISO-2 string; ML maps known codes → `addr2`, unknown → `OTHER`. |
| **5** | `event_time`: `clientTimestamp` vs server receipt time? | **Approved with refinement** | Use **`transfer.created_at`** (immutable UTC timestamp captured once in `Tx1`), not Risk HTTP receipt time, so reconciler retries across midnight produce identical `hour_of_day`. Keep `clientTimestamp` for audit only. |
| **6** | Serving topology: `:8001` separate deployment vs second route? | **Approved (`:8001` separate)** | Separate `ieee-cis-serving:8001` deployment with independent scaling, health checks, and circuit breaker. |
| **7** | Model / registry / release naming? | **Approved** | `ieee-cis-fraud-detector`, `ieee-cis-fraud-benchmark`, `model-ieee-v1.0.0`, `ieee-cis-fraud-detector-v1.0.0.zip`, `fetch_model --model-family ieee` (PaySim defaults unchanged). |
| **8** | Conformal / review target (`≤ 10%` E4 review rate)? | **Approved (`≤ 10%`)** | Acceptable candidate operating budget for `ECOM_PAYMENT` (no R5 rule). Separate from PaySim's `≤ 5%` target; Role 3/Role 5 should keep monitoring alerts scoped per `model_family`. |
| **9** | `/predict` response shape? | **Approved** | Reuse nested PaySim-compatible `MlPredictResponse` shape. |
| **10** | `/viz` payload? | **Approved with suggestion** | Same `EmbeddingVizResponse` shape (5,000 points under `ml/visualization/data/ieee/`). Recommend using **`product_code`** (`W`/`C`/`R`/`H`/`S`) instead of constant `ECOM_PAYMENT` for the `type`/color field so the visualization is more informative — confirm with Frontend & Role 5. |

---

## 4. What Should Be Changed, Removed, or Tightened

1. **Remove for v1: `device_info_tx_count` and `region_change_flag` (§3 optional rows).**
   - In `risk.decisions`, `device_info` and `billing_region` only live inside `features_json` (plain `TEXT`), not in indexed columns. Computing these two features per checkout would force JSON parsing scans across historical rows in PostgreSQL on the hot payment path. Please drop them from the v1 contract (we can revisit with dedicated columns only if a later iteration proves meaningful lift).
2. **Remove duplicate `productCode` (§5.1).**
   - Do **not** send `productCode` in both `itemsSummary[].productCode` and `checkoutContext.productCode`. Keep **`itemsSummary[].productCode` as the single source of truth**.
   - Because the standalone shop is browser-only (untrusted input), backend will strictly validate `productCode ∈ {W, C, R, H, S}` (or derive it server-side from an allowed category map).
   - Freeze a deterministic tie-break for mixed carts: **largest line total (`unitPrice × quantity`), then alphabetical `productCode` ascending**.
3. **Tighten `event_time` definition (§2, §6 Q5).**
   - Replace "Risk receipt time" with **`transfer.created_at`** (persisted once during `Tx1`) so `StuckTransferReconciler` retries are deterministic even if a retry crosses a UTC midnight boundary.
4. **Keep derived formulas inside `ml/ieee/preprocessing.py` (§1 rule 4, §3, §5.1–§5.2).**
   - `risk-service` will supply the 6 base history aggregates (`txCount`, `txCount24h`, `txCount7d`, `daysSincePrevTx`, `meanAmount`, `hasHistory`). Please have `ml/ieee/preprocessing.py` compute `amount_vs_buyer_mean = amount / (mean_amount_before + 1)` (along with `log_amount`, `hour_of_day`, and `email_domain_frequency`) so Java never duplicates ML feature math.
5. **UI input constraints for the 4 optional fields (§2, Q2).**
   - `deviceInfo`: constrain to a clean OS dropdown (e.g., `Windows`, `macOS`, `iOS`, `Android`, `Linux`, or unset → `null`) — avoid free-text input that produces unmatched strings.
   - `cardNetwork` / `cardType`: clearly mark as **simulated payment-method metadata** (wallet-only debit; zero card number, CVV, or expiry).
   - `billingRegion`: use a clean selector or optional nullable input; avoid implying free-text city/state names will match Vesta numeric `addr1` codes.
6. **Confirm `subject_type` / `transfer_type` values in `risk.decisions`.**
   - Both `subject_type` and `transfer_type` will be `'ECOM_PAYMENT'` (with `model_family = 'IEEE_CIS'`) for e-commerce decisions.
7. **Alert / SLA scoping note (for Role 3 & Role 5).**
   - Since `ECOM_PAYMENT` targets `≤ 10%` review rate while PaySim targets `≤ 5%`, ensure any Prometheus uncertainty/review-rate alert rules are scoped per `model_family` / service rather than mixing the two.

---

## 5. Clarifications Needed From Role 4 Before Freezing

1. **`buyerHistory` inclusion filter in `risk.decisions`:** Should prior aggregates count **all** prior `ECOM_PAYMENT` rows for `sender_id` (including `REJECTED` fraud attempts and `SERVICE_DEGRADED` rows), or exclude `REJECTED` and/or `SERVICE_DEGRADED`? *(Regardless, backend will enforce `created_at < transfer.created_at AND subject_id <> :transferId` to prevent leakage and self-counting on retries.)*
2. **Low-history / `card1` → `senderId` proxy behavior:** In IEEE-CIS, `card1` groups many transactions/users per issuer bucket, whereas in our app `senderId` is one user who may only have 0–5 purchases in a demo. Please confirm in EDA / model card that low-history and cold-start buyers stay well-calibrated (no disproportionate false rejections or review floods for brand-new accounts).
3. **Non-US `billingCountry` / `billingRegion` mapping:** Our V3 examples use countries like `MA` alongside `US`. Please confirm in EDA how non-US inputs behave when mapped to `addr2` / `addr1` (`OTHER` bucket) so demo behavior is predictable.
4. **Mixed-cart tie-break & final category map:** Please confirm the deterministic tie-break (`max(unitPrice × quantity)`, then alphabetical `productCode`) and the final catalog category → `productCode` table (including `digital` / `gift-cards` → `C`).
5. **Formula ownership for `amount_vs_buyer_mean`:** Confirm `ml/ieee/preprocessing.py` computes `amount_vs_buyer_mean` from `amount` and `mean_amount` (leaving Java with only the 6 base aggregates).
6. **Optional-field nullability:** Confirm that leaving any of `cardNetwork`, `cardType`, `billingRegion`, `deviceInfo`, `deviceType`, or `billingCountry` as `null` is handled gracefully in serving (never returning `422`).

---

## 6. Next Step Once Confirmed

Once Role 4 and Role 5 confirm the points in §5, we will update `APPLICATION_UPGRADE_PLAN_V3.md` in one pass to reflect:
- `risk` schema `V3` index: `idx_decisions_sender_subject_created` on `(sender_id, subject_type, created_at)`.
- `itemsSummary[].productCode` validation & `digital`/`gift-cards` (`C`) catalog category.
- The 4 approved nullable `checkoutContext` fields + `buyerHistory` block (6 base aggregates) + `event_time = transfer.created_at`.
- Nested `MlPredictResponse` contract + `model_family = 'IEEE_CIS'` monitoring split + `/viz` `product_code` note.
