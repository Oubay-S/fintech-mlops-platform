# Role 4 - Locust Load Scenarios (V2.3)

These scenarios exercise the **public API** through the gateway (default
`/api/v1` prefix), or directly against `auth-service` + `transaction-service`
for a local compose stack without the gateway (`LOAD_TEST_API_PREFIX=""`).

## Phases (`FourPhaseShape`)

| Phase | Virtual users (~RPS) | Duration |
|---|---:|---:|
| Normal | 20 | 120 s |
| High | 100 | 120 s |
| Overload | 300 | 120 s |
| Recovery | 20 | 120 s |

Each virtual user runs at `constant_pacing(1.0)`, so runtime users ~ requests
per second (when service latency stays below 1 s). Total duration is 8 minutes
by default (`LOAD_TEST_PHASE_SECONDS`).

## Traffic

- **95% `POST /transfers`** (`TRANSFER`, fresh `Idempotency-Key` per logical
  request; reused on retry).
- **5% `POST /payment-requests`** (requester side). A `409` with code
  `INVALID_STATE_TRANSITION` (one pending payment request per pair) is treated
  as an expected business outcome, not a load-test failure.
- Amount ratios follow the V2.3 guidance:
  - 90% well below 30% of the sender balance (`0.001-0.05`),
  - 8% near the R5 threshold (`0.80-0.94`),
  - 2% near-drain at/above the R5 threshold (`0.95-0.99`).
- Every load-test customer starts with the V2.3 **1,000,000** initial balance;
  the script tracks balance locally, refreshes `/wallet` when low, and logs
  skipped transfers if a sender is still unfunded.
- A setup phase registers `LOAD_TEST_SENDERS` customers (default 350) and
  `LOAD_TEST_RECEIVERS` (default 10), logs them in, and waits until their
  wallets are funded. It runs once in `@events.init` (before the phase clock)
  with a bounded thread pool (`LOAD_TEST_SETUP_WORKERS`, default 6) to avoid
  saturating `auth-service`'s Hikari pool during BCrypt registration.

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

Default `LOAD_TEST_API_PREFIX=/api/v1`; `LOAD_TEST_AUTH_URL` defaults to
`LOAD_TEST_BASE_URL`, so both traffic and setup go through the gateway:

```bash
LOAD_TEST_BASE_URL=http://localhost:8080 \
APP_GATEWAY_RATE_LIMIT_ENABLED=false \
locust -f ml/load-tests/locustfile.py --headless --host http://localhost:8080 \
  --csv ml/load-tests/results/run-$(date +%Y%m%d-%H%M%S) \
  --html ml/load-tests/results/run-$(date +%Y%m%d-%H%M%S).html
```

The gateway must run with rate limiting disabled (or allow the setup burst);
otherwise `register`/`login` return `429` and setup fails.

### Local compose (gateway not yet in compose)

`docker compose --profile app` exposes `auth-service:8081` and
`transaction-service:8083` directly with **unprefixed** controllers. Point
auth and API URLs separately and clear the public prefix:

```bash
LOAD_TEST_AUTH_URL=http://localhost:8081 \
LOAD_TEST_BASE_URL=http://localhost:8083 \
LOAD_TEST_API_PREFIX="" \
locust -f ml/load-tests/locustfile.py --headless \
  --host http://localhost:8083 \
  --csv ml/load-tests/results/local-$(date +%Y%m%d-%H%M%S) \
  --html ml/load-tests/results/local-$(date +%Y%m%d-%H%M%S).html
```

Use a **single Locust process** (no `--worker`): the setup creates the user
pool once in the main process.

## Environment variables

| Variable | Default | Purpose |
|---|---|---|
| `LOAD_TEST_BASE_URL` | `http://localhost:8080` | API host (gateway or transaction-service) |
| `LOAD_TEST_AUTH_URL` | same as base | Auth host for register/login |
| `LOAD_TEST_API_PREFIX` | `/api/v1` | Public API prefix; set empty for direct service URLs |
| `LOAD_TEST_SENDERS` | `350` | Sender pool size (must be >= overload users) |
| `LOAD_TEST_RECEIVERS` | `10` | Receiver pool size |
| `LOAD_TEST_SETUP_WORKERS` | `6` | Parallel setup threads (keep low for auth DB pool) |
| `LOAD_TEST_PASSWORD` | `LoadTestPass123!` | Pool password |
| `LOAD_TEST_RUN_ID` | random hex | Unique username/email/phone suffix |
| `LOAD_TEST_PHASE_SECONDS` | `120` | Duration of each phase |
| `LOAD_TEST_RATIO_BELOW_30` | `0.90` | Share of ratios below 30% (`0.001-0.05`) |
| `LOAD_TEST_RATIO_MID` | `0.08` | Share of ratios near threshold (`0.80-0.94`) |
| `LOAD_TEST_HTTP_TIMEOUT` | `30` | Setup and request timeout (s) |

## Results and analysis

Locust writes CSV (`*_stats.csv`, `*_failures.csv`, `*_exceptions.csv`) and an
HTML report. Record in `docs/load-test-report.md`:

- throughput (requests/s) per phase;
- latency p50/p95/p99;
- error rate and failure breakdown;
- review rate (`PENDING_REVIEW`) vs the **<= 5% target**;
- CPU/memory per service, replica count, HPA scale-up/recovery times;
- any `429` rate-limit responses (rate limit must be disabled for setup or
  configured for the test window).

> **Status:** a first run was executed on 2027-01-01 against local compose
> (direct services, no gateway/HPA/Grafana). See `docs/load-test-report.md` for
> results, deviations, and limitations. The committed script now includes the
> setup and `409`-handling fixes discovered during that run.
