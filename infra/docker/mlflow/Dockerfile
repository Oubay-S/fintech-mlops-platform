FROM ghcr.io/mlflow/mlflow:v2.16.2

# Install PostgreSQL driver and AWS S3 SDK for MinIO artifact storage
RUN pip install --no-cache-dir psycopg2-binary boto3

COPY entrypoint.sh /usr/local/bin/mlflow-entrypoint.sh
RUN chmod +x /usr/local/bin/mlflow-entrypoint.sh

ENTRYPOINT ["/usr/local/bin/mlflow-entrypoint.sh"]
