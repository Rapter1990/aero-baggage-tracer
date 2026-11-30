---
name: run
description: Start the AeroTrace stack (Docker Compose, later Minikube) and confirm services are healthy, so a change can be seen working.
---

1. From the repository root run `docker compose up -d`. It builds the images from the working tree (no local Maven build is needed). The stack uses the same container names as `docker-compose-local.yml`, so that one has to be stopped first (`docker compose -f docker-compose-local.yml down`); ask before stopping containers you did not start.
2. The command can return before every service is ready. Check `docker compose ps -a` until nothing says `starting`: every container `healthy`, except `otel-collector` (`running`) and `kafka-init` (exited 0).
3. Check registration in Eureka and the data path: `python docker/tools/seed.py`, then `python docker/tools/demo.py` (README, "Running the stack with Docker Compose").
4. Smoke-test through the gateway under `/api/v1` with a token per role.
5. Report which services are up, which are not, and the log lines for any that failed.

To work on a single service from source, start only the infrastructure with `docker compose -f docker-compose-local.yml up -d` and run the module from the IDE or with `mvn -pl <module> spring-boot:run`.
