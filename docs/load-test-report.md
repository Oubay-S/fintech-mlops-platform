# Load Test Report — Role 4

**Status:** Scenarios authored; **execution pending** a running application
stack (Docker daemon or Kubernetes cluster). This report is filled from the
Locust CSV/HTML output and Prometheus/Grafana metrics after each run.

## 1. Scope

Public API load test (gateway when available; auth/transaction services for a
local compose stack), using `ml/load-tests/locustfile.py`:

- Normal 20 RPS → High 100 RPS → Overload 300 RPS → Recovery 20 RPS (120 s each);
- 95% transfers + 5% payment requests;
- fresh `Idempotency-Key` per logical request, reused on retry;
- V2.3 amount-ratio distribution, including 2% near-drain (≥ 0.95) for R5.

## 2. Environment

| Item | Value |
|---|---|
| Commit | `TBD` |
| Deployment | `docker compose --profile app` / Kubernetes |
| Model | `fraud-detector@production` (XGBoost, 14 features) |
| R5 policy | near-drain ratio ≥ 0.95 |
| Locust | single process, `ml/load-tests/locustfile.py` |
| Replicas | `TBD` |

## 3. Results

| Phase | Target RPS | Achieved RPS | p50 ms | p95 ms | p99 ms | Error % | Notes |
|---|---:|---:|---:|---:|---:|---:|---|
| Normal | 20 | TBD | TBD | TBD | TBD | TBD | |
| High | 100 | TBD | TBD | TBD | TBD | TBD | |
| Overload | 300 | TBD | TBD | TBD | TBD | TBD | |
| Recovery | 20 | TBD | TBD | TBD | TBD | TBD | |

## 4. Decision / queue metrics

| Metric | Expected | Observed |
|---|---:|---:|
| Review rate (R4 + R5) | ≤ 5% | TBD |
| `MODEL_UNCERTAIN` share | ~0.9% | TBD |
| `BALANCE_RATIO_HIGH` share | ~3.5% at 0.95 | TBD |
| `SERVICE_DEGRADED` / 5xx | 0 | TBD |
| 429 rate-limit responses | 0 (rate limit disabled for setup) | TBD |

## 5. Resource usage and scaling

- CPU/memory per service during each phase;
- HPA replicas and scale-up/recovery time (if cluster);
- any pod restarts, timeouts, circuit-breaker trips, or ledger invariant
  failures (`GET /admin/ledger/verify`).

## 6. Findings

- TBD after execution.

## 7. Reproduce

See `ml/load-tests/README.md` for environment variables and commands.
