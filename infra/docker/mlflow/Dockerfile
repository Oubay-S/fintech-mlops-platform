# Rebuild MLflow on python:3.11-slim (Debian bookworm/trixie) instead of the
# upstream ghcr.io/mlflow/mlflow:v2.16.2 (Debian 11, old OS + Python 3.10
# dependency set flagged with 16 CRITICAL CVEs by Trivy).
FROM python:3.11-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

# Every package is pinned explicitly (no unpinned pip installs):
# - mlflow==3.19.0 fixes the mlflow CVEs (CVE-2026-* fixed through 3.18) and
#   accepts pyarrow 26.0.1 (3.11.1 pinned pyarrow<24, conflicting with the
#   CVE-2026-111497 fix in pyarrow 26.0.1)
# - gunicorn is required by `mlflow server --workers`
# - pillow 13.0.0 / GitPython 3.1.59 / certifi 2026.11.20 fix CRITICAL CVEs
#   flagged in the old image (CVE-2026-*)
# - psycopg2-binary + boto3 provide the PostgreSQL store and MinIO/S3 client.
RUN pip install --no-cache-dir --upgrade pip && \
    pip install --no-cache-dir \
      "mlflow==3.19.0" \
      "pyarrow==26.0.1" \
      "numpy==2.2.6" \
      "gunicorn==25.3.0" \
      "psycopg2-binary==2.9.13" \
      "boto3==1.35.90" \
      "pillow==13.0.0" \
      "GitPython==3.1.59" \
      "certifi==2026.11.20"

COPY entrypoint.sh /usr/local/bin/mlflow-entrypoint.sh
RUN chmod +x /usr/local/bin/mlflow-entrypoint.sh

EXPOSE 5000

ENTRYPOINT ["/usr/local/bin/mlflow-entrypoint.sh"]
