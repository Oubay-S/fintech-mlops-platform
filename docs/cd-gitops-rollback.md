# CD GitOps & Automated Rollback (Issue #58)

This document describes the continuous delivery chain for the FinTech MLOps Platform on the
Brev k3s cluster (`fintech-k3s`): Kustomize `brev` overlay, Argo CD App-of-Apps, the GitHub
Actions `cd.yml` workflow (GitOps PR + fallback direct kubectl), and the live rollback proof.

---

## 1. Architecture — Argo CD App-of-Apps

```
GitHub main (Oubay-S/fintech-mlops-platform)
  │
  ├─ k8s/overlays/brev/data      -> app-data        (sync-wave -10)  namespaces + data layer
  ├─ k8s/overlays/brev/platform  -> app-platform    (sync-wave   0)  platform + ingress
  └─ k8s/monitoring              -> app-monitoring  (sync-wave  10)  ServiceMonitors, rules, dashboards, exporter
                                         ▲
                         fintech-root (k8s/argocd/apps)
                         AppProject: fintech-platform
```

- **`k8s/overlays/brev/`**: pins the 9 GHCR images (`api-gateway`, 6 Spring services,
  `ml-serving`, `mlflow`) to an immutable commit SHA tag; `data/` also carries `mlflow-seed`'s
  `ml-serving` image. `data/` owns `base/namespaces` + `base/data`; `platform/` owns
  `base/platform` + `ingress`; the root overlay aggregates both for the fallback
  `kubectl apply --server-side -k k8s/overlays/brev`. Brev starts at `replicas: 1` with HPA
  `1–3` and `APP_GATEWAY_TRUST_PROXY_HEADERS=false` (no external TLS terminator yet).
- **`k8s/argocd/`**:
  - `projects/fintech-project.yaml`: `AppProject fintech-platform`, single source repo,
    destinations `argocd`, `data`, `platform`, `monitoring`; minimal cluster-scoped
    allowlist (`Namespace`, `ClusterRole`, `ClusterRoleBinding`, `IngressClass`).
  - `app-of-apps.yaml`: root `Application fintech-root` → path `k8s/argocd/apps`,
    `targetRevision: main`, `automated: { prune: true, selfHeal: true }`.
  - `apps/app-data.yaml` (wave `-10`), `app-platform.yaml` (wave `0`),
    `app-monitoring.yaml` (wave `10`): all `automated: { prune: true, selfHeal: true }`,
    `syncOptions: [CreateNamespace=true, ServerSideApply=true, RespectIgnoreDifferences=true]`.
  - `app-platform` ignores `/spec/replicas` for `apps/v1 Deployment` (HPA owns it).
  - `app-data` ignores `/spec/template` and `/spec/selector` for `batch/v1 Job` (immutable
    bootstrap/seed Jobs already completed on the cluster) and the brev data overlay adds
    `argocd.argoproj.io/sync-options: ServerSideApply=false` on those Jobs so Argo CD's
    dry-run does not fail on server-injected `controller-uid` labels.
- **Secrets are never managed by Argo CD**: `postgres-credentials`, `minio-credentials`,
  `rabbitmq-credentials`, `platform-*` and `grafana-admin-credentials` stay out of Git (created
  by `scripts/k8s-secrets.ps1` / `scripts/k8s-monitoring.ps1`). `prune: true` only removes
  resources tracked by Argo CD, so these out-of-band Secrets are never pruned.
- **Argo CD v3.6 server-side diff note**: `scripts/k8s-argocd.ps1` sets
  `controller.diff.server.side: "false"` in `argocd-cmd-params-cm` and restarts
  `argocd-application-controller`. Argo CD v3.6 otherwise evaluates server-side dry-run diffs,
  which reject immutable Jobs that already ran. Sync still uses `ServerSideApply=true`.

### Installation

```powershell
# Installs pinned Argo CD v3.6.7 (server-side), configures client-side diff, applies k8s/argocd,
# waits for argocd-server/application-controller and prints port-forward + password retrieval commands.
pwsh ./scripts/k8s-argocd.ps1 -ArgoCdVersion v3.6.7
```

The script never prints secrets. Retrieve the initial admin password manually:

```bash
kubectl -n argocd port-forward svc/argocd-server 8443:443
kubectl -n argocd get secret argocd-initial-admin-secret -o jsonpath='{.data.password}' | base64 -d
```

---

## 2. GitHub Actions workflow `.github/workflows/cd.yml`

Triggers:

- **`workflow_run`**: `CI Quality Gate` completed on `main` (success only). `ci.yml` already
  publishes the 9 GHCR images for that commit; `cd.yml` does not rebuild them.
- **`workflow_dispatch`**: inputs `image_tag` (defaults to `main` HEAD) and `mode`
  (`gitops` default, or `direct-kubectl` fallback).

Jobs:

1. **`verify-ghcr-images`**: checks all 9 images
   `ghcr.io/oubay-s/fintech-<service>:<tag>` exist in GHCR (`docker manifest inspect` after
   GHCR login).
2. **`gitops-update`**: updates every `newTag:` in `k8s/overlays/brev/data/kustomization.yaml`
   and `k8s/overlays/brev/platform/kustomization.yaml`, validates
   `kubectl kustomize k8s/overlays/brev`, then pushes branch
   `gitops/brev-images-<short-sha>` and opens/updates a PR
   `chore(deploy): pin Brev images to <short-sha>`. Direct pushes to protected `main` are
   never attempted. Anti-loop guard: when the triggering `workflow_run` HEAD is a previous
   GitOps bump/merge (`chore(deploy): pin Brev images…` or `…/gitops/brev-images`), the job
   exits without opening another PR. `persist-credentials: false`; credentials are only set up
   transiently via `gh auth setup-git` with `GITHUB_TOKEN`.
3. **`fallback-kubectl-deploy`** (`workflow_dispatch`, `mode=direct-kubectl`): decodes the
   `KUBECONFIG_BREV_B64` secret (fails clearly if missing), pins the images in the working
   tree, runs `kubectl apply --server-side --force-conflicts -k k8s/overlays/brev`, then for
   each of the 8 `platform` Deployments runs
   `kubectl -n platform rollout status deployment/<svc> --timeout=180s` and on failure
   executes `kubectl rollout undo deployment/<svc>` before exiting non-zero.

All actions are pinned by full commit SHA (`actions/checkout`,
`docker/login-action`, `azure/setup-kubectl`); permissions are least-privilege per job;
`cd.yml` passes `actionlint`.

To configure the fallback secret (out of band, never committed):

```bash
kubectl config view --raw --minify > kubeconfig.yaml   # from Brev
base64 -w0 kubeconfig.yaml | gh secret set KUBECONFIG_BREV_B64
```

---

## 3. Rollback strategy

- **GitOps**: revert/update the image `newTag` through a PR (same flow as a normal deploy);
  Argo CD syncs the previous healthy image automatically (`prune`/`selfHeal`).
- **Argo CD self-heal**: any manual drift (e.g. a bad image tag applied with `kubectl set
  image`) is detected as `OutOfSync` and automatically reverted by `selfHeal` within ~1 min.
- **Workflow fallback**: a failed rollout in `fallback-kubectl-deploy` invokes
  `kubectl rollout undo deployment/<svc>` immediately after the 180 s `rollout status` timeout
  and fails the job; the next GitOps sync restores the desired image from Git.
- **Manual immediate rollback**: `kubectl -n platform rollout undo deployment/<svc>` (used
  for the live proof below) or `argocd app rollback app-platform <history-id>`.

---

## 4. Live validation on Brev (`fintech-k3s`) — 2027-01-01

Environment: Brev `fintech-k3s` (n2d-standard-8, 32 GB RAM, k3s v1.37.4+k3s1), Argo CD v3.6.7
installed in namespace `argocd` via the server-side install manifest, `k8s/argocd` applied
and root + child Applications pointed at the validation branch
`test/role3-cd-gitops-live` (only `targetRevision` differs from committed `main` so Argo CD
can read `k8s/overlays/brev` before this PR is merged).

### App-of-Apps health

| Application | Sync | Health |
|---|---|---|
| `fintech-root` | `Synced` | `Healthy` |
| `app-data` (wave -10) | `Synced` | `Healthy` |
| `app-platform` (wave 0) | `Synced` | `Healthy` |
| `app-monitoring` (wave 10) | `Synced` | `Healthy` |

- `app-data` adopted the existing completed bootstrap/seed Jobs (`postgres-init`,
  `minio-init`, `mlflow-seed`) and re-created the TTL-expired `postgres-init` / `minio-init`
  Jobs once (both completed in 4 s); no immutable-field errors.
- `0` pod in `CrashLoopBackOff`, `OOMKilled`, `Error` or `ImagePullBackOff` across `data`,
  `platform`, `monitoring` and `argocd` after the validation.
- Argo CD pods (`argocd-server`, `argocd-application-controller-0`, `argocd-repo-server`,
  `argocd-redis`, `argocd-dex-server`, `argocd-notifications-controller`,
  `argocd-applicationset-controller`) all `Running`/`Ready`.

### Rollback proof (broken image tag → recovery)

Non-critical target: `Deployment/audit-service` in namespace `platform` (good image
`ghcr.io/oubay-s/fintech-audit-service:b5d2617e07559b0cf366ce3e58c70858fff8103c`).
For a deterministic observation window, `app-platform` automated sync was temporarily paused
(and root `selfHeal` temporarily disabled), then restored after the test.

1. **21:02:56 UTC** — injection:
   `kubectl -n platform set image deployment/audit-service audit-service=ghcr.io/oubay-s/fintech-audit-service:rollback-test-invalid`
2. **After 18 s (21:03:14 UTC)** — new pod
   `audit-service-7cf5bbb95b-9m5nd` is `0/1 ImagePullBackOff`; old pod keeps serving.
   `kubectl rollout status deployment/audit-service --timeout=5s` → **timeout / not healthy**.
3. **Argo CD detection** (hard refresh): `app-platform` → **`OutOfSync` / `Progressing`**,
   `audit-service` Deployment resource → `OutOfSync`.
4. **21:03:26 UTC** — rollback executed:
   `kubectl -n platform rollout undo deployment/audit-service` → `deployment.apps/audit-service rolled back`.
5. **Rollout recovery**: immediate (`0 s`), `deployment "audit-service" successfully rolled out`,
   pod `1/1 Running` with the original image `b5d2617…`.
6. **Argo CD recovery**: root sync restored child `syncPolicy` automation; `app-platform`
   refresh reached **`Synced` / `Healthy` after 6 s** — **total 36 s from injection to
   Synced/Healthy** (30 s observation/undo window + 6 s Argo refresh).
7. Final state: `fintech-root`, `app-data`, `app-platform`, `app-monitoring` all
   `Synced`/`Healthy`; `audit-service` `1/1 Running`; `0` broken pod.

An earlier uninstrumented injection confirmed Argo CD `selfHeal` also reverted the bad image
automatically within ~60 s without manual intervention (the deployed image was back to
`b5d2617…` on the next check).

> **Post-merge status:** committed manifests (`k8s/argocd/**`) target `main`; on the Brev
> cluster `fintech-root` and the three child Applications now target `main` as well and the
> temporary validation branch `test/role3-cd-gitops-live` has been deleted (all four apps
> `Synced` / `Healthy` on `main`).
>
> **GHCR tag resolution in `cd.yml`:** k8s/docs-only commits on `main` do not trigger
> `docker-publish` (path filters in `ci.yml`), so `verify-ghcr-images` walks the first-parent
> history from the triggering commit and reuses the most recent ancestor commit for which
> all 9 GHCR images exist (explicit `workflow_dispatch` `image_tag` bypasses this lookup).
> The anti-loop guard then skips opening another bump PR once a GitOps bump PR is merged.
