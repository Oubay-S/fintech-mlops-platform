# FinTech Risk & MLOps Platform

> **High-Availability MLOps FinTech Platform** — A simulated real-time digital-wallet platform featuring microservices, machine learning fraud classification with conformal uncertainty quantification, Kubernetes orchestration, end-to-end CI/CD, and intelligent Prometheus/Grafana supervision.

**Academic Project — LSI 2026/2027 — Final Deadline: January 10, 2027**  
**Core Reference Document:** [APPLICATION_CONCEPTION_PLAN V2.3.md](APPLICATION_CONCEPTION_PLAN%20V2.3.md)

---

## 📑 Table of Contents
1. [System & Architecture Overview](#-system--architecture-overview)
2. [Network Allocations & Service Ports](#-network-allocations--service-ports)
3. [Team Roles & Task Map](#-team-roles--task-map)
4. [Quickstart: Local Development with Docker Compose](#-quickstart-local-development-with-docker-compose)
5. [Docker Containerization & "Golden Templates"](#-docker-containerization--golden-templates)
6. [Team Engineering Workflow & Git Standards](#-team-engineering-workflow--git-standards)
7. [Repository Layout](#-repository-layout)
8. [Documentation Index](#-documentation-index)

---

## 🏗️ System & Architecture Overview

The platform simulates a peer-to-peer digital wallet where customers can **send money** (Transfer), **withdraw cash** (Cash Out to agents), or **request money** (Payment Request).

Every monetary transaction is evaluated in real-time by a Machine Learning model served via FastAPI. The Risk Service evaluates the model prediction and its **conformal uncertainty set** to produce one of three outcomes:
* `APPROVED` — High confidence the transaction is legitimate. Executed instantly.
* `REJECTED` — High confidence the transaction is fraudulent. Declined instantly.
* `PENDING_REVIEW` — Model is uncertain (`prediction_set` contains both classes or empty), near-drain ratio is high (`amount ÷ sender_old_balance ≥ 0.95`), or ML service is degraded. Funds are held and routed to a **Fraud Analyst** for human review within 24 hours.

```mermaid
flowchart TB
    subgraph ClientLayer["Frontend Layer"]
        UI["React 18 Dashboard<br/>Vite + TypeScript + MUI<br/>:3000 (dev) / Nginx (prod)"]
    end

    subgraph GatewayLayer["Perimeter Defense"]
        GW["Spring Cloud Gateway<br/>JWT Validation, Bucket4j Rate Limiting, Correlation ID<br/>:8080"]
    end

    subgraph ServiceLayer["Spring Boot Microservices (Java 21)"]
        AUTH["Auth Service<br/>RS256 JWT, Refresh Rotation<br/>:8081"]
        CUST["Customer Service<br/>Profiles, Receiver Lookup<br/>:8082"]
        TX["Transaction Service<br/>Wallets, Append-Only Ledger, Transfers, Requests<br/>:8083"]
        RISK["Risk Service<br/>Policy Rules R1-R6, Review Queue, Resilience4j<br/>:8084"]
        NOTIF["Notification Service<br/>In-App Notifications & Mailpit Email<br/>:8085"]
        AUDIT["Audit Service<br/>Append-Only Immutable Event Trail<br/>:8086"]
    end

    subgraph MLLayer["ML & MLOps Ecosystem"]
        FASTAPI["FastAPI ML Serving<br/>/predict, /health, /metrics, /viz/*<br/>:8000"]
        MLFLOW["MLflow Tracking & Registry<br/>Artifact Store on MinIO<br/>:5000"]
    end

    subgraph DataLayer["Persistence & Asynchronous Messaging"]
        PG[("PostgreSQL 16<br/>6 Isolated Schemas<br/>:5432")]
        MINIO[("MinIO (S3 Storage)<br/>Bucket: mlflow-artifacts<br/>:9000 / :9001")]
        RABBIT[("RabbitMQ 3<br/>Topic Exchange: fintech.events<br/>:5672 / :15672")]
        MAIL[("Mailpit SMTP Catcher<br/>:1025 / :8025")]
    end

    subgraph MonitoringLayer["Supervision & Observability"]
        PROM["Prometheus Server<br/>Scrapes /actuator/prometheus & /metrics<br/>:9090"]
        GRAF["Grafana Dashboards<br/>Alerts, Latency, HPA, ML Inference<br/>:3001"]
    end

    UI -->|"HTTP REST"| GW
    GW -->|"Routed REST"| AUTH & CUST & TX & RISK & NOTIF & AUDIT
    TX -->|"Synchronous Decision Request"| RISK
    RISK -->|"POST /predict (Resilience4j)"| FASTAPI
    FASTAPI -.->|"Loads Model"| MLFLOW

    AUTH & CUST & TX & RISK & NOTIF & AUDIT <-->|"SQL"| PG
    AUTH & CUST & TX & RISK -.->|"Transactional Outbox Events"| RABBIT
    RABBIT -.-> NOTIF & AUDIT
    NOTIF -->|"SMTP"| MAIL

    PROM -.->|"Scrape"| GW & AUTH & CUST & TX & RISK & NOTIF & AUDIT & FASTAPI
    GRAF --> PROM
```

---

## 🔌 Network Allocations & Service Ports

All microservices have dedicated, non-overlapping ports:

| Service / Component | Port | Technology | Responsible Role | Description |
|---------------------|------|------------|------------------|-------------|
| **React Frontend** | `3000` | React / Vite / Nginx | Role 2 | Client, Analyst & Admin UI |
| **API Gateway** | `8080` | Spring Cloud Gateway | Role 1 | Public entrance, rate limiting |
| **Auth Service** | `8081` | Spring Boot (JWT) | Role 1 | Credentials, RS256 JWKS |
| **Customer Service** | `8082` | Spring Boot | Role 1 | User profiles, masked receiver lookup |
| **Transaction Service** | `8083` | Spring Boot | Role 1 | Wallets, ledger, transfers, 2-min requests |
| **Risk Service** | `8084` | Spring Boot | Role 1 | Rules R1-R6, review queue, ML client |
| **Notification Service** | `8085` | Spring Boot | Role 1 / Role 2 | In-app notification & Mailpit dispatch |
| **Audit Service** | `8086` | Spring Boot | Role 1 / Role 2 | Immutable append-only audit trail |
| **FastAPI ML Serving** | `8000` | Python 3.11 / FastAPI | Role 5 | Model scoring (latency < 300ms) |
| **MLflow Server** | `5000` | MLflow | Role 3 | Experiment tracking & model registry |
| **PostgreSQL 16** | `5432` | Postgres Alpine | Role 3 (infra) | 6 isolated schemas |
| **MinIO API / UI** | `9000` / `9001` | MinIO | Role 3 (infra) | S3-compatible artifact storage |
| **RabbitMQ / Management** | `5672` / `15672` | RabbitMQ Alpine | Role 3 (infra) | Asynchronous outbox broker |
| **Mailpit SMTP / UI** | `1025` / `8025` | Mailpit | Role 3 (infra) | Local email catcher |
| **Prometheus** | `9090` | Prometheus | Role 3 (monitoring) | Metric collector & alerting engine |
| **Grafana** | `3001` | Grafana OSS | Role 3 (monitoring) | Operational & ML dashboards |

---

## 👥 Team Roles & Task Map

Detailed requirements for each role are formalized in [APPLICATION_CONCEPTION_PLAN V2.3.md](APPLICATION_CONCEPTION_PLAN%20V2.3.md) and synchronized with our [GitHub Issues #1 to #34](https://github.com/Oubay-S/fintech-mlops-platform/issues).

### 🔹 Role 1: Backend Engineer (Spring Boot)
* **Owned Services:** `api-gateway`, `auth-service`, `customer-service`, `transaction-service`, `risk-service` (+ shared `platform-starter`).
* **Key Tasks:**
  * Build the shared library `platform-starter` (RS256 JWT validation, `X-Correlation-Id`, RFC 7807 error format, outbox publisher, JSON logging).
  * **Auth Service:** RS256 JWT, rotating refresh tokens in httpOnly cookies, lockout after 5 failed attempts in 15 min (`429`), outbox `UserRegistered`, staff & cash agent provisioning.
  * **Customer Service:** Profile management, masked receiver lookup (`POST /customers/lookup`, 10 req/min), cash agent listing (`GET /customers/agents`).
  * **Transaction Service:** Single-wallet append-only ledger (`ledger_entries`), enforce Invariants I1-I3 (money conservation), deadlock-free locking (`SELECT ... FOR UPDATE` in ascending wallet ID order), `Idempotency-Key` header handling (UUID), JSON numbers with at most 2 decimals for monetary values, 2-minute live payment requests, background reconciler (every 30s).
  * **Risk Service:** Implement Decision Policy Rules R1 to R6 (including near-drain rule R5 with `risk.policy.review-balance-ratio` default 0.95), Resilience4j circuit breaker & ML client (connect timeout 500ms, read timeout 1500ms, budget 1.5s, request_id echo validation), review case management with SLA deadline (24h), highest balance ratio prioritization.
  * **Observability:** Expose `/actuator/health/liveness`, `/actuator/health/readiness` (DB only), and `/actuator/prometheus` on all services (contract metrics including `BALANCE_RATIO_HIGH` reason tag).
* **GitHub Issues:** [#1](https://github.com/Oubay-S/fintech-mlops-platform/issues/1), [#2](https://github.com/Oubay-S/fintech-mlops-platform/issues/2), [#3](https://github.com/Oubay-S/fintech-mlops-platform/issues/3), [#4](https://github.com/Oubay-S/fintech-mlops-platform/issues/4), [#5](https://github.com/Oubay-S/fintech-mlops-platform/issues/5), [#6](https://github.com/Oubay-S/fintech-mlops-platform/issues/6), [#7](https://github.com/Oubay-S/fintech-mlops-platform/issues/7).

### 🔹 Role 2: Frontend & Delivery Engineer (React + Reporting)
* **Owned Component:** `frontend/` (React + Vite + MUI + TanStack Query) & Delivery.
* **Key Tasks:**
  * **Customer Views:** Balance cards, transfer form (masked recipient confirmation, idempotency key generation), transaction history with timeline.
  * **Live Payment Request Pop-Up (CRITICAL):** Poll incoming requests every 5s; render pop-up modal with **2-minute live countdown timer** (from server `expiresAt` & `serverTime`); Accept / Decline actions. **Zero risk scores or probability shown to customers!**
  * **Analyst Workbench:** Review queue with SLA countdown, side-by-side sender and receiver evidence, ML prediction panel (probability, conformal set, explanations), claim/release, Approve/Reject form with mandatory reason (>= 10 chars).
  * **ML Analytics Page:** Plotly.js (`scattergl`) rendering 2D embeddings (toggle between PCA, t-SNE, UMAP), color by class, error points highlighted.
  * **Project Delivery:** Consolidate final `README.md` report and record the official 5-minute video demonstration.
* **GitHub Issues:** [#8](https://github.com/Oubay-S/fintech-mlops-platform/issues/8), [#9](https://github.com/Oubay-S/fintech-mlops-platform/issues/9), [#10](https://github.com/Oubay-S/fintech-mlops-platform/issues/10), [#11](https://github.com/Oubay-S/fintech-mlops-platform/issues/11), [#12](https://github.com/Oubay-S/fintech-mlops-platform/issues/12), [#13](https://github.com/Oubay-S/fintech-mlops-platform/issues/13).

### 🔹 Role 3: DevOps & MLOps Engineer (@Oubay-S)
* **Owned Infrastructure:** `k8s/`, `infra/`, `.github/workflows/`, `docker-compose.yml`, Monitoring & Chaos.
* **Key Tasks:**
  * Maintain lightweight local dev stack (PostgreSQL with 6 schemas, MinIO, MLflow, RabbitMQ, Mailpit under 1.4 GB RAM).
  * Build CI/CD pipelines (GitHub Actions: Lint, Test, SonarCloud, Gitleaks, Trivy, Docker multi-stage build, GHCR push, automated rollback).
  * Orchestrate Kubernetes on Minikube (Kustomize `base` & `overlays`, Deployments, Services, ConfigMaps, Ingress, Spring `startupProbe`).
  * Configure Horizontal Pod Autoscaler (HPA) on Gateway, Transaction, Risk, and ML Serving.
  * Deploy `kube-prometheus-stack` via Helm, configure ServiceMonitors, write PrometheusRule alerts (CPU > 80%, Latency > 2s, Errors > 5%, Service Down, Uncertainty > 25%), and design Grafana dashboards.
  * Execute Chaos Engineering experiments (Pod-Kill during Locust load, demonstrate automatic recovery and verify zero money loss via `GET /admin/ledger/verify`).
* **GitHub Issues:** [#14](https://github.com/Oubay-S/fintech-mlops-platform/issues/14), [#15](https://github.com/Oubay-S/fintech-mlops-platform/issues/15), [#16](https://github.com/Oubay-S/fintech-mlops-platform/issues/16), [#17](https://github.com/Oubay-S/fintech-mlops-platform/issues/17), [#18](https://github.com/Oubay-S/fintech-mlops-platform/issues/18), [#19](https://github.com/Oubay-S/fintech-mlops-platform/issues/19), [#20](https://github.com/Oubay-S/fintech-mlops-platform/issues/20).

### 🔹 Role 4: ML Training Engineer (Data Science & Load Testing)
* **Owned Components:** `ml/common/`, `ml/training/`, `ml/visualization/`, `ml/load-tests/`.
* **Key Tasks:**
  * **Dataset Exploration:** Clean PaySim dataset (6.3M rows), handle extreme class imbalance (0.13% fraud in `TRANSFER` and `CASH_OUT`).
  * **Feature Engineering:** Avoid target leaks; compute realistic features (`amount`, balance drain ratio, velocity).
  * **Model Benchmark:** Benchmark 5 algorithms (Logistic Regression, Random Forest, XGBoost, SVM, MLP) on PR-AUC (primary metric), ROC-AUC, F1, MCC, Brier score.
  * **Statistical Validation:** Perform Friedman test across models, pairwise Wilcoxon signed-rank tests with Holm-Bonferroni correction, confidence intervals.
  * **Uncertainty Quantification:** Implement Conformal Prediction producing prediction sets (`{legit}`, `{fraud}`, `{legit, fraud}`). Calibrate threshold to keep human review rate <= 5%.
  * **2D Embeddings:** Precompute PCA, t-SNE, and UMAP 2D coordinates on 5,000–10,000 points and export to JSON files.
  * **Load Testing:** Author Locust scenarios in Python simulating 4 phases (Normal 20 RPS -> High 100 RPS -> Overload 300 RPS -> Recovery 20 RPS).
* **GitHub Issues:** [#21](https://github.com/Oubay-S/fintech-mlops-platform/issues/21), [#22](https://github.com/Oubay-S/fintech-mlops-platform/issues/22), [#23](https://github.com/Oubay-S/fintech-mlops-platform/issues/23), [#24](https://github.com/Oubay-S/fintech-mlops-platform/issues/24), [#25](https://github.com/Oubay-S/fintech-mlops-platform/issues/25), [#26](https://github.com/Oubay-S/fintech-mlops-platform/issues/26), [#27](https://github.com/Oubay-S/fintech-mlops-platform/issues/27).

### 🔹 Role 5: ML Serving Engineer (FastAPI & MLOps Pipeline)
* **Owned Components:** `ml/serving/`, `ml/pipeline/`.
* **Key Tasks:**
  * Deliver formal OpenAPI contract `POST /predict` in Week 1 (`docs/api/ml-predict-openapi.yaml`).
  * **FastAPI ML Serving:** Implement `POST /predict` (target p95 latency < 300 ms, payload with `schema_version`, `request_id`, 6 frozen PaySim features, echoing `request_id` in response), `GET /health/live`, `GET /health/ready` (returns 200 OK only after model is loaded), `GET /metrics`, `GET /model-info`, `GET /viz/{method}`.
  * Automate MLflow pipeline: Training -> Evaluation -> Statistical Validation -> Model Registry (`models:/fraud-detector/Production`).
  * Integrate dynamic model loading from MLflow Model Registry.
  * Build Grafana dashboard for ML inference latency and uncertainty distributions.
  * Write contract and parity tests between Spring Boot Risk Service and FastAPI.
* **GitHub Issues:** [#28](https://github.com/Oubay-S/fintech-mlops-platform/issues/28), [#29](https://github.com/Oubay-S/fintech-mlops-platform/issues/29), [#30](https://github.com/Oubay-S/fintech-mlops-platform/issues/30), [#31](https://github.com/Oubay-S/fintech-mlops-platform/issues/31), [#32](https://github.com/Oubay-S/fintech-mlops-platform/issues/32), [#33](https://github.com/Oubay-S/fintech-mlops-platform/issues/33), [#34](https://github.com/Oubay-S/fintech-mlops-platform/issues/34).

---

## 🚀 Quickstart: Local Development with Docker Compose

To allow all developers to write code without needing Kubernetes locally, the infrastructure layer runs in Docker Compose consuming **under 1.4 GB of RAM**.

### 1. Prerequisites
* **Docker Desktop** installed with WSL2 backend (Windows) or native Docker (Linux/macOS).
* Clone the repository:
  ```bash
  git clone https://github.com/Oubay-S/fintech-mlops-platform.git
  cd fintech-mlops-platform
  ```

### 2. Configure Environment
Copy the sample environment file:
```bash
cp .env.example .env
```
*(No edits are strictly needed for local development; passwords in `.env.example` are preconfigured).*

### 3. Launch Local Infrastructure
```bash
make up
```
*(Alternative: `docker compose up -d`)*

This single command starts the lightweight infrastructure only (under 1.4 GB RAM):
1. **PostgreSQL 15 (`postgres:15-alpine`, host port `5433`):** Initializes the 6 isolated schemas (`auth`, `customer`, `transaction`, `risk`, `notification`, `audit`) with one dedicated `LOGIN` role per schema, plus an isolated `mlflow` database/role (idempotent `postgres-init` job on every `up`). The Kubernetes target uses `postgres:16-alpine`; inside Docker/Kubernetes the database is always `postgres:5432`.
2. **MinIO Object Store:** Provisions S3 storage with the `mlflow-artifacts` bucket.
3. **MLflow Tracking Server:** Connected to the `mlflow` Postgres database and MinIO.
4. **RabbitMQ Broker:** Pre-configured with management dashboard on port `15672`.
5. **Mailpit SMTP Catcher:** Captures development emails on port `8025`.

### 3b. Optional: Run the Application Services (`app` profile)
Once you want the delivered microservices and ML Serving on top of the infrastructure:
```bash
make up-app
```
*(Alternative: `docker compose --profile app up -d --build`)*

This starts `api-gateway` (`:8080`, public entrance at `http://localhost:8080/api/v1/**`), `auth-service` (`:8081`), `customer-service` (`:8082`), `transaction-service` (`:8083`), `risk-service` (`:8084`), `notification-service` (`:8085`), `audit-service` (`:8086`) and `ml-serving` (`:8000`), wired to `postgres:5432`, `rabbitmq:5672`, `minio:9000` and `mlflow:5000`. `ml-serving` reports `503` on `/health/ready` until a model is seeded in MLflow (`docs/devops-handoff-phase1.md` §4). `frontend/` (`:3000`) will be added once Role 2 PR #55 is merged.

See [docs/local-dev.md](docs/local-dev.md) for the complete guide (roles, probes, seeding, reset).

### 4. Service Access & Web Interfaces

| Service | Address | Default Credentials |
|---------|---------|---------------------|
| **MLflow Tracking UI** | [http://localhost:5000](http://localhost:5000) | None |
| **RabbitMQ Management** | [http://localhost:15672](http://localhost:15672) | `guest` / `guest` |
| **Mailpit (Email Catcher)** | [http://localhost:8025](http://localhost:8025) | None |
| **MinIO Console** | [http://localhost:9001](http://localhost:9001) | `minioadmin` / `changeme_minio` |
| **PostgreSQL 15 (local Compose)** | `localhost:5433` | DB: `fintech`<br>Bootstrap: `fintech_user` / `changeme_postgres`<br>Per-schema roles: `auth_user`, `customer_user`, `transaction_user`, `risk_user`, `notification_user`, `audit_user` |

### 5. Stop the Stack
```bash
make down
```
*(Equivalent: `docker compose --profile app down` — stops infrastructure and any `app` profile containers.)*

To purge all database volumes and start completely fresh:
```bash
docker compose --profile app down -v
```

---

## 🐳 Docker Containerization & "Golden Templates"

All services must be containerized following strict production and security standards. Consult [docs/dockerfiles-templates.md](docs/dockerfiles-templates.md) for full instructions.

### Golden Rules:
1. **Multi-Stage Builds:** Never ship build tools (Maven, npm build kits, pip caches) in production runtime images.
2. **Non-Root Execution:** Containers must run under a dedicated system user (UID `1001`), never as `root`.
3. **JVM Memory Limits:** Every Spring Boot service must set:
   ```dockerfile
   ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+UseG1GC"
   ```
4. **Health & Metrics:** Every container must expose `/actuator/health` or `/health` and `/metrics`.

*(See [docs/dockerfiles-templates.md](docs/dockerfiles-templates.md) for copy-paste Dockerfiles for Spring Boot, FastAPI, and React).*

---

## 🤝 Team Engineering Workflow & Git Standards

To guarantee code quality and avoid merge conflicts, our repository enforces strict branch protection:
* **Direct pushes to `main` are prohibited.**
* Every modification must go through a dedicated branch and Pull Request.

### Standard 7-Step Workflow:
```
1. Pick Issue on GitHub Board ──> 2. git checkout -b feat/<role>-<topic>
      │
      ▼
3. Code & Test locally ──> 4. git push -u origin feat/<role>-<topic>
      │
      ▼
5. Open PR on GitHub with "Closes #ID" ──> 6. Peer Review & Merge ──> 7. git pull origin main
```

* **Branch Naming Standard:** `feat/<role>-<short-description>` (e.g. `feat/role1-auth-jwt`, `feat/role4-xgboost-benchmark`).
* **Conventional Commits:** `feat(...)`, `fix(...)`, `docs(...)`, `test(...)`, `ci(...)`, `chore(...)`.
* **Automatic Issue Closure:** In your PR description, write:
  ```markdown
  Closes #3
  ```
  GitHub will automatically close Issue #3 when your PR is merged!

*(Read our full [Team Workflow Guide](docs/workflow-guide.md) for details).*

---

## 🤖 ML Training, Conformal Decision Policy & Load Testing (Role 4)

**Dataset / population:** PaySim synthetic data, evaluated on the app-valid
`TRANSFER` + `CASH_OUT` traffic the application can produce (`amount > 0`,
`amount <= sender_old_balance`; 281,759 rows / 8,168 frauds / 2.899%). The app
computes both post-transfer balances; raw-PaySim results are reported only as a
sensitivity.

**Model:** XGBoost, contract protocol, **10 input features → 14 transformed
features** (all five PaySim types accepted; app sends `TRANSFER`/`CASH_OUT`),
Mondrian 99% split-conformal calibration.

### Benchmark (5 models × 3 protocols × 5 folds × 3 seeds)

| Protocol | Best PR-AUC | Notes |
|---|---:|---|
| contract (served) | 0.9998 (LR/RF/SVM/XGB) | near-ceiling; drain rule dominates |
| restricted | 0.9600 (MLP), XGB 0.9457 | without new-balance/equality features |
| rule-blind | 0.7904 (XGB), MLP 0.7821 | serving-consistent hard recall differentiates models |

Paired Friedman/Wilcoxon-Holm validation: min Friedman p = **2.9×10⁻¹²**, min
Holm p = **0.00061** (restricted and rule-blind protocols). Full tables:
`ml/training/docs/benchmark_report.md` and `statistical_validation.md`.

### Conformal + R5 near-drain decision policy (V2.3)

V2.3 R5 is **rule-driven**: a confident-legit prediction with
`amount / sender_old_balance >= 0.95` goes to review with reason
`BALANCE_RATIO_HIGH`. The threshold was validated on the app-valid test split:

| R5 ratio | Total review | MODEL_UNCERTAIN | BALANCE_RATIO_HIGH | Missed frauds |
|---:|---:|---:|---:|---:|
| 0.80 (previous default) | 15.574% | 0.935% | 14.638% | 0 |
| 0.94 | 5.128% | 0.935% | 4.193% | 0 |
| **0.95 (validated)** | **4.399%** | **0.935%** | **3.464%** | **0** |
| 0.96 | 3.700% | 0.935% | 2.765% | 0 |

Coverage: legit **99.07%**, fraud **98.96%**; all 1,634 test frauds were caught
(0 missed, 0 legitimate rejected in R3). Ratio 0.95 keeps the queue under the
5% target; 0.80 is 3× the budget and catches zero extra frauds.
Report: `ml/training/docs/conformal_decision_report.md`.

### Robustness (R5 ratio 0.95)

- Temporal holdout (steps 1–355 → 356–743; fraud 1.753% → 7.361%): PR-AUC
  1.0000, hard recall 0.9714, coverage fraud 98.47%, review **3.702%**, all
  4,237 frauds caught.
- Destination-disjoint (40,353 unseen receivers): PR-AUC 1.0000, hard recall
  1.0000, coverage fraud 98.94%, review **4.322%**, all 1,608 frauds caught.

### Handoff artifacts

- Model card / package: `ml/training/package/` (`model_card.md`,
  `uncertainty_config.json`, `parity_cases.json`, `metrics_summary.json`).
- Feature contract: `ml/training/docs/feature_list_v1.md` (v1.2, frozen; V2.3
  companion).
- Public model releases: **`model-v1.0.0`** and **`model-v1.1.0`** (V2.3 R5
  metrics/config; latest) — see
  `https://github.com/Oubay-S/fintech-mlops-platform/releases/tag/model-v1.1.0`.
- Serving parity: 6/6 golden cases, `max |Δ| = 0.0`; serving docs:
  `docs/mlops-serving-team-handoff.md`.
- Visualisations: `ml/visualization/data/{pca,tsne,umap}.json` (5,000 points).

### Limitations (must be read with every result)

1. **Trivial PaySim rule:** `amount == oldbalanceOrg` is 100% fraud and covers
   ~98% of frauds; the headline score reflects the simulator, not model skill.
2. **Broken PaySim balances:** the accounting identity holds on only ~20% of
   rows; the app computes consistent balances, so original-balance scores are
   optimistic.
3. **No sender history:** 99.85% of originators appear once; velocity features
   are impossible.
4. **Single fraud pattern:** account-drain takeover in two transaction types.
5. **Temporal drift:** the late-period fraud rate is ~7.36%; the temporal
   holdout is the realistic drift check.
6. **Prevalence shift:** app-valid traffic has a ~2.9% fraud rate, not the
   0.129% all-types / 0.297% in-scope rate.
7. **Full-drain UX (decided):** keep R3 reject for a whole-balance drain and
   document the limitation; near-drain R5 covers 95–99% at ratio 0.95. The
   legitimate-user UX is deferred to a future product iteration.
8. **Synthetic data only:** not validated on real money, real users, or unseen
   real-world mule behaviour.

### Load testing (Locust)

`ml/load-tests/locustfile.py` implements **Normal 20 RPS → High 100 RPS →
Overload 300 RPS → Recovery 20 RPS** against the public API, with fresh
`Idempotency-Key` per logical request and a V2.3 amount-ratio distribution
(including 2% near-drain). First run completed on local Docker Compose:
23,949 requests, 0 server 5xx, but ML Serving's single worker saturated at
High/Overload and **83.5%** of transfers fell back to `SERVICE_DEGRADED`; the
report identifies sizing and scenario fixes (now committed) and recommends a
Kubernetes/gateway re-run. See `docs/load-test-report.md`.

---

## 📂 Repository Layout

```
fintech-mlops-platform/
├── services/               # Microservices Spring Boot (Role 1 & Role 2)
│   ├── api-gateway/        # Spring Cloud Gateway (:8080)
│   ├── auth-service/       # Authentication, RS256 JWKS (:8081)
│   ├── customer-service/   # Profiles & receiver lookup (:8082)
│   ├── transaction-service/# Wallets, append-only ledger, transfers (:8083)
│   ├── risk-service/       # Decision policy R1-R6, review queue (:8084)
│   ├── notification-service/# Notifications & Mailpit email (:8085)
│   └── audit-service/      # Append-only audit trail (:8086)
├── ml/                     # ML & Data Science (Roles 4 & 5)
│   ├── common/             # Preprocessing & shared PaySim feature logic
│   ├── training/           # Model benchmark & statistical tests (Friedman/Wilcoxon)
│   ├── pipeline/           # MLflow training -> evaluation -> registry pipeline
│   ├── serving/            # FastAPI model serving service (:8000)
│   ├── visualization/      # Precomputed PCA, t-SNE, UMAP coordinates (JSON)
│   └── load-tests/         # Python Locust load testing scenarios
├── frontend/               # React 18 + Vite dashboard (Role 2)
├── k8s/                    # Kubernetes manifests (Role 3)
│   ├── base/               # Kustomize base deployments & services
│   ├── overlays/dev/       # Development overlays (reduced replicas)
│   ├── overlays/prod/      # Production overlays (HPA & probes active)
│   ├── data/               # Postgres, MinIO, MLflow manifests
│   ├── monitoring/         # Prometheus, Alertmanager, Grafana values & dashboards
│   └── ingress/            # Unified Nginx Ingress routing
├── infra/                  # Infrastructure scripts & SQL initializations
│   └── docker/postgres/    # Automatic 6-schema initialization script
├── scripts/                # Repository maintenance & automation scripts
├── docs/                   # Engineering standards, conventions & guides
│   ├── conventions.md      # Port allocations, image standards, week 1 decisions
│   ├── workflow-guide.md   # Step-by-step GitHub issues & PR workflow guide
│   ├── local-dev.md        # Detailed Docker Compose local dev guide
│   └── dockerfiles-templates.md # Official Dockerfile templates for all services
├── docker-compose.yml      # Local dev stack (Postgres, MinIO, MLflow, Rabbit, Mailpit)
├── Makefile                # Raccourcis make up / down / logs
└── README.md               # Main project documentation (this file)
```

---

## 📚 Documentation Index

1. **Architecture & System Specification:** [APPLICATION_CONCEPTION_PLAN V2.3.md](APPLICATION_CONCEPTION_PLAN%20V2.3.md)
2. **Technical Conventions & Port Standards:** [docs/conventions.md](docs/conventions.md)
3. **Team Workflow & Pull Request Guide:** [docs/workflow-guide.md](docs/workflow-guide.md)
4. **Local Infrastructure Guide:** [docs/local-dev.md](docs/local-dev.md)
5. **Dockerfile Containerization Templates:** [docs/dockerfiles-templates.md](docs/dockerfiles-templates.md)
6. **Contribution Guidelines:** [CONTRIBUTING.md](CONTRIBUTING.md)
7. **ML Benchmark & Statistical Validation:** [ml/training/docs/benchmark_report.md](ml/training/docs/benchmark_report.md), [statistical_validation.md](ml/training/docs/statistical_validation.md)
8. **Conformal + Decision Policy:** [ml/training/docs/conformal_decision_report.md](ml/training/docs/conformal_decision_report.md)
9. **Model Card & Package:** [ml/training/package/model_card.md](ml/training/package/model_card.md)
10. **MLOps Serving Handoff / Runbook:** [docs/mlops-serving-team-handoff.md](docs/mlops-serving-team-handoff.md), [docs/mlops-serving-runbook.md](docs/mlops-serving-runbook.md)
11. **Load Test Scenarios & Report:** [ml/load-tests/README.md](ml/load-tests/README.md), [docs/load-test-report.md](docs/load-test-report.md)
12. **Role 4 Demo Script (5 min):** [docs/role4-demo-script.md](docs/role4-demo-script.md)
13. **Interactive Project Roadmap:** [GitHub Projects Kanban Board](https://github.com/users/Oubay-S/projects/1)

---

## 📄 License
Academic project — LSI 2026/2027 — All rights reserved.
