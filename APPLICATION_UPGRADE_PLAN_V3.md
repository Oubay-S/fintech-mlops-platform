# FinTech Risk Platform: V3 Upgrade Conception Plan
## E-Commerce Checkout, Hosted Payment Gateway & Custom Gateway Designer (IEEE-CIS Upgrade)

**Document type:** Focused Upgrade Specification (delta on top of V2.3)  
**Version:** 3.1 (incorporates frozen `IEEE_FEATURE_CONTRACT_V1.md` v1.0 agreed between Role 1 & Role 4)  
**Baseline reference:** [APPLICATION_CONCEPTION_PLAN V2.3.md](APPLICATION_CONCEPTION_PLAN%20V2.3.md) (preserved unchanged as the PaySim baseline)  
**Scope:** Application architecture, business logic, data design, API contracts, security, frontend UX structure, and ML serving *interface boundary* only. **ML model design, feature engineering, training, and calibration are owned separately by the ML team.**

> [!IMPORTANT]
> **Zero-Regression Guarantee.** Every addition in this plan is **additive**. Existing PaySim pipelines (`TRANSFER`, `CASH_OUT`, `payment_requests`, policy rules `R1`–`R6`, `StuckTransferReconciler` PaySim path, ledger invariants `I1`–`I3`, `Idempotency-Key`, RabbitMQ/HTTP outbox events, and existing endpoint payloads) must continue operating **without behavioral change**.

---

## Table of Contents

1. [Upgrade Summary](#1-upgrade-summary)
2. [Unified Product Vision & Scope Boundary](#2-unified-product-vision--scope-boundary)
3. [Architecture & Component Delta](#3-architecture--component-delta)
4. [Actors, Permissions & Public-Endpoint Threat Model](#4-actors-permissions--public-endpoint-threat-model)
5. [Domain Rules & Business Logic](#5-domain-rules--business-logic)
6. [Sequence Diagrams](#6-sequence-diagrams)
7. [Database Changes (Additive Flyway Migrations)](#7-database-changes-additive-flyway-migrations)
8. [API Endpoint Reference (Delta Only)](#8-api-endpoint-reference-delta-only)
9. [Messaging, Notifications & Audit Delta](#9-messaging-notifications--audit-delta)
10. [Risk ↔ Upcoming IEEE-CIS ML Serving Boundary Contract](#10-risk--upcoming-ieee-cis-ml-serving-boundary-contract)
11. [Frontend & Standalone E-Com Shop Design](#11-frontend--standalone-e-com-shop-design)
12. [Observability, Security & Infrastructure Delta](#12-observability-security--infrastructure-delta)
13. [Testing Strategy & Zero-Regression Criteria](#13-testing-strategy--zero-regression-criteria)
14. [Implementation Order & Cross-Role Handoffs](#14-implementation-order--cross-role-handoffs)

---

## 1. Upgrade Summary

This upgrade extends the FinTech Risk Platform with two product features backed by the upcoming **IEEE-CIS Fraud Detection** model, while preserving the platform as **one unified application**:

1. **Feature 1 — Standalone Lite E-Com Shop + Hosted Payment Gateway:** A separate simulated storefront on its own URL (`ecom-shop`) where a user adds products to a cart and checks out. Checkout redirects to our platform's **Hosted Payment Gateway**, where the user logs in with their existing platform account, reviews the order and wallet info, optionally enters non-sensitive checkout context fields, and clicks **Pay**. The click triggers the IEEE-CIS risk pipeline:
   - **Safe (`APPROVED`):** Payment completes, buyer wallet is debited, the static merchant wallet is credited, ledger & transaction history update on the main website.
   - **Fraud (`REJECTED`):** Payment is declined, hold is released, no money moves.
   - **Uncertain / Degraded (`PENDING_REVIEW`):** Funds remain held, payment is paused, a Fraud Analyst decides in the unified review queue, and the shop reflects the final outcome via polling.
2. **Feature 2 — Custom Payment Gateway Designer (Simulated Integration Studio):** Inside the main website, any logged-in `CUSTOMER` can design, customize, persist, and preview their own branded payment gateway (store name, slug, color, logo, description, simulated return URL, active toggle). It generates a realistic hosted link (`/pay/{slug}`), a simulated publishable key (`pk_test_...`), and copy-paste integration snippets so it feels like linking a real e-commerce store to our fraud-protected gateway — without requiring real third-party merchant hosting or merchant onboarding.

---

## 2. Unified Product Vision & Scope Boundary

### 2.1 One Application, Two Fraud Models

The new capabilities must feel like native features of **FinTech Risk Platform**, not a bolted-on side project:

| Capability | Fraud Model | Entry Point | Wallet Flow |
|---|---|---|---|
| Send Money (`TRANSFER`) | PaySim (existing, untouched) | Main Web App | Buyer → Customer wallet |
| Withdraw Cash (`CASH_OUT`) | PaySim (existing, untouched) | Main Web App | Customer → Seeded `AGENT` wallet |
| Payment Request | PaySim (existing, untouched) | Main Web App (2-min pop-up) | Payer → Requester wallet |
| **E-Com Checkout (`ECOM_PAYMENT`)** | **IEEE-CIS (new, behind adapter)** | External shop URL → Hosted Payment Gateway (`/checkout/{sessionId}`) | Buyer → Seeded `MERCHANT` wallet |
| **Custom Gateway Studio** | Showcases IEEE-CIS gateway | Main Web App (`/gateways`) → Shareable preview (`/pay/{slug}`) | Preview / simulated sandbox (optional test payment → static `MERCHANT` wallet) |

**Shared across both models:** Auth & RS256 JWT, Customer profiles, Wallets & append-only Ledger, Transaction History (with type badge/filter), Notifications & Mailpit emails, immutable Audit Trail, Fraud Analyst Review Queue (unified, with source/model filter), ML Analytics (model selector: PaySim vs. IEEE-CIS), Prometheus metrics, and Google Stitch design tokens.

### 2.2 In Scope (This Upgrade)
- Standalone `ecom-shop` React/Vite app (own container/port/URL).
- Hosted Payment Gateway pages (`/checkout/{sessionId}` and `/pay/{slug}`) on the main platform origin.
- Custom Payment Gateway Designer page (`/gateways`) inside the main platform app.
- Additive tables `payment_gateways` and `checkout_sessions` in `transaction-service`.
- New `TransferType.ECOM_PAYMENT`, seeded static demo store account (`Role.CUSTOMER`, `AccountKind.MERCHANT`), and checkout session APIs.
- Minor cross-service `AccountKind.MERCHANT` alignment: initialize `MERCHANT` wallets at `0.00` in `transaction-service` and exclude `MERCHANT` from P2P receiver lookup in `customer-service`.
- Dual-path routing inside `risk-service` (`TRANSFER`/`CASH_OUT` → existing PaySim client; `ECOM_PAYMENT` → new isolated IEEE-CIS client with stub mode).
- Scoped CORS and public route rules + rate limits on `api-gateway`.
- Unified updates to Transaction History, Analyst Review Queue, and ML Analytics views.
- Additive metrics, Docker Compose entry, and Kubernetes/Ingress updates.

### 2.3 Explicitly Out of Scope
- IEEE-CIS dataset exploration, feature engineering, training, calibration, or model serving internals (ML team scope).
- Real card processing, PCI compliance, real merchant payouts/settlements, multi-currency, inventory management, real external webhook delivery to user-owned servers, or API secret authentication for third-party merchants.
- Any modification to `TRANSFER`, `CASH_OUT`, `payment_requests`, or PaySim `R1`–`R6` behavior.
- Any work on or dependency on `origin/feat/frontend-design`.

---

## 3. Architecture & Component Delta

### 3.1 Updated Container Diagram (Changes Highlighted)

Only the components marked **`[NEW]`** or **`[EXTENDED]`** change. All other services remain untouched in core behavior.

```mermaid
graph LR
  User["User / Buyer"]
  Staff["Fraud Analyst / Admin"]

  subgraph ExternalDemo["SIMULATED EXTERNAL ORIGIN"]
    SHOP["[NEW] Lite E-Com Shop :3002<br/>React + Vite + Nginx<br/>Static catalog, localStorage cart"]
  end

  subgraph Platform["FINTECH RISK PLATFORM (Unified Origin)"]
    FE["[EXTENDED] Main Frontend :3000<br/>Google Stitch Design System<br/>+ Hosted Gateway + Studio"]
    GW["[EXTENDED] API Gateway :8080<br/>+ Scoped CORS + Public Routes<br/>+ Checkout Rate Limits"]
    AU["Auth :8081<br/>(unchanged)"]
    CU["Customer :8082<br/>(unchanged)"]
    TX["[EXTENDED] Transaction :8083<br/>+ checkout & gateway modules<br/>+ ECOM_PAYMENT type"]
    RK["[EXTENDED] Risk :8084<br/>+ ECOM_PAYMENT routing<br/>+ isolated IEEE-CIS client"]
    NO["[EXTENDED] Notification :8085<br/>+ optional e-com labels"]
    AD["[EXTENDED] Audit :8086<br/>+ gateway config events"]
    PG[("PostgreSQL<br/>transaction: +2 tables<br/>risk: +1 nullable col")]
  end

  subgraph ML["ML SERVING BOUNDARY"]
    ML1(["PaySim Serving :8000<br/>(unchanged)"])
    ML2(["[NEW / STUB] IEEE-CIS Serving<br/>(URL configurable, separate CB)"])
  end

  User -->|"Browse & Cart"| SHOP
  SHOP -->|"1. POST /checkout-sessions (CORS)"| GW
  SHOP -->|"2. Redirect to /checkout/{sessionId}"| FE
  SHOP -.->|"Poll GET /checkout-sessions/{id}"| GW
  User -->|"Login, Pay, Design Gateways"| FE
  Staff -->|"Unified Queue & Analytics"| FE
  FE <-->|"REST (SameSite=Strict intact)"| GW
  GW --> AU & CU & TX & RK & NO & AD
  TX -->|"PaySim & ECOM decision req"| RK
  TX <--> PG
  RK <--> PG
  RK -->|"TRANSFER / CASH_OUT"| ML1
  RK -->|"ECOM_PAYMENT"| ML2
```

### 3.2 Why Hosted Redirect Preserves Existing Security
In [AuthController.java](services/auth-service/src/main/java/com/fintech/auth/controller/AuthController.java#L101-L105), `refresh_token` is issued with `SameSite=Strict`. Keeping the **Hosted Payment Gateway** (`/checkout/{sessionId}` and `/pay/{slug}`) on the **same origin as the main React app** ensures:
- Zero changes to `auth-service` or cookie `SameSite` policy.
- User credentials and JWTs **never** touch the external `ecom-shop` origin.
- If the user is already logged in on the main website in the same browser, the Hosted Payment Gateway recognizes their session smoothly; otherwise, it shows the platform's standard login form inline and resumes checkout immediately after sign-in.

### 3.3 Why Modules Inside `transaction-service` (No 8th Microservice)
Adding `com.fintech.transaction.checkout` and `com.fintech.transaction.gateway` inside `transaction-service`:
- Reuses `WalletService` locking, `TransferTxService` 2-phase `Tx1`→Risk→`Tx2`, `IdempotencyService`, `OutboxService`, and `RiskClient` with zero extra network hops or distributed transactions.
- Requires no new DB schema, Kubernetes Deployment, service client credentials, or CI Docker image for Java services.
- Keeps PaySim classes untouched except for the strictly scoped `ECOM_PAYMENT` enum branch and `StuckTransferReconciler` dispatch.

---

## 4. Actors, Permissions & Public-Endpoint Threat Model

### 4.1 No New Roles Needed
Existing roles (`CUSTOMER`, `ANALYST`, `ADMIN`, `SERVICE`) remain unchanged. `AccountKind.MERCHANT` already exists in `auth-service`, `customer-service`, and `transaction-service` — we simply reuse it for the **single seeded static demo merchant account**:

| Account | Role | `account_kind` | Wallet Initial Balance | UI Login |
|---|---|---|---|---|
| Regular buyer / gateway creator (`CUSTOMER`) | `CUSTOMER` | `PERSONAL` (default) | `1,000,000.00` (existing) | Yes |
| Static E-Com Demo Store receiver | `CUSTOMER` | `MERCHANT` | `0.00` (new config key) | No (seeded system account, disabled or unused credentials) |
| Fraud Analyst | `ANALYST` | — | None | Yes (reviews both PaySim & IEEE-CIS cases) |
| Administrator | `ADMIN` | — | None | Yes (read-only queue, audit, ledger verify) |

**Terminology rule:** All human end users — both buyers and users creating custom gateways in Feature 2 — are referred to as **`CUSTOMER`**. `AccountKind.MERCHANT` is reserved in this upgrade for the **single seeded static demo store receiver** (`ecom-demo-merchant`). Feature 2 is open to every `CUSTOMER` so any user can demo designing custom payment gateways without extra registration friction.

#### Cross-Service `AccountKind.MERCHANT` Alignment

`AccountKind.MERCHANT` already exists across `auth-service`, `customer-service`, and `transaction-service`, with two small alignments required to keep all services consistent and avoid accidental P2P transfers to the demo store:

| Service | Current State | Required Alignment (Additive) |
|---|---|---|
| `auth-service` | `AccountKind` = `PERSONAL`, `MERCHANT`; `Role` stays `CUSTOMER`; no extra permissions; not in JWT | No change required. |
| `customer-service` | `AccountKind` = `PERSONAL`, `MERCHANT`, `AGENT`; `lookupReceiver` only blocks `AGENT` | Exclude `AccountKind.MERCHANT` in `CustomerService.lookupReceiver` (same rule as `AGENT`) so P2P lookup never returns the demo store account. |
| `transaction-service` | `AccountKind` = `PERSONAL`, `MERCHANT`, `AGENT`; `WalletService` line 213 currently initializes `MERCHANT` at `1,000,000.00` | Branch `WalletService` line 213 so `MERCHANT` uses `app.wallet.initial-balance.merchant` (`0.00`), matching `AGENT`. Optionally block `MERCHANT` from `payment_requests` and direct `TRANSFER` receivers (keeping `PERSONAL` behavior unchanged). |
| `risk` / `notification` / `audit` | Do not branch on `AccountKind` | No change required. |

### 4.2 Permission Matrix (Delta Only)

| Capability | Public (no JWT) | `CUSTOMER` | `ANALYST` | `ADMIN` | `SERVICE` |
|---|:-:|:-:|:-:|:-:|:-:|
| `POST /checkout-sessions` (create shop session) | ✔ (rate-limited) | ✔ | | | |
| `GET /checkout-sessions/{id}` (sanitized status) | ✔ (rate-limited, opaque UUID) | ✔ | | | |
| `POST /checkout-sessions/{id}/cancel` | ✔ (session-token match) | ✔ (owner) | | | |
| `POST /checkout-sessions/{id}/pay` | | ✔ | | | |
| `GET /public/payment-gateways/{slug}` (branding only) | ✔ (rate-limited) | ✔ | ✔ | ✔ | |
| CRUD `/payment-gateways/**` (own custom gateways) | | ✔ (own only) | | | |
| View & decide `ECOM_PAYMENT` review cases | | | ✔ | read-only | |
| View IEEE-CIS ML Analytics | | | ✔ | ✔ | |

### 4.3 Public-Endpoint Threat Model (Browser-Only Shop)

Because the standalone shop is frontend-only, it **cannot hold a secret API key**. Any value bundled in browser JS is public. The upgrade compensates with strict server-side invariants:

| Risk | Mitigation |
|---|---|
| Arbitrary receiver redirection / fund theft | `POST /checkout-sessions` **never** accepts a `receiverId`. The server always resolves the receiver to the configured static `MERCHANT` account ID (`app.ecom.merchant-user-id`). |
| Open redirect / `javascript:` XSS via `returnUrl` | `returnUrl` is validated strictly: `http`/`https` only, and its origin must match `app.ecom.allowed-return-origins` (e.g., `http://localhost:3002`, K8s shop origin). Stored custom gateway `returnUrl` is validated as `http`/`https` and **never auto-navigated** without user visibility in sandbox mode. |
| Malicious `logoUrl` / CSS injection in custom gateway branding | `accentColor` validated against strict hex regex `^#[0-9A-Fa-f]{6}$`. `logoUrl` validated as `https://` (or `http://` in dev) with no `data:`/`javascript:` schemes. Text fields (`storeName`, `description`) rendered as plain escaped React text (never `dangerouslySetInnerHTML`). |
| Abuse / session flooding | Gateway IP rate limiting on `POST /checkout-sessions`, `GET /checkout-sessions/{id}`, and `GET /public/payment-gateways/{slug}`. Expired sessions cleaned up automatically. |
| Status enumeration / PII leakage | Checkout session IDs are random UUIDv4. Public `GET /checkout-sessions/{id}` returns **only** non-sensitive order summary and neutral payment status (`AWAITING_PAYMENT`, `PROCESSING`, `PAID`, `DECLINED`, `UNDER_REVIEW`, `EXPIRED`, `CANCELLED`) — **never** buyer email, username, balance, or ML score. |
| CSRF / cancel hijacking | Cancelling a session unauthenticated requires a short random `cancel_token` returned only to the session creator at `POST /checkout-sessions`, or an authenticated buyer matching `payer_id`. |
| Staff account paying at checkout | `POST /checkout-sessions/{id}/pay` rejects `ANALYST`/`ADMIN` with `403 FORBIDDEN` and a clear UI message ("Staff accounts have no wallet and cannot make payments"). |
| Self-purchase | If `buyerId == merchantUserId`, rejected before `Tx1` / ML call (`422 INVALID_STATE_TRANSITION`). |

---

## 5. Domain Rules & Business Logic

### 5.1 New `TransferType.ECOM_PAYMENT` & Ledger Preservation

Add a single enum value to [TransferType.java](services/transaction-service/src/main/java/com/fintech/transaction/domain/TransferType.java):

```java
public enum TransferType {
    TRANSFER,
    CASH_OUT,
    ECOM_PAYMENT
}
```

**Strict isolation rules in `transaction-service`:**
- Existing `POST /transfers` **rejects** `type = ECOM_PAYMENT` (`422 VALIDATION_FAILED` or `INVALID_RECEIVER_KIND`): `ECOM_PAYMENT` transfers can **only** be initiated through `POST /checkout-sessions/{id}/pay`.
- Existing `TRANSFER` and `CASH_OUT` validation rules in `TransferTxService` remain untouched.
- For `ECOM_PAYMENT`, `TransferTxService` verifies `lockedReceiver.getOwnerKind() == AccountKind.MERCHANT` (and `lockedSender.getOwnerKind() != AccountKind.AGENT`).
- Money movement uses the exact same `Tx1` (`HOLD`) → Risk outside DB tx → `Tx2` (`RELEASE` + `DEBIT` buyer + `CREDIT` merchant, or `RELEASE` on reject, or keep hold on `PENDING_REVIEW`).
- Ledger invariants **I1, I2, I3** and `GET /admin/ledger/verify` require **zero formula changes**.
- **Initial wallet balance for `MERCHANT`:** Update [WalletService.java](services/transaction-service/src/main/java/com/fintech/transaction/service/WalletService.java#L203-L213) to read `app.wallet.initial-balance.merchant: 0.00` (matching `agent: 0.00`) instead of falling through to `customerInitialBalance` (`1,000,000.00`), so `Σ(all balances) = Σ(all TOPUP entries)` holds cleanly from a zero starting balance.
- **Retail price scale:** Existing customer wallets hold `1,000,000.00` (PaySim scale), while e-com products use realistic retail prices (e.g., `$19.99`–`$2,499.00`). Both use `DECIMAL(19,2)` / `BigDecimal` in the single configured global currency (`app.currency`), with no currency conversion layer.

### 5.2 Checkout Session Lifecycle

```mermaid
stateDiagram-v2
  [*] --> AWAITING_PAYMENT: POST /checkout-sessions (TTL 15 min)
  AWAITING_PAYMENT --> CANCELLED: User/shop cancels
  AWAITING_PAYMENT --> EXPIRED: 15 min elapsed without payment
  AWAITING_PAYMENT --> PROCESSING: Buyer clicks Pay (Tx1 hold created)
  PROCESSING --> PAID: IEEE-CIS policy = APPROVED
  PROCESSING --> DECLINED: IEEE-CIS policy = REJECTED
  PROCESSING --> UNDER_REVIEW: IEEE-CIS policy = PENDING_REVIEW
  UNDER_REVIEW --> PAID: Fraud Analyst approves
  UNDER_REVIEW --> DECLINED: Fraud Analyst rejects
  UNDER_REVIEW --> DECLINED: Review SLA expired (24h default)
  PAID --> [*]
  DECLINED --> [*]
  CANCELLED --> [*]
  EXPIRED --> [*]
```

**Rules:**
- **Session TTL:** `app.ecom.session-ttl` (default **15 minutes**). Once a buyer clicks Pay and `Tx1` creates a linked transfer (`PROCESSING` or `UNDER_REVIEW`), **the session does not expire** — its lifecycle is driven by the linked transfer (up to the review SLA, default **24 hours**, configurable).
- **Single-payment lock (idempotency + concurrency):**
  - `POST /checkout-sessions/{id}/pay` requires an `Idempotency-Key` header (UUID) via existing `IdempotencyService`.
  - Inside `Tx1`, the `checkout_sessions` row is locked (`SELECT ... FOR UPDATE`). Payment is only allowed when `status == AWAITING_PAYMENT` and `now < expires_at` (otherwise `409 REQUEST_EXPIRED` or `409 INVALID_STATE_TRANSITION`).
  - Once linked to a `transfer_id`, `checkout_sessions.transfer_id` is immutable and unique.
- **Pre-ML balance failure:** If `available < amount` at Pay time, `Tx1` fails with `422 INSUFFICIENT_FUNDS`, **ML is NOT called**, no transfer is created, and the session remains `AWAITING_PAYMENT` so the user can retry (e.g. after topping up) until the TTL expires.
- **Single source of truth for status synchronization:** Whenever `TransferTxService.executeTx2(...)` or `TransferTxService.applyReviewOutcome(...)` updates a transfer whose `type == ECOM_PAYMENT`, it updates the linked `checkout_sessions.status` **in the same DB transaction** (`COMPLETED → PAID`, `REJECTED → DECLINED`, `PENDING_REVIEW → UNDER_REVIEW`). Zero race conditions, zero lost callbacks!
- **Expiry job:** A scheduled job (`CheckoutSessionExpiryJob`, every 30 s) marks `AWAITING_PAYMENT` rows past `expires_at` as `EXPIRED`. Server-side checks still enforce expiry immediately on read/pay.

### 5.3 Feature 1 — Lite E-Com Shop & Hosted Payment Gateway Flow

1. User visits the **standalone shop URL** (e.g. `http://localhost:3002`), browses the static catalog, adds items to their cart (stored in `localStorage`), and clicks **Checkout**.
2. Shop calls `POST /checkout-sessions` with:
   - `items`: `[{ sku, name, category, productCode, unitPrice, quantity }]` (server recomputes `totalAmount = Σ(unitPrice × quantity)` to avoid trusting client totals and validates `productCode ∈ {W, C, R, H, S}` or derives it from the allowed category map; see §10.1)
   - `returnUrl`: shop order status URL (validated against allowlist)
   - `merchantRef`: client-generated order label (e.g., `ORD-2027-4821`)
   - `gatewaySlug` *(optional)*: defaults to the seeded `demo-store` gateway if omitted.
3. Server creates `checkout_sessions` (`AWAITING_PAYMENT`, `merchant_id = app.ecom.merchant-user-id`, `cancel_token`), returns `{ sessionId, checkoutUrl, cancelToken, expiresAt, serverTime }`.
4. Shop redirects browser to `checkoutUrl` (on the main platform origin, e.g. `http://localhost:3000/checkout/{sessionId}`).
5. On the **Hosted Payment Gateway**:
   - Displays store branding (from the gateway config), itemized order summary, total amount, and countdown timer (`expiresAt` vs `serverTime`).
   - If not logged in → renders the platform's standard login/register prompt inline (same Auth service, zero redirect loop).
   - Once logged in as `CUSTOMER` → shows buyer account summary (masked name / username, available balance, wallet status) + **optional nullable checkout context fields** (billing email prefilled for domain extraction, `billingCountry`, `billingRegion`, `deviceType`, constrained OS dropdown `deviceInfo`, and clearly labeled simulated `cardNetwork` / `cardType` metadata — wallet-only debit, zero PAN/CVV/expiry; see §10.1).
   - Clicking **Pay `<amount>`** sends `POST /checkout-sessions/{id}/pay` with a fresh `Idempotency-Key`.
6. **Outcome screen** (shown on the gateway before returning to the shop — never an abrupt flash-redirect):
   - Shows neutral result (`Payment completed`, `Payment declined`, or `Payment under security review — funds reserved`), transaction reference, and a **"Return to `<Store Name>`"** button (plus an optional 5-second auto-return countdown toggleable by the user).
   - Redirects back to `{returnUrl}?sessionId={sessionId}`.
7. **Shop Order Status page:**
   - Reads `sessionId` from the URL, fetches `GET /checkout-sessions/{id}`, and renders `Order Confirmed` (`PAID`), `Payment Declined` (`DECLINED`), or `Verifying Payment` (`UNDER_REVIEW`, polling every 5 s until a Fraud Analyst resolves it or the review SLA expires).
   - If `PAID`, shop clears the local cart. If `DECLINED`, shop keeps the cart items so the buyer can inspect or start a new checkout.

### 5.4 Feature 2 — Custom Payment Gateway Designer (Simulated Integration Studio)

Accessible at `/gateways` for any logged-in `CUSTOMER`. Persisted in `payment_gateways`, clearly labeled as a **simulated merchant integration studio**:

| Field | Rule |
|---|---|
| `name` | Internal label (3–80 chars) |
| `storeName` | Public checkout header name (2–80 chars) |
| `slug` | Unique URL identifier (`^[a-z0-9-]{3,48}$`), auto-suggested from `storeName` and editable; reserved slugs (`demo-store`, `admin`, `api`, `checkout`) disallowed for users |
| `description` | Optional short subtitle shown on checkout (≤ 240 chars) |
| `accentColor` | Hex color `#RRGGBB` (default from Google Stitch primary token) |
| `logoUrl` | Optional `http(s)://` image URL |
| `returnUrl` | Simulated merchant return URL (`http(s)://`, stored for preview & snippet generation) |
| `sampleAmount` | Optional preset amount shown in the sandbox preview (e.g., `149.99`, must be `> 0` if set) |
| `enabled` | Active / paused toggle (disabled gateways show "Checkout link paused" on `/pay/{slug}`) |
| `simulatedPublicKey` | Server-generated display identifier (`pk_test_<16 chars>`), **non-secret**, clearly labeled *Demo / Simulated* |

**What the user gets after saving:**
1. **Shareable Hosted Link:** `{platformOrigin}/pay/{slug}` — copy button + "Open Preview" button.
2. **Live Split Preview:** Real-time preview inside the studio mirroring the exact Hosted Payment Gateway UI.
3. **Simulated Integration Panel ("Connect to your shop"):**
   - Copyable HTML "Pay with FinTech Risk" button snippet.
   - Copyable sample `curl` / `fetch` snippet showing how a store would call `POST /checkout-sessions` with `gatewaySlug: "{slug}"`.
   - Clear badge: *"Simulated integration — no live external webhook or secret key required."*
4. **Opening `/pay/{slug}` directly:**
   - Loads branding from `GET /public/payment-gateways/{slug}`.
   - Renders the authentic branded Hosted Payment Gateway with the store's `sampleAmount` (or an editable test amount) and a *"Preview / Sandbox"* badge.
   - Offers a **"Simulate Test Checkout"** button that creates a checkout session tied to that gateway's `slug` and the **static seeded demo merchant wallet** — so even custom-designed links can be clicked through end-to-end against the real IEEE-CIS fraud flow with zero merchant payout complexity!

### 5.5 Risk Decision Policy for `ECOM_PAYMENT` (Policy `E1`–`E5`)

Evaluated inside `risk-service` **only** when `subjectType == ECOM_PAYMENT`. PaySim rules `R1`–`R6` remain completely untouched for `TRANSFER` / `CASH_OUT`.

| Order | Condition | Decision | Reason Code |
|---|---|---|---|
| **E1** | Buyer or merchant account status ≠ `ACTIVE` | `REJECTED` | `ACCOUNT_RESTRICTED` |
| **E2** | IEEE-CIS ML endpoint unavailable, timeout, circuit open, stub mode unavailable, or invalid response | `PENDING_REVIEW`, `degraded=true` | `SERVICE_DEGRADED` |
| **E3** | Prediction set = `{fraud}` | `REJECTED` | `MODEL_HIGH_RISK` |
| **E4** | Prediction set = `{legit, fraud}` or empty | `PENDING_REVIEW` | `MODEL_UNCERTAIN` |
| **E5** | Prediction set = `{legit}` | `APPROVED` | none |

> [!IMPORTANT]
> **No R5 near-drain rule.** Unlike PaySim account-drain transfers, an e-commerce purchase should **not** be sent to human review solely because it uses ≥ 95% of the wallet balance. (If the ML team later requests a checkout-specific business threshold rule, it can be added cleanly as a policy property without affecting PaySim.)

**Queue & SLA behavior:**
- `ECOM_PAYMENT` `PENDING_REVIEW` cases enter the **same unified `review_cases` table** and analyst workbench as PaySim cases.
- **Overload protection (reused):** Respects `risk.review.max-open` backpressure (`503 TEMPORARILY_UNAVAILABLE`; `transaction-service` cleanly releases the `Tx1` hold without leaving funds stuck).
- **Default SLA:** `24 hours` (existing `risk.review.expiry`, optionally overridable later via `app.risk.review.ecom-expiry`).
- **Four-eyes & audit:** Same immutable reason (≥ 10 chars), claim/release, and `case_access_log` audit trail.
- **Priority:** For `ECOM_PAYMENT`, priority can default to amount-based or `MEDIUM` when `balance_ratio` isn't used as a rule trigger (to be tuned cleanly once IEEE-CIS scoring contract is finalized).

### 5.6 Stuck-Transfer Recovery (`StuckTransferReconciler`)
In [StuckTransferReconciler.java](services/transaction-service/src/main/java/com/fintech/transaction/job/StuckTransferReconciler.java):
- When `transfer.getType() != ECOM_PAYMENT`: **exact existing PaySim code path runs unchanged**.
- When `transfer.getType() == ECOM_PAYMENT`: loads the linked `checkout_sessions` row (its `checkout_context_json` + pre-hold balance snapshots from `Tx1`) and calls the IEEE-CIS decision path on `risk-service` (still idempotent per `transferId`).
- `ReviewOutcomePoller` in `risk-service` requires **zero change**: it already posts `POST /internal/transfers/{id}/review-outcome`, and `TransferTxService.applyReviewOutcome(...)` updates the linked `checkout_sessions.status` inside the same transaction.

### 5.7 Neutral Messages Shown to Buyer & E-Com Shop

Same privacy invariant as V2.3: **never expose probability, uncertainty set, model name, or rule code** to customers or the public shop.

| Transfer Status | Checkout Session Status | Buyer Message (Gateway) | Shop Order Message |
|---|---|---|---|
| — | `AWAITING_PAYMENT` | "Review your order and confirm payment." | "Waiting for payment..." |
| `PROCESSING` | `PROCESSING` | "Verifying your payment..." | "Processing payment..." |
| `COMPLETED` | `PAID` | "Payment completed." | "Order confirmed! Thank you for your purchase." |
| `REJECTED` | `DECLINED` | "This payment was declined for security reasons." | "Payment was declined. No funds were charged." |
| `PENDING_REVIEW` | `UNDER_REVIEW` | "Your payment is under security review. You'll be notified once verified (usually within 24 hours). Funds are reserved." | "Payment under security verification. This page updates automatically." |
| — | `EXPIRED` | "This checkout session has expired. Please return to the store." | "Checkout expired. Your cart is still saved." |
| — | `CANCELLED` | "Checkout cancelled." | "Order cancelled. No funds were charged." |

---

## 6. Sequence Diagrams

### 6.1 E-Com Shop Checkout → Hosted Payment Gateway → Pay (3 Outcomes)

```mermaid
sequenceDiagram
  actor U as Buyer
  participant SH as E-Com Shop (:3002)
  participant FE as Main Frontend / Gateway (:3000)
  participant GW as API Gateway (:8080)
  participant TX as Transaction (:8083)
  participant RK as Risk (:8084)
  participant ML as IEEE-CIS Serving (or Stub)

  U->>SH: Add items to cart, click Checkout
  SH->>GW: POST /checkout-sessions (items, returnUrl, gatewaySlug?)
  GW->>TX: Forward (IP rate limit + CORS)
  TX->>TX: Recompute total, validate returnUrl, resolve static MERCHANT wallet
  TX-->>SH: 201 { sessionId, checkoutUrl, cancelToken, expiresAt }
  SH->>FE: Browser redirect -> /checkout/{sessionId}

  FE->>GW: GET /checkout-sessions/{sessionId}
  GW->>TX: Return sanitized order summary + gateway branding
  alt Not logged in
    U->>FE: Login with existing platform account
    FE->>GW: POST /auth/login (SameSite=Strict cookie intact)
  end
  U->>FE: Review order & wallet + optional context, click Pay
  FE->>GW: POST /checkout-sessions/{id}/pay (JWT + Idempotency-Key)
  GW->>TX: Forward
  TX->>TX: Tx1: lock session + wallets asc, check balance, HOLD, insert transfer ECOM_PAYMENT (PROCESSING), commit
  TX->>RK: POST /internal/decisions/ecom (outside DB tx)
  RK->>ML: POST /predict (isolated CB, timeout)
  ML-->>RK: { probability, uncertainty, prediction_set, ... }
  RK->>RK: Apply policy E1-E5, store decision (subject_type=ECOM_PAYMENT)
  opt decision = PENDING_REVIEW
    RK->>RK: Create unified review_case + evidence snapshot
  end
  RK-->>TX: DecisionResponse
  TX->>TX: Tx2: update transfer + ledger + checkout_sessions.status + outbox (1 DB tx)
  TX-->>FE: 200 Payment result (neutral message, no scores)
  FE->>U: Show result screen (Approved / Declined / Under Review)
  U->>SH: Redirect back -> {returnUrl}?sessionId={id}
```

### 6.2 Human Review Resolution & Shop Status Polling

```mermaid
sequenceDiagram
  actor A as Fraud Analyst
  actor U as Buyer (on Shop tab)
  participant SH as E-Com Shop (:3002)
  participant FE as Main Frontend (:3000)
  participant RK as Risk (:8084)
  participant TX as Transaction (:8083)

  Note over U,SH: Order page shows UNDER_REVIEW, polling every 5 s
  SH->>TX: GET /checkout-sessions/{id} (via Gateway)
  TX-->>SH: { status: UNDER_REVIEW }

  A->>FE: Open unified Review Queue (filter: ECOM_PAYMENT)
  FE->>RK: GET /risk/cases/{caseId} (audited view)
  RK-->>FE: Evidence snapshot (order summary, buyer/merchant, IEEE-CIS output)
  A->>FE: Approve or Reject (reason >= 10 chars)
  FE->>RK: POST /risk/cases/{caseId}/decision
  RK->>RK: Persist immutable decision + review_outcome_outbox (1 DB tx)
  RK-)TX: POST /internal/transfers/{id}/review-outcome (poller)
  TX->>TX: Tx: RELEASE (+ DEBIT/CREDIT if approved), update transfer + checkout_sessions.status + outbox

  SH->>TX: Next poll GET /checkout-sessions/{id}
  TX-->>SH: { status: PAID | DECLINED }
  SH->>U: Update UI -> Order Confirmed (clear cart) or Declined
```

### 6.3 Custom Payment Gateway Creation & Branded Preview (`/pay/{slug}`)

```mermaid
sequenceDiagram
  actor U as Customer
  participant FE as Main Frontend (:3000)
  participant GW as API Gateway (:8080)
  participant TX as Transaction (:8083)

  U->>FE: Open /gateways, customize name/slug/color/logo/returnUrl
  FE->>GW: POST /payment-gateways (JWT)
  GW->>TX: Validate slug/hex/URL, generate pk_test_..., save row
  TX-->>FE: 201 Gateway config + /pay/{slug} + snippet data
  U->>FE: Open /pay/{slug} (shareable link or preview button)
  FE->>GW: GET /public/payment-gateways/{slug}
  TX-->>FE: Public branding (storeName, accentColor, logoUrl, description, sampleAmount)
  opt User clicks "Simulate Test Checkout"
    FE->>GW: POST /checkout-sessions (gatewaySlug={slug}, sampleAmount)
    GW->>TX: Create session -> static MERCHANT wallet -> normal /checkout/{sessionId} flow
  end
```

---

## 7. Database Changes (Additive Flyway Migrations)

No existing table columns, types, or constraints are dropped or modified.

### 7.1 `transaction` Schema — `V4__ecom_checkout_and_gateways.sql`

```sql
-- 1. Custom (and default demo) payment gateway configurations (Feature 2 + Feature 1 branding)
CREATE TABLE IF NOT EXISTS payment_gateways (
    id UUID PRIMARY KEY,
    owner_user_id UUID,                           -- NULL only for seeded platform default 'demo-store'
    slug VARCHAR(48) NOT NULL UNIQUE,
    name VARCHAR(80) NOT NULL,
    store_name VARCHAR(80) NOT NULL,
    description VARCHAR(240),
    accent_color VARCHAR(7) NOT NULL DEFAULT '#2563EB',
    logo_url VARCHAR(500),
    return_url VARCHAR(500),                      -- Simulated merchant return URL
    sample_amount NUMERIC(19, 2) CHECK (sample_amount IS NULL OR sample_amount > 0),
    simulated_public_key VARCHAR(40) NOT NULL UNIQUE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    is_system_default BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_payment_gateways_owner ON payment_gateways(owner_user_id);

-- 2. E-commerce checkout sessions (links external shop / preview link to a single ECOM_PAYMENT transfer)
CREATE TABLE IF NOT EXISTS checkout_sessions (
    id UUID PRIMARY KEY,
    merchant_user_id UUID NOT NULL,               -- Always resolved server-side to static demo MERCHANT
    gateway_id UUID REFERENCES payment_gateways(id),
    buyer_user_id UUID,                           -- Populated once buyer initiates Pay
    transfer_id UUID UNIQUE REFERENCES transfers(id),
    merchant_ref VARCHAR(64),                     -- Display order reference from shop (e.g. ORD-2027-4821)
    amount NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    items_json TEXT NOT NULL,                     -- JSON array of { sku, name, category, productCode, unitPrice, quantity }
    return_url VARCHAR(500) NOT NULL,             -- Validated against app.ecom.allowed-return-origins
    cancel_token_hash VARCHAR(64) NOT NULL,       -- SHA-256 hash of random token returned on creation
    checkout_context_json TEXT,                   -- Optional nullable context captured at Pay (contract v1.0)
    status VARCHAR(32) NOT NULL,                  -- AWAITING_PAYMENT | PROCESSING | PAID | DECLINED | UNDER_REVIEW | EXPIRED | CANCELLED
    source VARCHAR(32) NOT NULL DEFAULT 'SHOP',   -- SHOP | GATEWAY_PREVIEW
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_checkout_sessions_status_expires ON checkout_sessions(status, expires_at);
CREATE INDEX IF NOT EXISTS idx_checkout_sessions_buyer ON checkout_sessions(buyer_user_id, created_at DESC);
```

> **Note:** Putting `transfer_id UNIQUE REFERENCES transfers(id)` on `checkout_sessions` leaves the existing `transfers` table schema **100% untouched**.

### 7.2 `risk` Schema — `V3__ecom_decision_context.sql`

The existing `risk.decisions` table ([V1__init_risk_schema.sql](services/risk-service/src/main/resources/db/migration/V1__init_risk_schema.sql)) **already has**:
- `subject_type VARCHAR(32) NOT NULL DEFAULT 'TRANSFER'` (`'ECOM_PAYMENT'` for e-commerce)
- `transfer_type VARCHAR(32) NOT NULL` (`'ECOM_PAYMENT'` for e-commerce)
- `sender_id UUID NOT NULL`, `amount NUMERIC(19,2)`, `created_at TIMESTAMPTZ` (reused directly for `buyerHistory` aggregates — no cross-service call needed)
- `ml_model_name VARCHAR(128)` (distinguishes PaySim vs. IEEE-CIS)
- `features_json TEXT NOT NULL` (stores the serialized payload sent to ML, including the 4 optional nullable `checkoutContext` fields — **zero extra columns needed**)
- `balance_ratio NUMERIC(10, 6)` (nullable — `NULL` for `ECOM_PAYMENT`)

Additive changes (one column + two indexes):

```sql
ALTER TABLE decisions
    ADD COLUMN IF NOT EXISTS model_family VARCHAR(32) NOT NULL DEFAULT 'PAYSIM';

CREATE INDEX IF NOT EXISTS idx_decisions_subject_model
    ON decisions(subject_type, model_family, created_at DESC);

-- Supports point-in-time buyerHistory queries (6 base aggregates for ECOM_PAYMENT)
CREATE INDEX IF NOT EXISTS idx_decisions_sender_subject_created
    ON decisions(sender_id, subject_type, created_at DESC);
```

No breaking change to any existing row (`DEFAULT 'PAYSIM'`). Optional JSON-scan history features (`device_info_tx_count`, `region_change_flag`) are **excluded from v1**, so no extra indexed columns are needed.

### 7.3 Seed Data (Idempotent Startup Seeder)
- **Static Merchant Account** (`ecom-demo-merchant`): Created idempotently via config-driven seed script/bootstrap (same mechanism as the first `ADMIN` and cash `AGENT` accounts) with `role = CUSTOMER`, `account_kind = MERCHANT`, `email = merchant-demo@fintech.local`, `wallet.balance = 0.00`.
- **Default Gateway (`demo-store`):** Seeded idempotently in `payment_gateways` with `is_system_default = true`, `owner_user_id = NULL`, `slug = 'demo-store'`, `store_name = 'NovaTech Demo Store'` (configurable via `app.ecom.default-gateway.*`).

---

## 8. API Endpoint Reference (Delta Only)

All external endpoints are exposed through `api-gateway` (supports `/api/v1/**` prefix stripping as existing).

### 8.1 Public Routes & Scoped CORS (`api-gateway`)

Add **only** these routes to `GatewaySecurityConfig.java` `permitAll()`:
- `POST /checkout-sessions`
- `GET /checkout-sessions/{id}`
- `POST /checkout-sessions/{id}/cancel`
- `GET /public/payment-gateways/{slug}`

**Scoped CORS configuration** (WebFlux `CorsConfigurationSource` on `api-gateway`):
- Applied **only** to `/checkout-sessions/**` (GET/POST/OPTIONS on public paths) and `/public/payment-gateways/**` (GET/OPTIONS).
- `allowedOrigins` loaded from `app.gateway.ecom-allowed-origins` (e.g., `http://localhost:3002` locally, K8s shop origin in prod) — **never `*` with credentials**.
- `allowCredentials = false` on cross-origin shop calls (the shop never sends cookies or JWTs).

**New Rate Limits (Bucket4j on `api-gateway`):**

| Endpoint | Limit | Window |
|---|---|---|
| `POST /checkout-sessions` | 20 requests | 1 min per IP |
| `GET /checkout-sessions/{id}` | 60 requests | 1 min per IP (supports 5 s polling) |
| `GET /public/payment-gateways/{slug}` | 60 requests | 1 min per IP |
| `POST /payment-gateways` | 10 requests | 1 min per user |

### 8.2 Checkout Session Endpoints (`transaction-service`)

| Method | Path | Auth | Purpose |
|---|---|---|---|
| `POST` | `/checkout-sessions` | Public | Create session from shop cart (or gateway preview). Validates `items`, recomputes `amount`, validates `returnUrl` origin, forces static `MERCHANT` wallet. Returns `{ sessionId, checkoutUrl, cancelToken, expiresAt, serverTime, status }`. |
| `GET` | `/checkout-sessions/{id}` | Public | Sanitized order status & gateway branding (no buyer PII, no ML scores). Includes `expiresAt`, `serverTime`, `merchantRef`, `amount`, `items`, `gateway`, `status`, `neutralMessage`, `returnUrl`. |
| `POST` | `/checkout-sessions/{id}/cancel` | Public (`X-Cancel-Token`) or Buyer JWT | Cancel an `AWAITING_PAYMENT` session. |
| `POST` | `/checkout-sessions/{id}/pay` | `CUSTOMER` + `Idempotency-Key` | Execute payment for the session. Accepts optional nullable `checkoutContext` JSON object per `IEEE_FEATURE_CONTRACT_V1.md` v1.0 (§10.1). Rejects staff accounts, self-purchase, expired/non-pending sessions, and insufficient funds before calling ML. Returns neutral outcome + `transferId`. |
| `GET` | `/checkout-sessions/mine` | `CUSTOMER` | Optional paginated list of the logged-in buyer's checkout purchases (for convenience; purchases also appear directly in existing `GET /transfers`). |

### 8.3 Custom Payment Gateway Endpoints (`transaction-service`)

| Method | Path | Auth | Purpose |
|---|---|---|---|
| `GET` | `/public/payment-gateways/{slug}` | Public | Returns public branding fields only (`slug`, `storeName`, `description`, `accentColor`, `logoUrl`, `sampleAmount`, `enabled`, `simulatedPublicKey` excluded or masked). `404` if unknown. |
| `GET` | `/payment-gateways` | `CUSTOMER` | List gateways owned by the authenticated user. |
| `POST` | `/payment-gateways` | `CUSTOMER` | Create a new custom gateway config; generates `simulatedPublicKey` (`pk_test_...`). |
| `GET` | `/payment-gateways/{id}` | `CUSTOMER` (owner) | Fetch full gateway details + integration snippets metadata. |
| `PUT` | `/payment-gateways/{id}` | `CUSTOMER` (owner) | Update branding, `returnUrl`, `sampleAmount`, `enabled`. |
| `DELETE` | `/payment-gateways/{id}` | `CUSTOMER` (owner) | Soft-disable or delete (if deleting, `checkout_sessions.gateway_id` can be `ON DELETE SET NULL` or soft-delete via `enabled = false` + `deleted_at`; **recommend soft-delete or `ON DELETE SET NULL`** to preserve historical session display). |

### 8.4 Internal & Additive Changes to Existing Endpoints

| Service | Endpoint | Change |
|---|---|---|
| `risk-service` | `POST /internal/decisions/ecom` *(new internal endpoint, `ROLE_SERVICE`)* | Dedicated endpoint for `ECOM_PAYMENT` scoring so `POST /internal/decisions` (PaySim) DTO and contract remain 100% untouched. |
| `risk-service` | `GET /risk/cases` | Add optional query params: `subjectType` (`TRANSFER` \| `ECOM_PAYMENT`) and `modelFamily` (`PAYSIM` \| `IEEE_CIS`). Existing callers unaffected. |
| `risk-service` | `GET /risk/stats` | Add optional query param `modelFamily` (omitted = combined totals, backwards-compatible; or include per-family breakdown sub-object). |
| `risk-service` | `GET /risk/model-info` & `GET /risk/viz/{method}` | Add optional query param `modelFamily` (defaults to `PAYSIM` so existing callers see zero change; `IEEE_CIS` proxies the new model's endpoint when available). |
| `transaction-service` | `GET /transfers` | Unchanged signature — naturally includes `ECOM_PAYMENT` rows with `type: "ECOM_PAYMENT"`. |
| `transaction-service` | `POST /transfers` | Rejects `type = ECOM_PAYMENT` explicitly so checkout flows stay guarded. |

### 8.5 Error Codes Delta
Reuse existing `ErrorCode` values (`VALIDATION_FAILED`, `INVALID_STATE_TRANSITION`, `REQUEST_EXPIRED`, `INSUFFICIENT_FUNDS`, `INVALID_RECEIVER_KIND`, `FORBIDDEN`, `NOT_FOUND`, `IDEMPOTENCY_KEY_REUSED`, `TEMPORARILY_UNAVAILABLE`, `RATE_LIMITED`). Add at most:
- `GATEWAY_SLUG_TAKEN` (`409 Conflict`)
- `INVALID_RETURN_URL` (`400 Bad Request`)
- `GATEWAY_DISABLED` (`409 Conflict`)

---

## 9. Messaging, Notifications & Audit Delta

### 9.1 Reusing Existing Transfer Events (Zero Breaking Change)
When an `ECOM_PAYMENT` transfer completes, is rejected, or is queued for review, `TransferTxService` emits the **existing** events (`TransferCompleted`, `TransferRejected`, `TransferSentToReview`) — adding an **optional** `transferType` field (`"ECOM_PAYMENT"`) and optional `checkoutSessionId`:
- Existing consumers ignoring unknown fields keep working unchanged.
- `notification-service` (`NotificationEventMapper`) checks optional `transferType == "ECOM_PAYMENT"` to send clearer wording (*"Your store payment of \$149.99 was completed / declined / is under security review"*), falling back cleanly to existing transfer copy otherwise.
- `audit-service` (`AuditActionNormalizer`) records them normally, preserving full traceability.

### 9.2 New Additive Domain Events (Feature 2)
Emitted via existing `outbox` in `transaction-service`:
- `PaymentGatewayCreated` (`gatewayId`, `ownerUserId`, `slug`)
- `PaymentGatewayUpdated` (`gatewayId`, `ownerUserId`, `slug`, `enabled`)
- `PaymentGatewayDeleted` (or disabled)

Logged in `audit-service` only (no customer email noise).

---

## 10. Risk ↔ IEEE-CIS ML Serving Boundary Contract (v1.0)

> [!NOTE]
> Aligned with `IEEE_FEATURE_CONTRACT_V1.md` **v1.0** (approved by Role 1 & Role 4 on 2 January 2027). Defines **only the application integration boundary** — ML training, calibration, and EDA mappings remain owned by Role 4. Role 5 serving-schema acknowledgement and Frontend `/viz` confirmation are the only remaining external sign-offs.

### 10.1 Internal Call: `transaction-service` → `risk-service` (`POST /internal/decisions/ecom`)

```json
{
  "transferId": "uuid",
  "checkoutSessionId": "uuid",
  "eventTime": "2027-01-02T12:00:00Z",
  "senderId": "uuid",
  "receiverId": "uuid",
  "amount": 149.99,
  "currency": "USD",
  "senderStatus": "ACTIVE",
  "receiverStatus": "ACTIVE",
  "gatewaySlug": "demo-store",
  "checkoutSource": "SHOP",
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
  }
}
```

**Contract rules for Role 1 (`transaction-service` & `risk-service`):**
- **`eventTime`:** Always `transfer.created_at` (immutable UTC timestamp captured in `Tx1`), so `StuckTransferReconciler` retries produce identical `hour_of_day` across midnight boundaries. `clientTimestamp` is audit-only.
- **Single source of truth for `productCode`:** Stored **only** per item in `itemsSummary[].productCode` (not duplicated inside `checkoutContext`). Validated server-side against `{W, C, R, H, S}` (or derived from the allowed catalog category map below). For mixed carts, pick the `productCode` with the **largest line total** (`unitPrice × quantity`); break ties alphabetically ascending (`C < H < R < S < W`).
- **Catalog category → `productCode` mapping:**

| Store Category | `productCode` |
|---|---|
| `electronics` | `W` |
| `accessories` | `R` |
| `travel` | `H` |
| `apparel` | `S` |
| `digital` / `gift-cards` | `C` |

- **Optional nullable fields:** `billingEmailDomain` (domain only, lowercased, leading `@` stripped — never full email), `billingCountry` (ISO-2 string; ML owns `addr2` mapping), `billingRegion`, `deviceType` (`desktop` | `mobile`), `deviceInfo` (`Windows` | `macOS` | `iOS` | `Android` | `Other` — no `Linux`), `cardNetwork` (`visa` | `mastercard` | `american express` | `discover`), and `cardType` (`debit` | `credit` | `charge card` | `debit or credit`). All are nullable; **missing/null values never trigger `422`**. No real card data (PAN/CVV/expiry).
- **Evidence-only fields (not sent as ML features):** `shippingCountry`, `userAgentFamily`, `gatewaySlug`, `checkoutSource`, `currency`, item SKU/name/quantity/unitPrice, and wallet balances.
- **`subject_type` / `transfer_type` / `model_family`:** Recorded in `risk.decisions` as `subject_type = 'ECOM_PAYMENT'`, `transfer_type = 'ECOM_PAYMENT'`, `model_family = 'IEEE_CIS'`.
- **Point-in-time `buyerHistory` (computed inside `risk-service`):** Queries `risk.decisions` using `idx_decisions_sender_subject_created` covering **all** prior real `ECOM_PAYMENT` decisions (including `APPROVED`, `REJECTED`, `PENDING_REVIEW`, and `SERVICE_DEGRADED` — no outcome filter, while excluding `stub` decisions):

```sql
sender_id = :senderId
AND subject_type = 'ECOM_PAYMENT'
AND created_at < :transferCreatedAt
AND subject_id <> :currentTransferId
AND (ml_model_name IS NULL OR ml_model_name <> 'stub')
```

  `risk-service` sends only the **6 base aggregates** (`txCount`, `txCount24h`, `txCount7d`, `daysSincePrevTx`, `meanAmount`, `hasHistory`). Excluded for v1: `device_info_tx_count` and `region_change_flag` (no JSON-scan queries on the hot path).

### 10.2 Outbound Call: `risk-service` → IEEE-CIS ML Serving (`ieee-cis-serving:8001`)

Behind a new `IeeeCisMlClient` interface with **its own Resilience4j circuit breaker, timeout, and bulkhead** (`ieeeCisServing`):
- **Separate deployment & naming mapping:** Runs as `ieee-cis-serving:8001` (PaySim `ml-serving:8000` untouched; **zero stubs inside `ml/serving_ieee/`**). Naming across roles: `--model-family ieee` (pipeline CLI) · `IEEE_CIS` (backend `risk.decisions.model_family`) · `ieee-cis` (MLflow `data_source` / `ieee-cis-serving:8001` service name) · `ieee-cis-fraud-detector` (registered model name; experiment `ieee-cis-fraud-benchmark`, release tag `model-ieee-v1.0.0`, asset `ieee-cis-fraud-detector-v1.0.0.zip`).
- **Failure isolation:** If `ieee-cis-serving` is slow or down, **only** `ECOM_PAYMENT` degrades to `PENDING_REVIEW` (`SERVICE_DEGRADED`). PaySim's circuit breaker and `TRANSFER`/`CASH_OUT` traffic are **100% unaffected**.
- **Configurable endpoint & mode (stub guardrail):**
  - `app.risk.ieee-cis.mode`: `http` (calls real FastAPI endpoint) | `stub` (returns deterministic mock outcomes based on amount/keyword triggers so UI, review queue, and shop polling can be tested locally before ML ships the model).
  - **Guardrail:** `stub` is **local/dev only** and **strictly disabled in `demo`/`prod` profiles** (those profiles must configure `http`; startup fails fast if `stub` is active in `demo`/`prod`). Persisted stub decisions are tagged `ml_model_name = 'stub'` so they are excluded from real-model metrics and `buyerHistory`.
  - `app.risk.ieee-cis.base-url`: `http://ieee-cis-serving:8001`.
- **Formula ownership:** `ml/ieee/preprocessing.py` computes `amount_vs_buyer_mean = amount / (mean_amount_before + 1)`, `log_amount = log1p(amount)`, `hour_of_day` (UTC hour of `event_time`), and `email_domain_frequency`. Java never duplicates ML feature math.
- **Request payload (`POST /predict`):**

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

- **Response payload — exact reuse of existing `MlPredictResponse` (`services/risk-service/src/main/java/com/fintech/risk/dto/MlPredictResponse.java`):**

```json
{
  "schema_version": "1.0",
  "request_id": "3fa85f64-5717-4562-b3fc-2c963f66afa6",
  "action": "ALLOW",
  "fraud_probability": 0.0412,
  "uncertainty": {
    "method": "mondrian_conformal",
    "confidence_level": 0.95,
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

- **Null & unknown-value handling:** Missing optional fields (including `billing_email_domain: Optional[str] = None`) or absent `buyer_history` are treated as null / cold start (`hasHistory=false`, counts `0`, days/mean `null`) and **never** return `422`. Only malformed required fields (`amount`, `product_code`, `event_time`, `schema_version`, `request_id`, invalid `buyer_history` types) or invalid non-string types on optional string fields return `422`.
- **Operating target & known caveats:** Target `E4` review rate is **`≤ 10%`** (vs. PaySim's `≤ 5%`). Cold-start (`card1` → `senderId` proxy) calibration and non-US `billingCountry` / `billingRegion` mapping (note: in IEEE-CIS data, `missing` and `OTHER` carry higher base fraud rates than `addr2=87`, ~11.8–12.2% vs. 2.4%) are tracked by Role 4 during EDA/evaluation; if unstable, Role 4 may drop country/region inside ML with zero API change.
- **Analytics & embeddings:** `/model-info` and `/viz/{method}` reuse the PaySim response schemas (5,000 points per method under `ml/visualization/data/ieee/`). The IEEE `/viz` `type`/color field uses **`product_code`** (`W`/`C`/`R`/`H`/`S`) instead of constant `ECOM_PAYMENT`.

### 10.3 Remaining External Sign-Offs (Non-Blocking for Backend)
1. **Role 5 (ML Serving):** Freeze `ml/serving_ieee/schemas.py` (with `billing_email_domain: Optional[str] = None`), `ieee-cis-serving:8001` (zero stubs), nested `MlPredictResponse` reuse, IEEE `/model-info` + `/viz/{method}`, `fetch_model.py` tag-filter fix (`--model-family ieee`), and `gate_thresholds_ieee.yaml`.
2. **Frontend:** Confirm `/viz` `product_code` (`W`/`C`/`R`/`H`/`S`) enum handling and the constrained `deviceInfo` dropdown (`Windows`, `macOS`, `iOS`, `Android`, `Other`, unset/`null`).
3. **Role 4 (EDA / Training):** Align `billing_email_domain` wording in the notice with nullable v1.0 contract, finalize `addr2`/`addr1` mapping, cold-start history-bucket calibration report, and model-card notes on the `card1` → `senderId` proxy. **Release timing:** hold publishing `model-ieee-v1.0.0` on GitHub Releases until Role 5's `fetch_model.py` tag-filter fix lands so PaySim's seed job keeps resolving `model-v1.1.0`.

---

## 11. Frontend & Standalone E-Com Shop Design

### 11.1 Main Platform Frontend (Greenfield — Extending Google Stitch Design)

> [!IMPORTANT]
> The unmerged `origin/feat/frontend-design` branch is **excluded** from this plan. All screens below extend the team's **Google Stitch** design system (shared typography, color tokens, cards, tables, badges, and spacing) so every PaySim and IEEE-CIS feature feels native to one cohesive product.

| Area / Route | Status | Description |
|---|---|---|
| Existing Customer screens (Dashboard, Transfer, Cash-Out, Payment Requests, Profile, Notifications) | Base Google Stitch | **Unchanged UX** — no "simulate a shop buy" button added next to Transfer / Request / Cash-Out. |
| **Transactions / Ledger** | Extended | Shows `TRANSFER`, `CASH_OUT`, **and `ECOM_PAYMENT`** in one unified history table with a clean type filter pill (`All`, `Transfers`, `Cash-Out`, `Store Payments`). Zero ML scores shown. |
| **Hosted Payment Gateway** (`/checkout/:sessionId`) | **New** | Standalone focused checkout layout using platform trust branding + merchant store branding (`storeName`, `accentColor`, `logoUrl`). Shows order items, total, countdown timer, inline login if signed out, buyer account card, optional nullable checkout context fields (`billingCountry`, optional `billingRegion` selector, `deviceType`, constrained OS dropdown `deviceInfo` = `Windows`/`macOS`/`iOS`/`Android`/`Other`/unset, and clearly labeled simulated `cardNetwork`/`cardType` metadata — wallet-only debit, zero PAN/CVV/expiry), Pay button, and calm Result screen before returning to shop. |
| **Custom Gateway Preview** (`/pay/:slug`) | **New** | Renders any user's saved custom gateway theme in sandbox mode with *"Demo Preview"* badge and optional **"Simulate Test Checkout"** button. Shows *"Link paused"* if disabled. |
| **Payment Gateways Studio** (`/gateways`) | **New** | Sidebar entry for logged-in `CUSTOMER`. List of user's custom gateways, Create/Edit split-pane designer (form on left, live Google Stitch checkout preview on right), copyable `/pay/{slug}` URL, simulated `pk_test_...` key, and HTML/`fetch` integration snippet modal. |
| **Analyst Review Queue** | Extended | **One unified queue** for both PaySim and IEEE-CIS cases with a source/model filter (`All`, `P2P / Cash-Out (PaySim)`, `E-Com Checkout (IEEE-CIS)`). Case detail adapts its evidence block cleanly: PaySim shows balance snapshots; `ECOM_PAYMENT` shows order summary, gateway label, checkout context, and IEEE-CIS model output. |
| **ML Analytics** | Extended | Adds a subtle segmented switcher at the top: **`PaySim Model`** \| **`IEEE-CIS Model`** (renders metrics/embeddings from `modelFamily=PAYSIM\|IEEE_CIS`; IEEE `/viz` colors points by `product_code` `W`/`C`/`R`/`H`/`S`; shows an honest *"Model pending deployment"* state while running in stub mode). |

### 11.2 Standalone Lite E-Com Shop (`ecom-shop/`, Port `:3002`)

A deliberately tiny, clean React + Vite static app served by Nginx — visually distinct like a real merchant storefront (e.g., **NovaTech Store**), with **zero** shared banking navigation or backend code:

| Screen / Route | Purpose |
|---|---|
| `/` — Catalog | 8–12 curated retail items (`$19.99`–`$2,499.00`) across all 5 categories mapped to `ProductCD`: `electronics` (`W`), `accessories` (`R`), `travel` (`H`), `apparel` (`S`), and `digital` / `gift-cards` (`C`) + search/category filter. |
| `/cart` — Cart Drawer/Page | Adjust quantities, remove items, view subtotal/total (persisted in `localStorage`), **Checkout with FinTech Risk** button calling `POST /checkout-sessions`. |
| `/orders/status?sessionId=...` | Return target from the Hosted Payment Gateway. Displays `Confirmed` (clears cart), `Declined` (keeps cart for retry), `Expired`/`Cancelled`, or `Verifying Payment` (**polls every 5 s** until Fraud Analyst resolves!). |

---

## 12. Observability, Security & Infrastructure Delta

### 12.1 Metrics & Logging
- Reuse existing `fintech_transfers_total` and `fintech_decisions_total` with existing tags (`type=ECOM_PAYMENT`, `subject_type=ECOM_PAYMENT`, `model_family=PAYSIM|IEEE_CIS`, `reason_code=...`).
- Separate Resilience4j metrics automatically emitted for the `ieeeCisServing` circuit breaker / bulkhead / retry instance.
- **Alert scoping & stub exclusion:** Prometheus review-rate and uncertainty alerts must be scoped per `model_family` / service (`PAYSIM` target `≤ 5%` review rate; `IEEE_CIS` `ECOM_PAYMENT` target `≤ 10%` review rate) so higher e-commerce review budgets never trigger false PaySim alerts. Real-model dashboards/alerts exclude `ml_model_name = 'stub'`.
- New lightweight counters:
  - `fintech_checkout_sessions_total{status="CREATED|PAID|DECLINED|UNDER_REVIEW|EXPIRED|CANCELLED"}`
  - `fintech_payment_gateways_total{action="CREATED|UPDATED|DELETED"}`
- Structured JSON logs keep `X-Correlation-Id` end-to-end across `checkout-sessions` → `transfer` → `risk` → `ml` and never log tokens, raw `cancelToken`, or customer risk scores on customer-facing endpoints.

### 12.2 Configuration Properties (New)

| Service | Property | Default | Purpose |
|---|---|---|---|
| `transaction-service` | `app.wallet.initial-balance.merchant` | `0.00` | Initial balance for seeded `MERCHANT` wallets |
| `transaction-service` | `app.ecom.merchant-user-id` | *(configured)* | Static demo shop receiver UUID (required) |
| `transaction-service` | `app.ecom.hosted-gateway-base-url` | `http://localhost:3000` | Base URL used to build `checkoutUrl` |
| `transaction-service` | `app.ecom.allowed-return-origins` | `http://localhost:3002` | Strict allowlist for `returnUrl` origins |
| `transaction-service` | `app.ecom.session-ttl-seconds` | `900` (15 min) | Expiry for `AWAITING_PAYMENT` sessions |
| `risk-service` | `app.risk.ieee-cis.mode` | `stub` (dev only; `http` in `demo`/`prod`) | `stub` strictly disallowed in `demo`/`prod` (fail fast on startup); stub rows tagged `ml_model_name='stub'` |
| `risk-service` | `app.risk.ieee-cis.base-url` | `http://ieee-cis-serving:8001` | Base URL for IEEE-CIS FastAPI serving |
| `api-gateway` | `app.gateway.ecom-allowed-origins` | `http://localhost:3002` | Scoped CORS origins for public checkout routes |

### 12.3 Deployment & Infra Additions
- **Docker Compose:** Add `ecom-shop` service (port `3002:8080`, Nginx non-root template, `VITE_API_BASE_URL`). Add optional `ieee-cis-serving` service once ML delivers it.
- **Kubernetes (`k8s/`):** Add Deployment + Service for `ecom-shop` and an Ingress rule giving it its own path or subdomain (separate from the main platform host/path).
- **CI (`.github/workflows/ci.yml`):** Add build/lint step for `ecom-shop/` and container build check alongside existing frontend/service jobs.

---

## 13. Testing Strategy & Zero-Regression Criteria

1. **Regression gate (mandatory):** All existing backend unit, integration, and Postgres tests (PaySim `TRANSFER`, `CASH_OUT`, `payment_requests`, `R1`–`R6`, idempotency, lock ordering, `StuckTransferReconciler`) pass **without altering existing assertions**.
2. **`transaction-service` & `customer-service` new tests:**
   - `MERCHANT` wallet provisions with `0.00` initial balance (not `1,000,000.00`), and `POST /customers/lookup` excludes `MERCHANT` accounts (existing `PERSONAL` and `AGENT` tests remain unchanged).
   - `ECOM_PAYMENT` blocked on direct `POST /transfers`; succeeds only via `POST /checkout-sessions/{id}/pay`.
   - Total recomputation ignores spoofed client amounts; invalid `returnUrl` origins rejected (`400`).
   - `INSUFFICIENT_FUNDS`, staff account (`ANALYST`/`ADMIN`), self-purchase, and expired sessions all fail cleanly before invoking Risk.
   - Concurrent double-Pay on the same session (different idempotency keys) creates **at most one** transfer and hold.
   - `Tx2` and `applyReviewOutcome` atomically synchronize `checkout_sessions.status` with `transfers.status`.
   - `StuckTransferReconciler` routes `ECOM_PAYMENT` to `/internal/decisions/ecom` and leaves PaySim path unchanged.
   - `itemsSummary[].productCode` validation rejects unknown codes outside `{W, C, R, H, S}`, and mixed-cart dominant code follows `max(unitPrice × quantity)` then alphabetical `C < H < R < S < W`.
   - `eventTime` uses immutable `transfer.created_at` from `Tx1` (unchanged across `StuckTransferReconciler` retries).
   - `payment_gateways` CRUD enforces ownership, reserved slugs, hex color, and URL scheme validation.
   - `GET /admin/ledger/verify` passes **I1, I2, I3** after mixed PaySim + E-Com traffic (including approved, rejected, expired, and analyst-resolved checkouts).
3. **`risk-service` new tests:**
   - Policy `E1`–`E5`: verifies **no R5 near-drain rule** fires even when purchase ≥ 95% of balance.
   - `buyerHistory` SQL query includes all prior `ECOM_PAYMENT` decisions (`APPROVED`, `REJECTED`, `PENDING_REVIEW`, `SERVICE_DEGRADED` incl. `NULL` model name), excludes `ml_model_name = 'stub'`, strictly filters `created_at < :transferCreatedAt AND subject_id <> :currentTransferId`, and handles cold-start buyers (`hasHistory = false`, counts `0`, days/mean `null`).
   - All-optional-null request (`cardNetwork`, `cardType`, `billingRegion`, `deviceInfo`, `deviceType`, `billingCountry`, `billingEmailDomain` all `null`) succeeds without `422`.
   - Stub mode deterministic responses (`APPROVED`, `REJECTED`, `PENDING_REVIEW`) persisted with `ml_model_name = 'stub'`, and startup fails fast if `stub` is enabled under `demo` or `prod` profiles.
   - Circuit breaker isolation: forcing `ieeeCisServing` open degrades `ECOM_PAYMENT` to `PENDING_REVIEW` while PaySim `TRANSFER` still scores `APPROVED` via `mlServing`.
4. **`api-gateway` tests:**
   - CORS allows configured shop origin on public checkout routes only; rejects unknown origins and does not expose cookies/credentials.
   - Rate limiting returns `429` on abusive `POST /checkout-sessions`.
5. **End-to-End Demo Scenarios:**
   - Shop cart → checkout → login on gateway → Safe (`PAID`, wallet debited, merchant credited, ledger & history updated, cart cleared).
   - Shop cart → checkout → Fraud (`DECLINED`, hold released, zero balance change, cart preserved).
   - Shop cart → checkout → Uncertain (`UNDER_REVIEW`, shop polling → analyst approves/rejects in unified queue → shop updates automatically).
   - Design custom gateway in `/gateways` → copy `/pay/{slug}` → open branded preview → run simulated test checkout.

---

## 14. Implementation Order & Cross-Role Handoffs

| Phase | Owner | Deliverable | Depends On |
|---|---|---|---|
| **1. Backend Foundation** | Backend | Flyway migrations (`transaction V4`, `risk V3` with `idx_decisions_sender_subject_created`), `TransferType.ECOM_PAYMENT`, `app.wallet.initial-balance.merchant` (`WalletService` line 213), `CustomerService.lookupReceiver` `MERCHANT` exclusion, seeded `ecom-demo-merchant` & `demo-store`, `payment_gateways` & `checkout_sessions` modules (`itemsSummary[].productCode` validation), `risk-service` `/internal/decisions/ecom` + 6-field `buyerHistory` query + `stub` mode + isolated CB | None (can start immediately) |
| **2. Gateway & Events** | Backend | `api-gateway` public routes, scoped CORS, rate limits, `StuckTransferReconciler` branch (`eventTime = transfer.created_at`), `notification`/`audit` e-com formatting, unit & Postgres tests | Phase 1 |
| **3. Base Frontend + V3 Screens** | Frontend | Build main React app from **Google Stitch design**, then add `/checkout/:sessionId` (with v1.0 optional nullable fields & constrained `deviceInfo` dropdown), `/pay/:slug`, `/gateways`, unified Transactions filter, unified Review Queue filter, and ML Analytics switcher (`product_code` `/viz`) | Phase 2 (or mocked against Section 8 & 10 contracts) |
| **4. Standalone Lite E-Com Shop** | Frontend | `ecom-shop/` app (catalog covering all 5 `productCode` categories incl. `digital`/`gift-cards`, cart, checkout redirect, polling order status page) | Phase 2 |
| **5. Infra & Observability** | DevOps | `ecom-shop` Dockerfile, Compose `:3002`, K8s manifests + Ingress, CI job, Grafana panels & alert rules split by `model_family` (`PAYSIM ≤ 5%`, `IEEE_CIS ≤ 10%`) | Phase 4 |
| **6. IEEE-CIS Real Integration** | ML + Serving + Backend | Land Role 5 `fetch_model.py` tag-filter fix first, then publish `model-ieee-v1.0.0`; deploy `ieee-cis-serving:8001` (`ieee-cis-fraud-detector`, `gate_thresholds_ieee.yaml`) and switch `app.risk.ieee-cis.mode=http` | Role 4 & Role 5 delivery (does **not** block Phases 1–5) |
