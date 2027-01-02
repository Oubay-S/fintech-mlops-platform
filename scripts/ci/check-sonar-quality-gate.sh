#!/usr/bin/env bash
# Issue #59: enforce the project's quality-gate thresholds that are not part of
# the default SonarCloud "Sonar way" gate:
#   - Coverage on New Code >= 70 %
#   - 0 new Blocker violations, 0 new Critical violations
# Queries the public SonarCloud measures API for the analyzed PR/branch.
set -euo pipefail

HOST="${SONAR_HOST_URL:-https://sonarcloud.io}"
PROJECT_KEY="${SONAR_PROJECT_KEY:-Oubay-S_fintech-mlops-platform}"
MIN_COVERAGE="${SONAR_MIN_NEW_COVERAGE:-70}"
METRICS="new_coverage,new_lines_to_cover,new_blocker_violations,new_critical_violations"

if [ -n "${SONAR_MEASURES_FILE:-}" ]; then
  JSON="$(cat "$SONAR_MEASURES_FILE")"
  SCOPE="fixture:${SONAR_MEASURES_FILE}"
else
  PARAMS=(--get "$HOST/api/measures/component"
    --data-urlencode "component=$PROJECT_KEY"
    --data-urlencode "metricKeys=$METRICS")
  if [ -n "${SONAR_PULL_REQUEST:-}" ]; then
    PARAMS+=(--data-urlencode "pullRequest=$SONAR_PULL_REQUEST")
    SCOPE="PR #${SONAR_PULL_REQUEST}"
  elif [ -n "${SONAR_BRANCH:-}" ]; then
    PARAMS+=(--data-urlencode "branch=$SONAR_BRANCH")
    SCOPE="branch ${SONAR_BRANCH}"
  else
    SCOPE="project ${PROJECT_KEY}"
  fi
  JSON="$(curl -fsS -m 60 "${PARAMS[@]}")"
fi

SONAR_JSON="$JSON" python3 - "$MIN_COVERAGE" "$SCOPE" <<'PY'
import json
import os
import sys

min_coverage = float(sys.argv[1])
scope = sys.argv[2]
payload = json.loads(os.environ["SONAR_JSON"])
component = payload.get("component", {})
measures = {m["metric"]: m for m in component.get("measures", [])}

def value(metric):
    m = measures.get(metric)
    if not m:
        return None
    if "value" in m:
        return m["value"]
    periods = sorted(m.get("periods") or [], key=lambda p: p.get("index", 0))
    return periods[-1].get("value") if periods else None

new_coverage = value("new_coverage")
new_lines = value("new_lines_to_cover")
new_blockers = value("new_blocker_violations")
new_criticals = value("new_critical_violations")

def as_float(v, default=0.0):
    try:
        return float(v)
    except (TypeError, ValueError):
        return default

lines = as_float(new_lines, 0.0)
blockers = as_float(new_blockers, 0.0)
criticals = as_float(new_criticals, 0.0)

print(f"[sonar-gate] {scope}: new_lines_to_cover={new_lines!r} "
      f"new_coverage={new_coverage!r} new_blocker={new_blockers!r} "
      f"new_critical={new_criticals!r} (min coverage {min_coverage:.0f}%)")

failed = False
if blockers > 0 or criticals > 0:
    print("[sonar-gate] FAIL: new Blocker/Critical violations must be 0")
    failed = True
if lines > 0:
    if new_coverage is None:
        print("[sonar-gate] FAIL: new code lines to cover > 0 but no coverage data was imported")
        failed = True
    elif as_float(new_coverage, -1.0) < min_coverage:
        print(f"[sonar-gate] FAIL: coverage on new code "
              f"{as_float(new_coverage):.2f}% < {min_coverage:.0f}%")
        failed = True
if failed:
    sys.exit(1)
print("[sonar-gate] PASS")
PY
