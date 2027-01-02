# SonarCloud Analysis & Coverage Gate (#59)

## Scope

The CI workflow `.github/workflows/ci.yml` contains a blocking `SonarCloud Analysis & Quality Gate` job (required through `CI Quality Gate Status`):

- analyzes the Java services (`services/`), Python ML pipeline/serving (`ml/`) and the React frontend (`frontend/`) using `sonar-project.properties`;
- imports JaCoCo XML coverage produced by the Maven reactor (`backend-services`) via the `jacoco-coverage` workflow artifact;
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

`backend-services` uploads the XML reports as the `jacoco-coverage` artifact; the Sonar job downloads it under `services/` and `sonar-project.properties` lists the 8 report paths. Run locally with:

```bash
docker run --rm -v "${PWD}:/workspace" -w /workspace \
  maven:3.9-eclipse-temurin-21 mvn -B -ntp -f services/pom.xml clean verify
# HTML/XML reports: services/*/target/site/jacoco/
```

## Quality gate

The SonarCloud quality gate is evaluated by `SonarSource/sonarqube-quality-gate-action`; a failed gate fails the `sonarcloud` job and therefore `CI Quality Gate Status` (required check on `main`). The project uses the SonarCloud "Sonar way" gate (reliability/security/maintainability ratings A, 100 % security hotspots reviewed, 0 new bugs/vulnerabilities).

Because "Sonar way" does not include a coverage condition by default, the CI job adds a second blocking step, `scripts/ci/check-sonar-quality-gate.sh`, which queries the public SonarCloud measures API for the analyzed PR/branch and fails if:

- **Coverage on New Code < 70 %** (while `new_lines_to_cover > 0`; missing coverage data also fails);
- **new Blocker or Critical violations > 0**.

Together with the JaCoCo `check` rule (≥ 70 % line coverage on `service`/`domain` packages at every `mvn verify`), this enforces the issue #59 threshold without needing a custom SonarCloud quality-gate configuration.

Local check of the script against fixtures (pass / low coverage / blocker):

```bash
# pass: 85% new coverage, no blockers
SONAR_MEASURES_FILE=/tmp/measures-pass.json bash scripts/ci/check-sonar-quality-gate.sh
# fail: 40% new coverage
SONAR_MEASURES_FILE=/tmp/measures-low-coverage.json bash scripts/ci/check-sonar-quality-gate.sh
```

To inspect a run: GitHub Actions → `CI Quality Gate` → `SonarCloud Analysis & Quality Gate`, or the SonarCloud PR overview.
