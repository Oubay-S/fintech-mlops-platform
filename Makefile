# Makefile — FinTech MLOps Platform (Local Development)
# Usage: make up | make up-app | make down | make logs | make ps

.PHONY: up up-app down logs ps

## Start the lightweight local infrastructure only (Postgres, MinIO, MLflow, RabbitMQ, Mailpit)
up:
	docker compose up -d

## Build and start infrastructure + application services (`app` profile)
up-app:
	docker compose --profile app up -d --build

## Stop the stack (including any `app` profile services)
down:
	docker compose --profile app down

## Follow logs in real time (including any `app` profile services)
logs:
	docker compose --profile app logs -f

## Check container status (including any `app` profile services)
ps:
	docker compose --profile app ps
