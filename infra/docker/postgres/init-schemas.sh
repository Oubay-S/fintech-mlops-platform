#!/bin/sh
# ==============================================================================
# FinTech MLOps Platform - idempotent PostgreSQL bootstrap
# ==============================================================================
# Creates:
#   - the 6 isolated service schemas (auth, customer, transaction, risk,
#     notification, audit) and one dedicated LOGIN role per schema;
#   - the isolated `mlflow` database and `mlflow_user` role.
#
# Runs as a one-shot Compose service on EVERY `docker compose up`, so fresh
# volumes and pre-existing local volumes are both brought to the same state.
# Requires the bootstrap superuser (POSTGRES_USER, default fintech_user).
# ==============================================================================
set -eu

: "${PGHOST:=postgres}"
: "${PGPORT:=5432}"
: "${PGUSER:=fintech_user}"
: "${PGDATABASE:=fintech}"

: "${AUTH_DB_PASSWORD:=changeme_auth}"
: "${CUSTOMER_DB_PASSWORD:=changeme_customer}"
: "${TRANSACTION_DB_PASSWORD:=changeme_transaction}"
: "${RISK_DB_PASSWORD:=changeme_risk}"
: "${NOTIFICATION_DB_PASSWORD:=changeme_notification}"
: "${AUDIT_DB_PASSWORD:=changeme_audit}"
: "${MLFLOW_DB_PASSWORD:=changeme_mlflow}"

export PGHOST PGPORT PGUSER PGDATABASE

psql --no-psqlrc --set=ON_ERROR_STOP=1 \
  --set=app_db="$PGDATABASE" \
  --set=auth_pwd="$AUTH_DB_PASSWORD" \
  --set=customer_pwd="$CUSTOMER_DB_PASSWORD" \
  --set=transaction_pwd="$TRANSACTION_DB_PASSWORD" \
  --set=risk_pwd="$RISK_DB_PASSWORD" \
  --set=notification_pwd="$NOTIFICATION_DB_PASSWORD" \
  --set=audit_pwd="$AUDIT_DB_PASSWORD" \
  --set=mlflow_pwd="$MLFLOW_DB_PASSWORD" \
  <<'EOSQL'
-- ---------------------------------------------------------------------------
-- 1. Dedicated LOGIN roles (6 service roles + mlflow_user)
-- ---------------------------------------------------------------------------
-- Create missing roles, then normalize attributes and password on every run.
-- Pre-existing local volumes must not keep elevated privileges on these roles.
SELECT format('CREATE ROLE %I LOGIN', 'auth_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'auth_user')\gexec
ALTER ROLE auth_user WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'auth_pwd';

SELECT format('CREATE ROLE %I LOGIN', 'customer_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'customer_user')\gexec
ALTER ROLE customer_user WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'customer_pwd';

SELECT format('CREATE ROLE %I LOGIN', 'transaction_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'transaction_user')\gexec
ALTER ROLE transaction_user WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'transaction_pwd';

SELECT format('CREATE ROLE %I LOGIN', 'risk_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'risk_user')\gexec
ALTER ROLE risk_user WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'risk_pwd';

SELECT format('CREATE ROLE %I LOGIN', 'notification_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'notification_user')\gexec
ALTER ROLE notification_user WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'notification_pwd';

SELECT format('CREATE ROLE %I LOGIN', 'audit_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'audit_user')\gexec
ALTER ROLE audit_user WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'audit_pwd';

SELECT format('CREATE ROLE %I LOGIN', 'mlflow_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'mlflow_user')\gexec
ALTER ROLE mlflow_user WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'mlflow_pwd';

-- Remove every role membership from the managed roles. Otherwise a
-- pre-existing role could keep inherited privileges (e.g. pg_read_all_data)
-- even after its own attributes are normalized and PUBLIC is revoked.
DO $$
DECLARE
  managed_roles text[] := ARRAY[
    'auth_user', 'customer_user', 'transaction_user', 'risk_user',
    'notification_user', 'audit_user', 'mlflow_user'
  ];
  member_role text;
  granted_role text;
BEGIN
  FOREACH member_role IN ARRAY managed_roles
  LOOP
    FOR granted_role IN
      SELECT DISTINCT g.rolname
      FROM pg_catalog.pg_auth_members am
      JOIN pg_catalog.pg_roles g ON g.oid = am.roleid
      JOIN pg_catalog.pg_roles m ON m.oid = am.member
      WHERE m.rolname = member_role
    LOOP
      EXECUTE format('REVOKE %I FROM %I', granted_role, member_role);
    END LOOP;
  END LOOP;
END $$;

-- ---------------------------------------------------------------------------
-- 2. Six isolated schemas, each owned by its own service role
-- ---------------------------------------------------------------------------
CREATE SCHEMA IF NOT EXISTS auth AUTHORIZATION auth_user;
ALTER SCHEMA auth OWNER TO auth_user;
REVOKE ALL ON SCHEMA auth FROM PUBLIC;
GRANT ALL ON SCHEMA auth TO auth_user;
GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA auth TO auth_user;
GRANT ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA auth TO auth_user;
GRANT ALL PRIVILEGES ON ALL FUNCTIONS IN SCHEMA auth TO auth_user;

CREATE SCHEMA IF NOT EXISTS customer AUTHORIZATION customer_user;
ALTER SCHEMA customer OWNER TO customer_user;
REVOKE ALL ON SCHEMA customer FROM PUBLIC;
GRANT ALL ON SCHEMA customer TO customer_user;
GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA customer TO customer_user;
GRANT ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA customer TO customer_user;
GRANT ALL PRIVILEGES ON ALL FUNCTIONS IN SCHEMA customer TO customer_user;

CREATE SCHEMA IF NOT EXISTS transaction AUTHORIZATION transaction_user;
ALTER SCHEMA transaction OWNER TO transaction_user;
REVOKE ALL ON SCHEMA transaction FROM PUBLIC;
GRANT ALL ON SCHEMA transaction TO transaction_user;
GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA transaction TO transaction_user;
GRANT ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA transaction TO transaction_user;
GRANT ALL PRIVILEGES ON ALL FUNCTIONS IN SCHEMA transaction TO transaction_user;

CREATE SCHEMA IF NOT EXISTS risk AUTHORIZATION risk_user;
ALTER SCHEMA risk OWNER TO risk_user;
REVOKE ALL ON SCHEMA risk FROM PUBLIC;
GRANT ALL ON SCHEMA risk TO risk_user;
GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA risk TO risk_user;
GRANT ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA risk TO risk_user;
GRANT ALL PRIVILEGES ON ALL FUNCTIONS IN SCHEMA risk TO risk_user;

CREATE SCHEMA IF NOT EXISTS notification AUTHORIZATION notification_user;
ALTER SCHEMA notification OWNER TO notification_user;
REVOKE ALL ON SCHEMA notification FROM PUBLIC;
GRANT ALL ON SCHEMA notification TO notification_user;
GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA notification TO notification_user;
GRANT ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA notification TO notification_user;
GRANT ALL PRIVILEGES ON ALL FUNCTIONS IN SCHEMA notification TO notification_user;

CREATE SCHEMA IF NOT EXISTS audit AUTHORIZATION audit_user;
ALTER SCHEMA audit OWNER TO audit_user;
REVOKE ALL ON SCHEMA audit FROM PUBLIC;
GRANT ALL ON SCHEMA audit TO audit_user;
GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA audit TO audit_user;
GRANT ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA audit TO audit_user;
GRANT ALL PRIVILEGES ON ALL FUNCTIONS IN SCHEMA audit TO audit_user;

-- Reassign pre-existing tables/views/sequences (e.g. objects created on an
-- older local volume before per-schema roles existed) so Flyway migrations
-- continue to work with the schema owner role.
DO $$
DECLARE
  mapping record;
  obj record;
BEGIN
  FOR mapping IN
    SELECT * FROM (VALUES
      ('auth', 'auth_user'),
      ('customer', 'customer_user'),
      ('transaction', 'transaction_user'),
      ('risk', 'risk_user'),
      ('notification', 'notification_user'),
      ('audit', 'audit_user')
    ) AS t(schema_name, role_name)
  LOOP
    FOR obj IN
      SELECT tablename AS name FROM pg_catalog.pg_tables
      WHERE schemaname = mapping.schema_name
    LOOP
      EXECUTE format('ALTER TABLE %I.%I OWNER TO %I',
        mapping.schema_name, obj.name, mapping.role_name);
    END LOOP;
    FOR obj IN
      SELECT viewname AS name FROM pg_catalog.pg_views
      WHERE schemaname = mapping.schema_name
    LOOP
      EXECUTE format('ALTER VIEW %I.%I OWNER TO %I',
        mapping.schema_name, obj.name, mapping.role_name);
    END LOOP;
    FOR obj IN
      SELECT sequencename AS name FROM pg_catalog.pg_sequences
      WHERE schemaname = mapping.schema_name
    LOOP
      EXECUTE format('ALTER SEQUENCE %I.%I OWNER TO %I',
        mapping.schema_name, obj.name, mapping.role_name);
    END LOOP;
  END LOOP;
END $$;

-- Service roles may only connect to the application database. Database-level
-- CREATE is required because some Role 1 Flyway migrations run
-- `CREATE SCHEMA IF NOT EXISTS <schema>;` as the service role (PostgreSQL
-- checks that privilege even when the schema already exists). Schema-level
-- isolation is still enforced: each role only has privileges on its schema.
REVOKE ALL ON DATABASE :"app_db" FROM PUBLIC;
REVOKE ALL ON DATABASE :"app_db" FROM
  auth_user, customer_user, transaction_user, risk_user,
  notification_user, audit_user, mlflow_user;
GRANT CONNECT, CREATE ON DATABASE :"app_db" TO
  auth_user, customer_user, transaction_user, risk_user,
  notification_user, audit_user;

-- ---------------------------------------------------------------------------
-- 3. Isolated MLflow metadata database (fixed names: mlflow / mlflow_user)
-- ---------------------------------------------------------------------------
SELECT 'CREATE DATABASE mlflow OWNER mlflow_user'
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'mlflow')\gexec
ALTER DATABASE mlflow OWNER TO mlflow_user;
REVOKE ALL ON DATABASE mlflow FROM PUBLIC;
REVOKE ALL ON DATABASE mlflow FROM
  auth_user, customer_user, transaction_user, risk_user,
  notification_user, audit_user, mlflow_user;
GRANT CONNECT ON DATABASE mlflow TO mlflow_user;
EOSQL
