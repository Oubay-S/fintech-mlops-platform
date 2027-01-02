# Local Development Guide

This guide explains how to start, verify, and stop the lightweight local stack:

- **Default (`docker compose up -d`) — infrastructure only:** **PostgreSQL**, **MinIO (S3 object store)**, the **MLflow Tracking Server**, **RabbitMQ**, and **Mailpit**, consuming **under 1.4 GB of RAM**.
- **Optional `app` profile (`docker compose --profile app up -d --build`):** adds `api-gateway` (`:8080`) and the delivered application services (`auth-service`, `customer-service`, `transaction-service`, `risk-service`, `notification-service`, `audit-service`, `ml-serving`).

> **Local workstation RAM budget (updated 2027-01-02):** the workstation now has **24 GB of RAM** (up from 8 GB). The full `app` profile (infrastructure + gateway + 6 Spring services + `ml-serving`) runs comfortably locally, and local Minikube can use `--cpus=4 --memory=12288` for the complete manifests/monitoring stack. Keep Brev k3s (`fintech-k3s`, 32 GB RAM) as the CD / Argo CD / full-load validation target.

> **PostgreSQL image versions (D1):** local Compose pins `postgres:15-alpine`. The Kubernetes target runs `postgres:16-alpine`. Host port is **5433**; inside the Compose/Kubernetes network PostgreSQL is always `postgres:5432`.

> **Architecture boundary:** `api-gateway` (`:8080`) is the public entrance and preserves the `/api/v1/**` prefix without rewriting (it strips it only internally before forwarding). The six Spring Boot services and ML Serving remain directly reachable on their ports for local debugging, but clients should go through the gateway. `frontend/` (`:3000`) will be added once Role 2 PR #55 is merged.

---

## 1. Prerequisites

1. **Docker Desktop** installed and running (with WSL2 integration enabled on Windows).
2. Local environment configuration file:
   ```bash
   cp .env.example .env
   ```
   *(Adjust dummy passwords in `.env` if desired; `.env` is ignored by Git and never committed.)*
   If you have an older `.env`, refresh it from `.env.example` so it contains the per-schema DB passwords (`*_DB_PASSWORD`), `MLFLOW_DB_PASSWORD`, `POSTGRES_PORT=5433`, `APP_SERVICE_CLIENT_*_SECRET` and `INTERNAL_API_KEY`. Role names (`auth_user`, …, `mlflow_user`) and the MLflow database name (`mlflow`) are fixed by the bootstrap script; only passwords are configurable. `POSTGRES_DB` must differ from `mlflow` (the isolated MLflow database). Blank new variables fall back to the dummy defaults in `docker-compose.yml`; explicitly check `POSTGRES_PORT=5433`.

---

## 2. Starting the Infrastructure Stack

From the root of the repository:

```bash
make up
```
*Equivalent command:* `docker compose up -d`

Docker will:
1. Start **PostgreSQL 15** (`postgres:15-alpine`, host port `5433 -> 5432`).
2. Run the one-shot **`postgres-init`** job on every `up` (idempotent, works on fresh and pre-existing volumes):
   - Creates the 6 isolated schemas: `auth`, `customer`, `transaction`, `risk`, `notification`, `audit`.
   - Creates **one `LOGIN` role per schema** (`auth_user`, `customer_user`, `transaction_user`, `risk_user`, `notification_user`, `audit_user`), owns each schema by its dedicated role, revokes `PUBLIC` access and reassigns pre-existing objects to the schema owner. No role can read or write another schema.
   - Creates the isolated **`mlflow`** metadata database and **`mlflow_user`** role.
3. Start **MinIO** and provision the S3 bucket `mlflow-artifacts` (credentials/bucket names from `.env`).
4. Launch the **MLflow Tracking Server** backed by PostgreSQL database `mlflow` and MinIO bucket `mlflow-artifacts` (its entrypoint URL-encodes `MLFLOW_DB_PASSWORD`, so reserved characters such as `@`, `:`, `/`, `#` and `%` are supported).
5. Launch **RabbitMQ** with the management plugin enabled.
6. Launch **Mailpit** to catch local development emails.

---

## 3. Starting the Application Profile (`app`)

Build and start the delivered services on top of the infrastructure:

```bash
make up-app
```
*Equivalent command:* `docker compose --profile app up -d --build`

The `app` profile adds:

| Service | Host Port (env) | Database role / schema | Health endpoint |
|---------|-----------------|------------------------|-----------------|
| `api-gateway` | `8080` (`GATEWAY_PORT`) | none (stateless, JWT via JWKS) | `GET /actuator/health/readiness` (no `db`) |
| `auth-service` | `8081` (`AUTH_PORT`) | `auth_user` / `auth` | `GET /actuator/health/readiness` |
| `customer-service` | `8082` (`CUSTOMER_PORT`) | `customer_user` / `customer` | `GET /actuator/health/readiness` |
| `transaction-service` | `8083` (`TRANSACTION_PORT`) | `transaction_user` / `transaction` | `GET /actuator/health/readiness` |
| `risk-service` | `8084` (`RISK_PORT`) | `risk_user` / `risk` | `GET /actuator/health/readiness` |
| `notification-service` | `8085` (`NOTIFICATION_PORT`) | `notification_user` / `notification` | `GET /actuator/health/readiness` |
| `audit-service` | `8086` (`AUDIT_PORT`) | `audit_user` / `audit` | `GET /actuator/health/readiness` |
| `ml-serving` | `8000` (`FASTAPI_PORT`) | MLflow registry in DB `mlflow` | `GET /health/live`, `GET /health/ready` |

Wiring details:
- `api-gateway` listens on `:8080` and exposes the public API at `http://localhost:8080/api/v1/**` (no rewrite; `PerimeterWebFilter` strips `/api/v1` only for downstream forwarding and never routes `/internal/**`). It is stateless, mounts no database credentials and only calls the six Spring services on `8081–8086`.
- Inside the Compose network every service talks to `postgres:5432`, `rabbitmq:5672`, `minio:9000`, `mlflow:5000`, `mailpit:1025`, `auth-service:8081`, `customer-service:8082`, `transaction-service:8083`, `risk-service:8084`, `notification-service:8085`, `audit-service:8086` and `ml-serving:8000`.
- Spring services use their dedicated schema role. Flyway runs as that role and owns its schema migrations.
- `customer-service`, `transaction-service`, `risk-service`, `notification-service` and `audit-service` validate JWTs against `http://auth-service:8081/.well-known/jwks.json`.
- `notification-service` sends emails through Mailpit (`SPRING_MAIL_HOST=mailpit`, port `1025`); Mailpit stays off the critical startup path (`service_started`).
- `transaction-service` and `risk-service` enable M2M `SERVICE` tokens (`APP_SECURITY_SERVICE_TOKEN_ENABLED=true`) using the client secrets shared with `auth-service` (`APP_SERVICE_CLIENT_TRANSACTION_SERVICE_SECRET`, `APP_SERVICE_CLIENT_RISK_SERVICE_SECRET`).
- Local dev uses `APP_SECURITY_COOKIE_SECURE=false` (plain HTTP). Set it to `true` behind TLS.
- If `APP_JWT_PRIVATE_KEY_PEM` / `APP_JWT_PUBLIC_KEY_PEM` are blank, `auth-service` generates an ephemeral RSA keypair on every start (tokens must be re-issued after a restart).
- Only `risk-service` calls `ml-serving`, using the shared `INTERNAL_API_KEY` sent as `X-Internal-Api-Key` (mapped to `ML_INTERNAL_API_KEY` on risk-service and `INTERNAL_API_KEY` on ml-serving).
- The `/viz/{method}` endpoint reads `./ml/visualization/data` through a read-only bind mount (`ml/serving/Dockerfile` does not copy this directory yet — issue #61).

### ML Serving prerequisite: seed MLflow once per fresh volume

`ml-serving` starts in the background and retries until the `@production` model exists in MLflow. Until the registry is seeded, `/health/live` returns `200` while `/health/ready` returns `503` (container stays `healthy` because the Compose healthcheck probes liveness). If you previously ran an older Compose file where MLflow stored metadata in the `fintech` database, the new isolated `mlflow` database starts empty — run the seeding commands below once.

Seed the registry from the host (from the repo root, with Python 3.11 dependencies installed) using the commands in `docs/devops-handoff-phase1.md` §4, pointing at the host-published MLflow UI:

```bash
python -m ml.pipeline.fetch_model
python -m ml.pipeline.populate_mlflow --tracking-uri http://localhost:5000
python -m ml.pipeline.validate_gate --alias candidate --tracking-uri http://localhost:5000
python -m ml.pipeline.promote_model --from-alias candidate --to-alias staging --tracking-uri http://localhost:5000
python -m ml.pipeline.promote_model --from-alias staging --to-alias production --tracking-uri http://localhost:5000
```

*(Inside the Compose network MLflow is `http://mlflow:5000`; from the host use `http://localhost:5000`.)*

---

## 4. Verifying Health & Endpoints

### Check Container Status
```bash
make ps
```
*Expected status:* infrastructure containers `Up (healthy)`; `postgres-init` and `create-buckets` exited `0`; with the `app` profile, application services `Up (healthy)`.

### View Live Logs
```bash
make logs
```

### Infrastructure Interfaces & Credentials

| Service | Protocol / Port | Web UI URL | Default Credentials |
|---------|-----------------|------------|---------------------|
| **MLflow Tracking UI** | HTTP :5000 | [http://localhost:5000](http://localhost:5000) | No auth required |
| **RabbitMQ Management** | HTTP :15672 (AMQP :5672) | [http://localhost:15672](http://localhost:15672) | User: `guest`<br>Password: `guest` |
| **Mailpit (Email Catcher)** | HTTP :8025 (SMTP :1025) | [http://localhost:8025](http://localhost:8025) | No auth required |
| **MinIO Console** | HTTP :9001 (API :9000) | [http://localhost:9001](http://localhost:9001) | User: `minioadmin`<br>Password: `changeme_minio` |
| **PostgreSQL 15** | TCP :5433 -> 5432 | n/a | DB: `fintech`<br>Bootstrap superuser: `fintech_user` / `changeme_postgres` |

#### PostgreSQL Connection Strings

Host-side JDBC (one role per schema; see `.env` for passwords):
```
jdbc:postgresql://localhost:5433/fintech?currentSchema=auth
jdbc:postgresql://localhost:5433/fintech?currentSchema=customer
jdbc:postgresql://localhost:5433/fintech?currentSchema=transaction
jdbc:postgresql://localhost:5433/fintech?currentSchema=risk
jdbc:postgresql://localhost:5433/fintech?currentSchema=notification
jdbc:postgresql://localhost:5433/fintech?currentSchema=audit
```
Default roles: `auth_user`, `customer_user`, `transaction_user`, `risk_user`, `notification_user`, `audit_user` (password `changeme_<schema>` unless overridden in `.env`).

Inside Docker Compose, services use `jdbc:postgresql://postgres:5432/fintech?currentSchema=<schema>`. MLflow uses `postgresql://mlflow_user:<password>@postgres:5432/mlflow`.

### Probe & Metrics Examples

```bash
# Spring Boot probes (readiness checks DB only, never downstream services)
curl -i http://localhost:8080/actuator/health/readiness  # api-gateway: readinessState only
curl -s http://localhost:8080/api/v1/.well-known/jwks.json | head
curl -i http://localhost:8081/actuator/health/readiness
curl -i http://localhost:8084/actuator/health/liveness
curl -s http://localhost:8081/actuator/prometheus | head

# FastAPI ML Serving probes & metrics
curl -i http://localhost:8000/health/live   # 200 while process is responsive
curl -i http://localhost:8000/health/ready  # 200 only after model is loaded
curl -s http://localhost:8000/metrics | head
```

Public APIs are exposed under `http://localhost:8080/api/v1/...` with the prefix preserved end-to-end (no ingress/route rewrite).

---

## 5. Stopping & Resetting the Stack

To stop containers while preserving database, queues, and artifact data in Docker volumes:

```bash
make down
```
*Equivalent command:* `docker compose --profile app down`

To completely reset the environment and purge all data (fresh clean install):

```bash
docker compose --profile app down -v
```

After `down -v`, the next `up` re-runs the PostgreSQL bootstrap, MinIO bucket creation, and requires seeding MLflow again before `ml-serving` becomes ready.
