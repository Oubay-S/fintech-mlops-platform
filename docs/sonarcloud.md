# SonarCloud Analysis & Coverage Gate (#59)

## Scope

The CI workflow `.github/workflows/ci.yml` contains a blocking `SonarCloud Analysis & Quality Gate` job (required through `CI Quality Gate Status`):

- analyzes the Java services (`services/`), Python ML pipeline/serving (`ml/`) and the React frontend (`frontend/`) using `sonar-project.properties`;
- imports JaCoCo XML coverage produced by the Maven reactor (`backend-services`) via the `jacoco-coverage` workflow artifact and Python coverage (`pytest-cov` XML) from the `ml-services` job via the `python-coverage` artifact;
- runs `SonarSource/sonarqube-scan-action` and blocks the PR with `SonarSource/sonarqube-quality-gate-action` (`pollingTimeoutSec: 600`).

The SonarCloud project already exists: organization `oubay-s`, project key `Oubay-S_fintech-mlops-platform` (`https://sonarcloud.io/project/overview?id=Oubay-S_fintech-mlops-platform`).

## Authentication — secretless OIDC (primary)

SonarCloud supports **secretless analysis** through GitHub Actions OIDC. The workflow requests an ephemeral GitHub OIDC token (`permissions: id-token: write`) and `SonarSource/sonarqube-auth-action` exchanges it for a short-lived, project-scoped SonarCloud token; no `SONAR_TOKEN` secret is stored in the repository.

One-time SonarCloud organization setting (admin):

1. Open **SonarCloud → Administration → Organization settings → Analysis**.
2. Enable **Secretless analysis** for **GitHub Actions**.
3. Ensure the repository `Oubay-S/fintech-mlops-platform` is bound to the project `Oubay-S_fintech-mlops-platform` through the SonarCloud GitHub integration.

Without this toggle, the auth step fails with `Access denied` (`No GitHub OIDC token is available` means `id-token: write` is missing or the run comes from a fork PR, which GitHub does not allow to request an OIDC token).

## Fallback — `SONAR_TOKEN` secret

If secretless analysis is unavailable (for example fork pull requests, where GitHub does not grant `id-token: write`), create a SonarCloud token (My Account → Security → Generate Tokens) and store it as the repository secret `SONAR_TOKEN` (Settings → Secrets and variables → Actions). The workflow automatically uses `steps.sonar-auth.outputs.sonar-token || secrets.SONAR_TOKEN`, and the `sonar.organization` / `sonar.projectKey` defaults in `sonar-project.properties`/the scan args cover the fallback path.

Never commit a token or print it in logs.

## Coverage — JaCoCo (cross-team PR Role 1)

`services/pom.xml` (separate cross-team PR, tagged Role 1) configures `jacoco-maven-plugin`:

- `prepare-agent` instruments Surefire (`@{argLine} -Dnet.bytebuddy.experimental=true`);
- `report` writes `services/*/target/site/jacoco/jacoco.xml` during `verify`;
- `check` enforces **≥ 70 % line coverage** on `com/fintech/*/service/**` and `com/fintech/*/domain/**` during `verify`.

`backend-services` uploads the XML reports as the `jacoco-coverage` artifact; the Sonar job downloads it under `services/` and `sonar-project.properties` lists the 8 report paths.

Python coverage is generated in `ml-services` with `pytest ml/ -q --cov=ml --cov-report=xml:python-coverage.xml` (`pytest-cov==6.0.0` installed CI-only), uploaded as the `python-coverage` artifact and imported through `sonar.python.coverage.reportPaths=python-coverage.xml`. One-off training/EDA CLI scripts and visualization export entrypoints are excluded from *coverage* only (`sonar.coverage.exclusions=ml/training/scripts/**,ml/training/eda/**,ml/visualization/export_*.py`); they are still analyzed for bugs/security. Coverage is enforced on the reusable libraries (`ml/ieee`, `ml/common`, `ml/serving`, `ml/pipeline`).

Run locally with:

```bash
docker run --rm -v "${PWD}:/workspace" -w /workspace \
  maven:3.9-eclipse-temurin-21 mvn -B -ntp -f services/pom.xml clean verify
# HTML/XML reports: services/*/target/site/jacoco/
```

## Quality gate

The SonarCloud quality gate is evaluated by `SonarSource/sonarqube-quality-gate-action`; a failed gate fails the `sonarcloud` job and therefore `CI Quality Gate Status` (required check on `main`). The project uses the SonarCloud **Sonar way** gate. On the first `main` analysis with coverage it enforced:

- reliability / security / maintainability ratings A on new code (0 new bug/vulnerability);
- **Coverage on New Code ≥ 80 %** (stricter than the issue's ≥ 70 % floor);
- new duplicated lines density ≤ 3 %;
- 100 % of new security hotspots reviewed.

On top of that, the CI job runs `scripts/ci/check-sonar-quality-gate.sh` on pull requests. It queries the public SonarCloud measures API for the analyzed PR and fails explicitly if:

- **Coverage on New Code < 70 %** while `new_lines_to_cover > 0` (missing coverage data also fails);
- **new Blocker or Critical violations > 0**.

Together with the JaCoCo `check` rule (≥ 70 % line coverage on `service`/`domain` packages at every `mvn verify`), this enforces issue #59's thresholds without needing a custom SonarCloud quality-gate configuration.

Local check of the script against fixtures (pass / low coverage / blocker):

```bash
# pass: 85% new coverage, no blockers
SONAR_MEASURES_FILE=/tmp/measures-pass.json bash scripts/ci/check-sonar-quality-gate.sh
# fail: 40% new coverage
SONAR_MEASURES_FILE=/tmp/measures-low-coverage.json bash scripts/ci/check-sonar-quality-gate.sh
```

To inspect a run: GitHub Actions → `CI Quality Gate` → `SonarCloud Analysis & Quality Gate`, or the SonarCloud PR overview.

## Proof (2027-01-02)

| Evidence | Result |
|---|---|
| PR #106 — `SonarCloud Analysis & Quality Gate` | **pass** (1m01s): secretless OIDC auth, scan, Sonar way gate, new-code script step PASS; `SonarCloud Code Analysis` pass; `CI Quality Gate Status` pass |
| PR #106 — SonarCloud measures | project coverage imported from JaCoCo: **48.3 %** (8 739 lines, 4 595 uncovered); 0 bugs / 0 vulnerabilities / 0 code smells; `new_blocker_violations=0`, `new_critical_violations=0` |
| PR #107 (cross-team `services/pom.xml`) — `Backend Microservices (Java 21)` | **pass** (4m05s): JaCoCo 0.8.16 report + ≥ 70 % LINE check on `com/fintech/*/service/**` and `com/fintech/*/domain/**` green on all 9 modules; XML artifact uploaded |
| PR #109 (throwaway, closed) — uncovered Python module | `ML & MLOps Pipeline` pass, `SonarCloud Code Analysis` pass, but **`SonarCloud Analysis & Quality Gate` fail**: `new_lines_to_cover=8`, `new_coverage=0.0 % < 70 %` (script step exit 1) |
| First `main` CI after #106 (`23c1093`) | **Sonar way gate FAILED**: `new_coverage=63.7 % < 80 %` (1 795 new lines to cover / 579 uncovered vs the previous main analysis from 2026-12-20); this demonstrates the quality gate is blocking |
| `main` `0d1b730` (k8s-only, before #110) | Failed with `new_coverage=0.0 %`: `backend-services` was skipped so no JaCoCo artifact was uploaded and Sonar overwrote main coverage with 0 % |
| #110 fix (`7baab96`) | `backend-services` now runs on every CI trigger (Java binaries + JaCoCo artifact always present) and the scan sends `-Dsonar.projectVersion=<sha>`; the versioned analysis `7baab96` becomes the previous-version baseline for the next `main` analysis |
| Local script fixtures | 85 % → PASS; 40 % → FAIL; 1 new Blocker → FAIL |

Raw evidence (SonarCloud API JSON, job logs, PR checks, fixture outputs) is archived under `.ai/evidence/sonar-20270102/`.
