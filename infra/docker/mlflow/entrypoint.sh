#!/bin/sh
# Build the MLflow PostgreSQL backend URI with a percent-encoded password so
# local passwords containing reserved URI characters (@, :, /, #, %) work.
set -eu

: "${MLFLOW_DB_PASSWORD:=changeme_mlflow}"
: "${MINIO_BUCKET:=mlflow-artifacts}"
export MLFLOW_DB_PASSWORD MINIO_BUCKET

encoded_password="$(python -c 'import os, urllib.parse; print(urllib.parse.quote(os.environ["MLFLOW_DB_PASSWORD"], safe=""))')"
backend_store_uri="postgresql://mlflow_user:${encoded_password}@postgres:5432/mlflow"
artifact_root="s3://${MINIO_BUCKET}/"

# MLflow 3.x enables a localhost-only host-header security middleware by default.
# The server is ClusterIP-internal and reached as mlflow:5000 / pod IP probes,
# so allow service hosts explicitly (never exposed publicly).
exec mlflow server \
  --host 0.0.0.0 \
  --port 5000 \
  --workers 2 \
  --allowed-hosts "*" \
  --backend-store-uri "$backend_store_uri" \
  --default-artifact-root "$artifact_root"
