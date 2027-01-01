# Role 4 — Locust Load Scenarios (V2.3)

These scenarios exercise the **public API** through the gateway when available
(or directly against `auth-service` + `transaction-service` for a local
compose stack without the gateway).

## Phases (`FourPhaseShape`)

| Phase | Virtual users (≈ RPS) | Duration |
|---|---:|---:|
| Normal | 20 | 120 s |
| High | 100 | 120 s |
| Overload | 300 | 120 s |
| Recovery | 20 | 120 s |

Each virtual user runs at `constant_pacing(1.0)`, so runtime users ≈ requests
per second. Total duration is 8 minutes by default (`LOAD_TEST_PHASE_SECONDS`).

## Traffic

- **95% `POST /transfers`** (`TRANSFER`, fresh `Idempotency-Key` per logical
  request; reused on retry).
- **5% `POST /payment-requests`** (requester side).
- Amount ratios follow the V2.3 guidance:
  - 90% well below 30% of the sender balance (`0.001–0.05`),
  - 8% mid/near threshold (`0.20–0.90`),
  - 2% near-drain at/above the R5 threshold (`0.95–0.99`).
- Every load-test customer starts with the V2.3 **1,000,000** initial balance;
  the script tracks balance locally and refreshes `/wallet` when low.
- A setup phase registers `LOAD_TEST_SENDERS` customers (default 350) and
  `LOAD_TEST_RECEIVERS` (default 10), logs them in, and waits until their
  wallets are funded.

## Prerequisites

1. The application stack is running with the ML model seeded (`docs/local-dev.md`,
   `docs/mlops-serving-runbook.md`). The gateway is preferred; without it, use
   the direct-service URLs below.
2. For a gateway run, disable rate limiting **for the load-test window** so the
   setup phase can register the sender pool:

   ```bash
   APP_GATEWAY_RATE_LIMIT_ENABLED=false
   ```

   Re-enable it after the test.
3. Python 3.11 venv with `locust` (`ml/requirements.txt`):

   ```bash
   source ml/.venv/bin/activate
   ```

## Run

### Through the gateway (recommended, when deployed)

```bash
LOAD_TEST_BASE_URL=http://localhost:8080 \
locust -f ml/load-tests/locustfile.py --headless --host http://localhost:8080 \
  --csv ml/load-tests/results/run-$(date +%Y%m%d-%H%M%S) \
  --html ml/load-tests/results/run-$(date +%Y%m%d-%H%M%S).html
```

### Local compose (gateway not yet in compose)

`docker compose --profile app` exposes `auth-service:8081` and
`transaction-service:8083` directly. Point auth and API URLs separately:

```bash
LOAD_TEST_AUTH_URL=http://localhost:8081 \
LOAD_TEST_API_URL=http://localhost:8083 \
locust -f ml/load-tests/locustfile.py --headless \
  --host http://localhost:8083 \
  --csv ml/load-tests/results/local-$(date +%Y%m%d-%H%M%S)
```

Use a **single Locust process** (no `--worker`): the `test_start` listener
creates the user pool once.

## Environment variables

| Variable | Default | Purpose |
|---|---|---|
| `LOAD_TEST_BASE_URL` | `http://localhost:8080` | API host (gateway or transaction-service) |
| `LOAD_TEST_AUTH_URL` | same as base | Auth host for register/login |
| `LOAD_TEST_SENDERS` | `350` | Sender pool size (must be ≥ overload users) |
| `LOAD_TEST_RECEIVERS` | `10` | Receiver pool size |
| `LOAD_TEST_PASSWORD` | `LoadTestPass123!` | Pool password |
| `LOAD_TEST_RUN_ID` | random hex | Unique username/email suffix |
| `LOAD_TEST_PHASE_SECONDS` | `120` | Duration of each phase |
| `LOAD_TEST_RATIO_BELOW_30` | `0.90` | Share of ratios below 30% |
| `LOAD_TEST_RATIO_MID` | `0.08` | Share of ratios 0.20–0.90 |
| `LOAD_TEST_HTTP_TIMEOUT` | `30` | Setup HTTP timeout (s) |

## Results and analysis

Locust writes CSV (`*_stats.csv`, `*_failures.csv`, `*_exceptions.csv`) and an
HTML report. Record in `docs/load-test-report.md`:

- throughput (requests/s) per phase;
- latency p50/p95/p99;
- error rate and failure breakdown;
- review rate (`PENDING_REVIEW`) vs the **≤5% target**;
- CPU/memory per service, replica count, HPA scale-up/recovery times;
- any `429` rate-limit responses (rate limit must be disabled for setup or
  configured for the test window).

> **Status:** scenarios are authored and ready; execution requires a running
> stack (Docker daemon or cluster). See `docs/load-test-report.md` for the
> current execution status and methodology.
