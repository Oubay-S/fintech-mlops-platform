# Chaos & High-Availability Test Report — Issue #19

**Status:** executed on 2027-01-02 on the Brev k3s validation cluster (`fintech-k3s`), against the GitOps-deployed `main` images at commit `e9c96747b76ebee73b19988f8a186a0d1128e307` (Argo CD `app-data`, `app-platform`, `app-monitoring` all `Synced / Healthy`).
**Scope:** pod-kill HA (transaction-service, risk-service), ML Serving outage / Rule R2 degraded fallback, StuckTransferReconciler recovery, Grafana/Prometheus error-rate observation, and double-entry ledger verification (I1/I2/I3).

Local raw evidence (logs, Prometheus JSON snapshots, Locust CSV/HTML, remote timeline) is kept under `.ai/evidence/chaos-20270102-021840/` (not committed); the key Grafana screenshots are committed under `docs/screenshots/chaos-*.png`.

## 1. Environment

| Item | Value |
|---|---|
| Cluster | Brev single-node k3s `v1.37.4+k3s1`, 8 vCPU, 31 GiB RAM, `frontend`/`gateway` via ClusterIP + ingress-nginx |
| Images | `ghcr.io/oubay-s/fintech-*:e9c96747b76ebee73b19988f8a186a0d1128e307` (platform + data, MLflow 3.19.0) |
| Model | `fraud-detector`, alias `production` (XGBoost, served by `ml-serving`, `/health/ready` = 200) |
| HPA (Brev overlay) | `api-gateway`, `transaction-service`, `risk-service`, `ml-serving`: min 1 / max 3, CPU targets 60–70 % |
| Key settings | gateway response timeout `5s`, Hikari max pool `5` per service pod, `RISK_REVIEW_MAX_OPEN=500`, reconciler `stuck-after=120s`, `interval=30s`, ML circuit breaker `wait 10s / window 20 / 50 %` |
| Load generator | Locust 2.32.5, Python 3.11, run from the operator workstation through an SSH tunnel to `api-gateway:8080` (`/api/v1/**` prefix preserved) |
| Test window | Gateway rate limiting temporarily disabled (`APP_GATEWAY_RATE_LIMIT_ENABLED=false`) for account pool setup + load; removed and Argo-synced back after the run. Admin JWT for ledger verification obtained from a Brev-only test account (`chaos_admin`, promoted in `auth.users`). |

## 2. Experiments

Two complementary runs were executed:

1. **Run 1 — standard four-phase Locust load** (`ml/load-tests/locustfile.py`, 350 senders / 10 receivers, 120 s per phase: 20 → 100 → 300 → 20 users), with pod kills during High and ML Serving stop at the end of Overload/start of Recovery.
2. **Run 2 — controlled 50 RPS load** (temporary copy of the Role 4 locustfile with a single 50-user / 420 s phase, 60 senders / 5 receivers), used to validate the issue's **error rate < 5 %** target under chaos without saturating the single-node Brev profile. Pod kills and ML Serving stop were replayed during this steady phase.

Chaos actions (Run 2 timeline, all UTC):

| Time (UTC) | Action | Result |
|---|---|---|
| 02:42:00 | Force-delete one `transaction-service` pod (`2wcch`), 3/3 ready before kill, 2 replicas kept serving | Replacement `nd2b7` ready at 02:43:01 → **recovery 62 s**, 0 client failures in that minute |
| 02:43:03 | Force-delete one `risk-service` pod (`dd6ts`), 3/3 ready before kill, 2 replicas kept serving | Replacement `5sfm4` ready at 02:43:58 → **recovery 55 s** |
| 02:43:59 → 02:44:51 | Stop ML Serving (`deployment/ml-serving` scaled to 0; HPA temporarily deleted) | All pods gone in 7 s, **64 s total outage**; restored pod ready at 02:45:03 → **12 s after restore** (HPA recreated by Argo within 2 s) |
| 02:44:51 → end | Load continues at 50 RPS until 02:48:35, then reconciler drains | No pod in CrashLoop/Error; Argo apps re-synced `Synced / Healthy` after restoring gateway rate-limit config |

> A first attempt to simulate the ML partition with a temporary `NetworkPolicy` edit (removing risk-service egress to ml-serving) did **not** interrupt traffic: risk-service kept calling `/predict` on already-established keep-alive connections (918 / 881 / 1641 `POST /predict` lines in ml-serving pods during the 45 s window, zero `degraded=true` decisions). The policy was restored immediately; the outage was therefore induced by scaling ML Serving to 0. NetworkPolicy changes only affect new flows — test isolation with fresh connections/pod restarts before relying on it.

## 3. Results

### 3.1 Error rate and latency

**Run 2 — controlled 50 RPS (qualifying chaos run):**

| Metric | Value |
|---|---|
| Requests / failures | **20 044 / 4 → 0.02 % failures** (per-minute max 0.16 % in first minute, 0 % afterwards) |
| Throughput | 47.57 req/s average (shape target 50 req/s) |
| Latency | p50 210 ms, p95 1 400 ms, p99 2 000 ms |
| Failure detail | 3× `HTTP 0` / connection reset + 1× retryable HTTP 500 (all on `POST /transfers`) |
| Prometheus error rates (10 min window) | **server 5xx 0.15 %**; 4xx+5xx 4.03 % (includes expected business 409s: payment-request already pending, idempotency in progress) |
| Server errors by service | `api-gateway` 504 ×12.6, 500 ×1; `risk-service` 503 backpressure ×197; no transaction-service 5xx |

**Run 1 — four-phase overload (diagnostic capacity run):**

| Phase | Requests/min | Failure rate |
|---|---:|---:|
| Normal (20 RPS) | 826 / 1 198 | 3.4 % (warm-up) → 0 % |
| High (100 RPS) | 2 261 / 3 144 | 5.7 % / 2.6 % |
| Overload (300 RPS) | 3 889 / 4 460 | 52.7 % / 62.6 % |
| Recovery (20 RPS) | 2 890 / 1 205 | 33.5 % / 25.1 % (backlog drain) |
| **Total** | **19 960 requests / 6 395 failures = 32.0 %**, p95 5 300 ms | |

Run 1 failure breakdown: `POST /transfers` HTTP 504 ×952, `GET /wallet` 504 ×182, `POST /payment-requests` 504 ×50, `INSUFFICIENT_FUNDS` 422 ×1 005 (local balance drift after timed-out/retried transfers), `REQUEST_IN_PROGRESS` 409 ×796, retryable 500 ×16, 401 ×11. Prometheus 5xx error rate over the window was 9.12 %: gateway 504 ×2 099, transaction-service 500 ×583, risk-service 503 ×525. Root cause is **capacity saturation on the single-node Brev profile**, not chaos: transaction-service pods (CPU limit 500m, Hikari pool 5) logged `HikariPool-1 - Connection is not available, request timed out after 5000ms (waiting ~190 threads)`, which cascaded into gateway 5 s timeouts and client retries. The 300 RPS overload phase therefore exceeds the Brev validation profile; Run 2 at 50 RPS stays far below the 5 % target.

### 3.2 Pod-kill recovery and startup probe behaviour

| Run | Pod killed | Ready replicas before | Remaining ready after kill | Replacement ready | Recovery |
|---|---|---:|---:|---|---:|
| Run 2 | `transaction-service/2wcch` | 3 | 2 | `nd2b7` at 02:43:01 | **62 s** |
| Run 2 | `risk-service/dd6ts` | 3 | 2 | `5sfm4` at 02:43:58 | **55 s** |
| Run 1 (under 100 RPS) | `risk-service/66zzk` | 3 | 2 | `t2zqj` at 02:32:25 | **62 s** |
| Run 1 (under 100 RPS) | `transaction-service/6dvqs` | 3 | 2 | `2wcch` at 02:34:36 | **195 s** |

With ≥ 2 healthy replicas, killing one pod caused **no service outage** (Run 2 minute of the kill: 0.04 % failures). Replacement startup takes 55–62 s (Spring Boot + Flyway + JPA under 50 RPS). During Run 1's 100 RPS contention the transaction replacement failed its **startupProbe** twice (probe budget: `periodSeconds: 2 × failureThreshold: 30 = 60 s`) and only became ready after 195 s; the same probe failure occurred when scaling up under load before chaos. This is a sizing/probe-headroom finding for the Brev profile.

### 3.3 ML Serving outage and Rule R2 degraded fallback

- **Run 1 (clean R2 trigger, 02:33:55 → 02:34:48, 53 s outage):** risk-service logged `ML Serving unreachable ... Connection refused` then `ML circuit breaker is OPEN ... falling back to R2`; decisions switched to `rule=R2, decision=PENDING_REVIEW, reason=SERVICE_DEGRADED, degraded=true, scored=false`. Prometheus (5 min window): **262 `SERVICE_DEGRADED` decisions**, **216 `SERVICE_DEGRADED` transfers in `PENDING_REVIEW`**, `fintech_ml_call_seconds_count` outcomes `error=53.7`, `circuit_open=907.5`, `success=5 951`. ML Serving pod was ready again **13 s** after restore (02:35:01).
- **Run 2 (ML outage with review queue already saturated at the 500 cap from Run 1, 64 s outage):** risk-service attempted R2 fallback (14 circuit-breaker OPEN warnings in risk logs), but since `RISK_REVIEW_MAX_OPEN=500` was already reached, `DecisionService` applied the designed backpressure safeguard: `Review queue backpressure triggered ... (open=500, maxOpen=500); returning 503`. Prometheus 10 min window: `fintech_review_backpressure_rejections_total` increase **199.8**, risk-service 503 on `/internal/decisions` ×197, 180 transfers ended `REJECTED`/`SYSTEM_ERROR` with their hold released (no money stuck). The ledger stayed `VALID`. This is the expected fail-safe behaviour under cap saturation; it means a clean R2 `PENDING_REVIEW` demonstration requires free review capacity (`RISK_REVIEW_MAX_OPEN=0` or cleared cases).

### 3.4 Reconciler and financial invariance

- `GET /api/v1/admin/ledger/verify` (ADMIN JWT, fetched after each run):

| Checkpoint | Result |
|---|---|
| Baseline before load | `{"status":"VALID","totalBalances":1000000.00,"totalTopups":1000000.00,"violations":[]}` |
| After Run 1 | `{"status":"VALID","totalBalances":361000000.00,"totalTopups":361000000.00,"violations":[]}` |
| After Run 2 / final | `{"status":"VALID","totalBalances":426000000.00,"totalTopups":426000000.00,"violations":[]}` |

- I1/I2/I3: zero violations; `totalBalances == totalTopups`; no money lost or stuck in hold.
- SQL check after both runs: `PROCESSING` transfers older than 120 s = **0**; final statuses: `COMPLETED 11 435` (20 of them degraded resolved), `PENDING_REVIEW 500` (311 degraded / 189 normal, at the max-open cap), `REJECTED 863`.
- Reconciler evidence: `Found 7/11/12/31/50 stuck transfer(s) in PROCESSING state older than 120s. Reconciling...` followed by `Successfully reconciled transfer ... (decision=APPROVED)`; total drained to 0.
- **Observation / follow-up (Role 1):** `StuckTransferReconciler` keeps selecting `degraded PENDING_REVIEW` transfers in batches of 50 every ~30 s (`Found 50 degraded PENDING_REVIEW transfer(s) older than 120s. Reconciling with risk-service...`) while risk-service returns the cached degraded decision. No duplicate holds or ledger impact, but it produces continuous log noise/risk calls until the case is resolved or expires (24 h). A backoff/marker would avoid the loop.

### 3.5 Grafana evidence

![FinTech Operations dashboard](./screenshots/chaos-grafana-fintech-operations.png)

![Fraud decisions by decision/reason](./screenshots/chaos-grafana-decisions.png)

![Review backpressure rejections](./screenshots/chaos-grafana-review-backpressure.png)

![Degraded ratio](./screenshots/chaos-grafana-degraded-ratio.png)

Dashboard: `FinTech — Operations` (`uid=fintech-operations`), Grafana 13.4.1, window `now-75m`. The decisions chart shows the Run 1 `PENDING_REVIEW / SERVICE_DEGRADED` band during the ML outage; the backpressure panel shows the 500-cap rejections during Run 1 overload and Run 2 ML outage. Panels without data at capture time (e.g. outbox, wallet lock p95 when idle at 0) are blank by design.

## 4. Conclusion vs. Definition of Done

| DoD item | Status |
|---|---|
| Documented report with recovery times | Done — 55–62 s replacement at 50 RPS; 195 s under 300 RPS contention (startup probe) |
| Grafana screenshots | Done — `docs/screenshots/chaos-*.png` |
| Error rate < 5 % | Done at controlled 50 RPS: **0.02 % client failures / 0.15 % server 5xx**; 300 RPS overload exceeds single-node Brev capacity and is documented as a sizing limit |
| Rule R2 fallback triggered | Done — Run 1: 262 degraded decisions / 216 degraded PENDING_REVIEW transfers; Run 2: cap backpressure 503 safeguarded holds |
| Stuck transfers recovered | Done — 0 PROCESSING > 120 s; reconciler drained batches successfully |
| Ledger verification (`/admin/ledger/verify`) | Done — `VALID`, violations `[]`, balances == topups after every run |

## 5. Recommendations / follow-ups

1. **Brev profile sizing** — keep Brev as dev/validation (≤ 50–100 RPS). The 300 RPS Overload phase belongs on the prod-sized cluster; raise transaction-service Hikari pool / CPU limits or scale replicas before re-running it.
2. **Startup probe headroom** — under CPU contention the 60 s `startupProbe` budget killed replacement pods; increase `failureThreshold`/add initial delay or reserve CPU for transaction-service so pod-kill recovery stays ~60 s.
3. **Review queue between runs** — load runs fill the 500 `PENDING_REVIEW` cap; clear/expire cases or disable the cap (`RISK_REVIEW_MAX_OPEN=0`) for load tests so R2 fallback isn't masked by backpressure.
4. **Reconciler loop** — add backoff/dedupe for degraded `PENDING_REVIEW` re-submissions (Role 1).
5. **NetworkPolicy verification** — validate isolation with fresh connections (e.g. after killing ml-serving) since keep-alive traffic survived the temporary egress rule; ensure default-deny and `/internal/**` isolation are verified on new flows in prod.
6. **Test fixture** — the `chaos_admin` test account and load-test users created on Brev are cluster-only test data (not in Git); clean up before a demo if a pristine database is desired.
