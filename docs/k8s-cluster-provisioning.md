# Kubernetes Cluster Provisioning & Validation (Issue #14)

This guide covers provisioning and validating the Kubernetes cluster used by the FinTech MLOps
Platform: the local **Minikube** target (budget workstation) and the **k3s on NVIDIA Brev**
target (`fintech-k3s`, 32 GB RAM) used for full-stack validation, monitoring and CD.

> **Hardware rule (updated 2027-01-02):** the local workstation now has **24 GB RAM** (up
> from 8 GB), which is enough to run the full data + platform + monitoring stack locally
> (Compose `--profile app`, and Minikube with `--cpus=4 --memory=12288`). The Brev k3s
> instance (`fintech-k3s`, 32 GB RAM) remains the target for CD / Argo CD and full-load
> validation (all services, Prometheus, Grafana, Alertmanager, chaos). On a shared or older
> 8 GB machine, keep Minikube for smoke tests only.

---

## 1. Local target — Minikube

Prerequisites: Docker Desktop (or another Docker driver), `kubectl`, `minikube`, `helm`.

```bash
# 4 vCPU / 12 GB fits the upgraded 24 GB local workstation.
minikube start --cpus=4 --memory=12288 --driver=docker --addons=ingress,metrics-server
kubectl config use-context minikube

# Verify metrics-server and node resources
kubectl top nodes
kubectl get pods -n kube-system | grep -E 'ingress|metrics-server'
```

### Smoke test (Ingress + HPA + metrics-server)

```bash
kubectl apply -k k8s/base/_smoke-test
kubectl -n platform rollout status deployment --timeout=180s
kubectl get ingress,hpa -n platform
# Wait 1-2 minutes for metrics-server to feed CPU metrics to the HPA:
kubectl top pods -n platform
kubectl get hpa -n platform
# Ingress: map fintech.local to the Minikube IP (or use `minikube tunnel` / port-forward)
kubectl get ingress fintech-ingress -n platform
```

Delete the smoke-test resources when done:

```bash
kubectl delete -k k8s/base/_smoke-test
```

> With the 24 GB workstation, the complete stack (data + platform + monitoring via
> `k8s/monitoring/values-dev.yaml`) can be deployed on Minikube using
> `--cpus=4 --memory=12288`; alternatively start the app with
> `docker compose --profile app up -d --build` (see `docs/local-dev.md`). Use Brev k3s for
> CD / Argo CD and full-load validation on the 32 GB target.

---

## 2. Cloud target — k3s on NVIDIA Brev (`fintech-k3s`)

Target instance: `n2d-standard-8` (8 vCPU, 32 GB RAM), Ubuntu 22.04, k3s single node.

```bash
# On the Brev instance (one-time provisioning):
curl -sfL https://get.k3s.io | INSTALL_K3S_EXEC="--write-kubeconfig-mode 644 --disable traefik" sh -
export KUBECONFIG=/etc/rancher/k3s/k3s.yaml

# Ingress controller (nginx) + metrics-server
kubectl apply -f https://raw.githubusercontent.com/kubernetes/ingress-nginx/controller-v1.12.0/deploy/static/provider/baremetal/deploy.yaml
kubectl apply -f https://github.com/kubernetes-sigs/metrics-server/releases/latest/download/components.yaml

kubectl get nodes -o wide
kubectl top nodes
kubectl get pods -n ingress-nginx
kubectl get pods -n kube-system | grep metrics-server
```

From the workstation, access the instance with the Brev CLI (`brev ls`,
`brev shell fintech-k3s`) or SSH (`ssh -F ~/.brev/ssh_config fintech-k3s`), and install Helm
on the instance (`https://get.helm.sh/helm-v3.16.4-linux-amd64.tar.gz`).

---

## 3. Reproducible deployment sequence

All manifests are applied through the Role 3 scripts (PowerShell 5.1 compatible). They accept
a kubeconfig through the standard `KUBECONFIG` environment variable, so they can target
Minikube or Brev from a workstation.

### 3.1 Prepare `.env`

```bash
cp .env.example .env
# Required for Kubernetes: RabbitMQ rejects the built-in `guest` user on network connections.
# Set a non-guest user (e.g. RABBITMQ_USER=fintech) and a real RABBITMQ_PASSWORD.
# Keep RISK_REVIEW_MAX_OPEN=500 (V2.3 review-queue backpressure cap).
```

`scripts/k8s-secrets.ps1` rejects `RABBITMQ_USER=guest` by default; `-AllowGuestRabbitMq` exists
only for a local throwaway cluster. The dummy Compose default (`guest`) remains unchanged in
`docker-compose.yml` so existing local Docker volumes keep working.

### 3.2 Secrets

```powershell
pwsh ./scripts/k8s-secrets.ps1 -EnvFile .env
# Optional validation without touching the cluster:
pwsh ./scripts/k8s-secrets.ps1 -EnvFile .env -DryRun
```

Creates/updates in namespace `data`: `postgres-credentials`, `minio-credentials`,
`rabbitmq-credentials` (non-`guest`); in namespace `platform`: `platform-db-credentials`,
`platform-service-secrets`, `platform-auth-jwt`. Secrets are never printed.

### 3.3 Bootstrap the stack

```powershell
pwsh ./scripts/k8s-bootstrap.ps1 -Overlay k8s/overlays/dev -EnvFile .env
# Full prod-like overlay on Brev (PDB, 2 replicas, TLS annotations):
# pwsh ./scripts/k8s-bootstrap.ps1 -Overlay k8s/overlays/prod -EnvFile .env
```

`k8s-bootstrap.ps1` waits for data workloads, runs the MLflow seed Job, applies the overlay,
waits for all platform Deployments and applies the `/viz/*` ConfigMaps with
`kubectl apply --server-side --force-conflicts` (the JSON files are ~370 KB each, above the
256 KB client-side `last-applied-configuration` annotation limit).

### 3.4 Monitoring

```powershell
# Create the Grafana admin Secret out of band, or pass -GrafanaAdminPassword.
pwsh ./scripts/k8s-monitoring.ps1 -ValuesFile k8s/monitoring/values-dev.yaml
# On Brev:
pwsh ./scripts/k8s-monitoring.ps1 -ValuesFile k8s/monitoring/values-prod.yaml
```

The script ensures the namespace and the `grafana-admin-credentials` Secret exist **before**
running `helm upgrade --install kube-prometheus-stack --wait`, then applies `k8s/monitoring`
server-side (values: `values-dev.yaml` for the local workstation with 24 GB RAM and
conservative requests, `values-prod.yaml` for Brev with PVCs).

Bash equivalent on the Brev instance (no PowerShell required):

```bash
export KUBECONFIG=/etc/rancher/k3s/k3s.yaml
kubectl create namespace monitoring --dry-run=client -o yaml | kubectl apply -f -
kubectl -n monitoring create secret generic grafana-admin-credentials \
  --from-literal=admin-user=admin --from-literal=admin-password="<out-of-band-secret>" \
  --dry-run=client -o yaml | kubectl apply -f -
helm repo add prometheus-community https://prometheus-community.github.io/helm-charts
helm repo update prometheus-community
helm upgrade --install kube-prometheus-stack prometheus-community/kube-prometheus-stack \
  -n monitoring -f k8s/monitoring/values-prod.yaml --wait --timeout 8m
kubectl apply --server-side -k k8s/monitoring
```

---

## 4. Health verification

```bash
# Workloads
kubectl get pods -A
kubectl get pods -n data
kubectl get pods -n platform
kubectl get pods -n monitoring

# No CrashLoopBackOff / OOMKilled expected
kubectl get pods -A --field-selector=status.phase!=Running | grep -v Completed || true
kubectl top nodes
kubectl top pods -n platform

# Autoscaling, ingress, services
kubectl get hpa -n platform
kubectl get ingress -n platform
kubectl get svc -n platform

# Monitoring
kubectl -n monitoring port-forward svc/kube-prometheus-stack-prometheus 9090:9090 &
# http://localhost:9090/targets -> all fintech targets UP
kubectl -n monitoring port-forward svc/kube-prometheus-stack-grafana 3000:80 &
# http://localhost:3000 -> 4 FinTech dashboards loaded
kubectl -n data port-forward svc/mailpit 8025:8025 &
# http://localhost:8025 -> Alertmanager notifications received
```

Expected monitoring state: 14/14 fintech targets UP (`api-gateway`, 6 Spring backends with
their replicas, 2 `ml-serving`, `postgres-exporter`), `fintech-platform-alerts` +
`fintech-ml-serving-alerts` loaded, 4 dashboards provisioned by the Grafana sidecar.

### Troubleshooting: RabbitMQ on an existing volume

RabbitMQ reads `RABBITMQ_DEFAULT_USER` / `RABBITMQ_DEFAULT_PASS` only when initialising an
empty data directory. If `rabbitmq-0` was previously created with `guest` or has a corrupted
PVC, changing the Kubernetes Secret is not enough: recreate **only** the RabbitMQ volume
(never touch Postgres or MinIO) and let the StatefulSet initialise with the new Secret:

```bash
kubectl -n data scale statefulset rabbitmq --replicas=0
kubectl -n data delete pvc rabbitmq-data-rabbitmq-0
kubectl -n data scale statefulset rabbitmq --replicas=1
kubectl -n data rollout status statefulset/rabbitmq --timeout=300s
kubectl -n data logs statefulset/rabbitmq --tail=40
```

---

## 5. Live validation evidence — Brev `fintech-k3s` (2027-01-01)

Validated on the Brev `fintech-k3s` instance (`n2d-standard-8`, 8 vCPU, 32 GiB RAM, k3s
v1.37.4+k3s1, ingress-nginx, metrics-server) with branch
`feat/role3-k8s-infra-hardening`:

- **Secrets**: `data/rabbitmq-credentials` and `platform/platform-service-secrets` use
  non-`guest` user `fintech`; the `rabbitmq-0` PVC (`rabbitmq-data-rabbitmq-0`, previously in
  `CrashLoopBackOff` with a bad `.erlang.cookie` permission) was recreated in isolation while
  Postgres/MinIO PVCs were untouched. `rabbitmqctl list_users` shows `fintech [administrator]`
  and `rabbitmqctl list_connections` shows 6 `running` AMQP connections authenticated as
  `fintech` from the platform services.
- **MLflow**: runs with `--workers 2` and `limits.memory: 768Mi` (verified in the Deployment
  spec after rollout); `1/1 Running`, no `OOMKilled` after restart.
- **Data layer**: `postgres-0`, `minio-0`, `rabbitmq-0`, `mlflow`, `mailpit`,
  `postgres-exporter` all `1/1 Running`; init/seed Jobs `Completed`; **0 pod in
  `CrashLoopBackOff`, `OOMKilled` or `Error`** across `data`, `platform`, `monitoring`.
- **Platform**: `api-gateway` + 6 Spring backends + `ml-serving` all ready (six Spring
  Deployments rolled out after the RabbitMQ secret update); `kubectl get hpa -n platform`
  reports live CPU percentages (`api-gateway` 5%, `ml-serving` 0%, `risk-service` 5%,
  `transaction-service` 30%, target 60%, metrics-server functional).
- **Backpressure**: `RISK_REVIEW_MAX_OPEN=500` present in `platform-config` and observed in
  the running `risk-service` pod environment (`RISK_REVIEW_MAX_OPEN=500`).
- **Monitoring**: `kube-prometheus-stack` (`values-prod.yaml`) deployed with Prometheus 10Gi,
  Grafana 2Gi and Alertmanager 2Gi PVCs `Bound`; **all active fintech Prometheus targets UP
  (10/10, 0 down, 0 unknown at the current 1-replica HPA minimum — 14/14 when replicas scale
  to 3)** covering `api-gateway:8080`, `auth-service:8081`, `customer-service:8082`,
  `transaction-service:8083`, `risk-service:8084`, `notification-service:8085`,
  `audit-service:8086`, `ml-serving:8000`, `postgres-exporter:9187`; 4 FinTech Grafana
  dashboards loaded, Alertmanager E2E alert received in Mailpit.
- **Ingress**: `kubectl get ingress -n platform` exposes `fintech-ingress` (`/api` →
  `api-gateway:8080`, `/` → `frontend:80`, no rewrite — D2 preserved).
- **`kubectl top nodes`**: reports `fintech-k3s` CPU 15% / memory 23% (metrics-server healthy).
