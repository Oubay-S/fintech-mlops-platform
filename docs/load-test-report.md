# Load Test Report - Role 4

**Status:** first execution completed on 2027-01-01 against a local Docker
Compose stack (`fintech-lt`). Gateway, HPA, Prometheus and Grafana were not
deployed for this run; evidence is limited to Locust CSV/HTML and Prometheus
scrapes before/after the run. A re-run on Kubernetes with the gateway and
monitoring is still recommended.

## 1. Scope

Public API load test (gateway when available; auth/transaction services for a
local compose stack), using `ml/load-tests/locustfile.py`:

- Normal 20 RPS -> High 100 RPS -> Overload 300 RPS -> Recovery 20 RPS (120 s each);
- 95% transfers + 5% payment requests;
- fresh `Idempotency-Key` per logical request, reused on retry;
- V2.3 amount-ratio distribution, including 2% near-drain (>= 0.95) for R5.

## 2. Environment

| Item | Value |
|---|---|
| Commit | `fintech-*:latest` images pulled from GHCR on 2027-01-01 (run `full20270101172551`); harness fixes now committed in this PR |
| Deployment | `docker compose --profile app` locally (Postgres 15, MinIO, RabbitMQ, MLflow, auth, customer, transaction, risk, ml-serving); **no gateway**, no notification/audit, no HPA |
| Model | `fraud-detector` v1, alias `production` (XGBoost, 14 features), seeded from `model-v1.0.0` |
| R5 policy | near-drain ratio >= 0.95; `RISK_REVIEW_MAX_OPEN=0` |
| Locust | 2.32.5, Python 3.11.9, single process, 350 senders / 10 receivers, 120 s per phase |
| Replicas | 1 per service; Docker VM 4 GB RAM, host 8 GB RAM |

**Deviations from the committed script:** the executed copy was a temporary
patched harness (not committed by Role 4) with phone uniqueness fixed and setup
moved to `@events.init` + 6 setup workers. Those fixes are now integrated in
`ml/load-tests/locustfile.py`. The executed copy did **not yet** treat the
expected `409 INVALID_STATE_TRANSITION` on `/payment-requests` as success, so
807 expected business conflicts were counted as failures (see Results).

## 3. Results

Run duration: setup ~132 s (360 accounts) + 480 s load (17:25:53 -> 17:36:10 UTC).
Total: **23 949 requests, 897 failures (3.75%), 49.8 req/s average**.

| Phase | Target users (~RPS) | Achieved RPS | p50 ms* | p95 ms* | p99 ms* | Error % | Notes |
|---|---:|---:|---:|---:|---:|---:|---|
| Normal | 20 | 19.9 | 98 | 1300 | 1800 | 4.28% | avg 253 ms; mostly expected 409 payment-request conflicts |
| High | 100 | 74.6 | 590 | 2400 | 3400 | 3.65% | avg 975 ms; ML saturation begins |
| Overload | 300 | 71.6 | 1300 | 6700 | 10000 | 3.77% | avg 3801 ms; ML circuit breaker opens |
| Recovery | 20 | 31.5 | 1200 | 6500 | 9800 | 3.49% | avg 1153 ms; backlog/breaker recovery continues |

\* Percentiles are Locust cumulative values at the end of each phase (the CSV
history does not emit isolated per-phase percentiles). Throughput is limited by
response latency at constant pacing.

Per endpoint (whole run):

| Endpoint | Requests | Failures | Error % | Avg ms | p95 ms | p99 ms |
|---|---:|---:|---:|---:|---:|---:|
| `POST /transfers` | 13 892 | 80 | 0.58% | 2579 | 7500 | 11000 |
| `GET /wallet` | 8 883 | 3 | 0.03% | 959 | 3200 | 4700 |
| `POST /payment-requests` | 1 174 | 814 | 69.34% | 1971 | 5800 | 9800 |
| **Aggregated** | **23 949** | **897** | **3.75%** | **1949** | **6500** | **9800** |

Failure breakdown:

- 807 x `409 INVALID_STATE_TRANSITION` on `/payment-requests` ("A pending payment
  request already exists between requester and payer"): the scenario repeatedly
  used the same sender->receiver pair while the server keeps one PENDING request
  per pair for 120 s. **Scenario fixed** (409 expected conflict now accepted);
  the next run should report near-zero payment-request errors.
- 80 x HTTP 0 on `/transfers` and 7 x HTTP 0 on `/payment-requests`: client-side
  30 s timeouts/resets during Overload/Recovery; transaction-service emitted no
  5xx. 3 x `ConnectionResetError` on `/wallet`.
- 0 x HTTP 500/503 from transaction-service; degraded decisions are returned as
  `201` with transfer status `PENDING_REVIEW`.

## 4. Decision / queue metrics

Observed deltas from Prometheus snapshots (`before -> after`):

| Metric | Expected | Observed |
|---|---:|---:|
| Non-degraded review rate (R4 + R5) | <= 5% | ~0.06% (9 / 13 967 decisions) |
| `MODEL_UNCERTAIN` share | ~0.9% | 0.05% (7 / 13 967) |
| `BALANCE_RATIO_HIGH` share | ~3.5% at 0.95 | 0.01% (2 / 13 967) |
| `SERVICE_DEGRADED` / 5xx | 0 | **11 663 / 13 967 (83.5%) degraded; 0 x 5xx** |
| 429 rate-limit responses | 0 (rate limit disabled for setup) | 0 (no gateway deployed; not applicable) |

Other observed deltas:

- `fintech_transfers_total`: `COMPLETED` +2 295; `PROCESSING` +13 967;
  `PENDING_REVIEW{SERVICE_DEGRADED}` +11 663; `MODEL_UNCERTAIN` +7;
  `BALANCE_RATIO_HIGH` +2.
- `ml-serving`: `POST /predict` +2 874 (2 861 ALLOW, 13 HUMAN_REVIEW
  `empty_set`); inference average ~175 ms, HTTP `/predict` p95 ~2.5 s.
- `risk-service` ML call outcomes: success +2 304; timeout +570;
  `bulkhead_full` +366; `circuit_open` +10 727.
- `fintech_review_cases_open`: 8 -> **11 680** (LOW 11 519, MEDIUM 117, HIGH 44);
  oldest open case age 1 694 s.
- `fintech_wallet_lock_wait_seconds_sum`: +428.1 s for 55 868 acquisitions
  (max 761 ms) due to many senders sharing 10 receiver wallets.
- R4/R5 shares are low because 83.5% of transfers were already degraded before
  ML scoring; near-drain traffic that fell in degraded periods bypassed R5.

## 5. Resource usage and scaling

- No per-phase CPU/memory sampling or HPA replication measurements were
  possible (single-replica compose, no cluster/monitoring).
- Post-run Prometheus snapshots show ML Serving saturation from ~100 virtual
  users: 1 uvicorn worker processed 2 874 `/predict` calls while risk-service
  recorded 570 timeouts and the circuit breaker stayed open for 10 727 calls.
- No service restart occurred during the run; all containers remained healthy.
- Ledger invariant check (`GET /admin/ledger/verify`) was not executed (admin
  token unavailable in this local run) and remains to be run.

## 6. Findings

1. **ML Serving capacity is the bottleneck.** One worker (640 MiB limit)
   saturates at High/Overload; risk-service times out, opens its circuit
   breaker, and falls back to `PENDING_REVIEW SERVICE_DEGRADED` for 83.5% of
   transfers. The fallback works (no 5xx, no lost hold) but the review queue
   grows by ~11.7k cases. Needs Role 5 sizing (more workers/CPU/replicas) and a
   re-run; HPA cannot help before the first pod is saturated.
2. **Setup concurrency matters.** 16 parallel registrations saturate
   auth-service HikariCP (pool 10, BCrypt cost 12 inside the transaction) and
   trigger 30 s timeouts; 6 workers succeed in ~132 s for 360 accounts. The
   script now defaults to 6 workers; Role 1 could move BCrypt hashing outside
   the transaction or enlarge the pool.
3. **Payment-request scenario bug fixed.** Repeated same-pair requests caused
   807 expected 409 conflicts; the script now accepts
   `INVALID_STATE_TRANSITION` as a business outcome. This was 90% of reported
   failures and should be eliminated on the next run.
4. **Overload client timeouts.** 80 `/transfers` and 7 `/payment-requests`
   requests hit the 30 s client timeout while the server was saturated; the
   transaction service still returned no 5xx. Follow up with thread pool /
   gateway timeout tuning during the Kubernetes run.
5. **Gateway path.** The committed script defaults to `/api/v1` and routes both
   traffic and setup through the gateway; this local run used direct service
   URLs with `LOAD_TEST_API_PREFIX=""` because the gateway is not yet in
   Compose. Verify a gateway run after Role 3 publishes the image.

## 7. Reproduce

See `ml/load-tests/README.md` for environment variables and commands (gateway
mode with `/api/v1`, or direct compose mode with `LOAD_TEST_API_PREFIX=""`).
For a comparable local run use the same 350/10 pool, 120 s phases, R5 ratio
0.95, and `RISK_REVIEW_MAX_OPEN=0`.
