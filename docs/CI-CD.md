# CI/CD (issue #20)

Workflows in [.github/workflows](../.github/workflows). Tests of their structure and of the deploy script: `python -m unittest discover -s docker/tools -p "test_*.py"`.

| File | Runs on | What it does |
|---|---|---|
| `ci.yml` | called by the two below | **quality-gate**: Java 25, `spotless:check`, `mvn verify` (unit and Testcontainers tests, JaCoCo), SonarQube with `sonar.qualitygate.wait=true`; test and coverage reports uploaded and summarised. **security-scan**: Trivy (dependencies, committed secrets), dependency review on pull requests. **tooling-tests**: the Python tests. **images**: builds the ten service images and scans each with Trivy; only after the gate |
| `pr.yml` | pull requests to `main` | `ci.yml` only. Nothing is published |
| `main.yml` | push to `main`, or by hand | `ci` → `version` → `publish` → `deploy` → `promote` |

## Settings to create once

| Kind | Name | Meaning |
|---|---|---|
| Secret | `SONAR_TOKEN` | SonarQube/SonarCloud token. Without it the gate **fails**, it is never skipped (so pull requests from forks fail too) |
| Variable | `SONAR_HOST_URL` | e.g. `https://sonarcloud.io` or your server |
| Variable | `SONAR_PROJECT_KEY`, `SONAR_ORGANIZATION` | Optional; SonarCloud needs both |
| Variable | `REGISTRY` | Optional; default `ghcr.io/<repository owner>`; must stay on `ghcr.io` (the login uses `GITHUB_TOKEN`). Images are `<REGISTRY>/aerotrace-<service>:<tag>`, the names `docker-compose.yml` already uses |

Only GitHub secrets are used; no credential is in the repository.

## Release flow (`main.yml`)

1. `ci` must succeed. Everything below `needs` it, with no `always()`: a failed gate leaves the rest skipped, so **no image is pushed or deployed (AT-23)**.
2. `version`: tag = pom version without `-SNAPSHOT`, plus the run number (`0.0.1.7`). The previous release is the newest git tag `v*`.
3. `publish`: pushes each image as `:<tag>` and `:sha-<commit>`. `latest` is not touched.
4. `deploy`: on the runner, `docker/tools/deploy.py` starts the stack from the published tag (`docker compose up -d --no-build`, `AEROTRACE_PULL_POLICY=always`), waits for healthy, and runs `docker/tools/smoke.py`. On failure it redeploys the previous tag and smoke tests that too (**AT-24**), and the job fails. Only after a good deploy is the git tag `v<tag>` pushed.
5. `promote`: moves `latest` to the released tag.

## Smoke test (`docker/tools/smoke.py`)

1. The gateway routes (login and two reads through it).
2. Scan processing end to end: register a bag, send a scan, read the journey it changed.
3. Grafana is healthy and its Prometheus data source has `http_server_requests_milliseconds_count` for the journey-service.

## Rollback recipe

```powershell
# Redeploy a previous release on any machine with the stack's Docker Compose and the registry login
python docker/tools/deploy.py rollback --registry ghcr.io/<owner> --tag <previous tag>
```

It starts that tag, waits for healthy and smoke tests it. Release tags are listed with `git tag --list "v*"`. Rolling back does not undo database changes: Liquibase migrations are forward-only (see [ADR 0007](adr/0007-data-migration-strategy.md)).

## Demonstrating AT-23 and AT-24

Actions → **main** → Run workflow:

- **simulate_gate_failure**: the `quality-gate` job fails on purpose; `publish`, `deploy` and `promote` show *skipped*; the registry has no new tag. That run is the AT-23 evidence.
- **rollback_drill**: the new tag is deployed, then treated as failed; the previous tag is redeployed and smoke tested. That run is the AT-24 evidence. It needs an earlier release tag, so run the workflow once normally first.

## Limits

- Trivy reads the dependencies declared in the POMs, not a resolved dependency tree; SonarQube and the dependency review cover the rest.
- The "deployment" is the Compose stack on the runner: Docker Compose is the only runtime of this project. The whole stack is heavy for a hosted runner (memory); if it does not fit, use a larger runner for the `deploy` job.
- Actions are pinned to version tags, not commit SHAs.
- Publishing, deploying and promoting run only on `main`; a manual run on another branch runs the gate and nothing else.
- Rollback and the database: Liquibase may already have migrated the shared database when the new tag is rolled back. Migrations must stay backward compatible with the previous release (expand, then contract; ADR 0007).
- Two quick pushes to `main`: GitHub keeps one waiting run and cancels older waiting ones, so an intermediate commit can be skipped; the next release contains it.
- The smoke test registers one bag and scan in the deployed (dev) stack on every deploy.

## Hardening still to do (needs repository settings or a decision)

Recorded from the security review; none of it can be set from the workflow files alone.

- Create a GitHub Environment `production` limited to `main` (optionally with reviewers) and attach it to `publish`, `deploy`, `release-tag` and `promote`; protect `main` and the `v*` tags, and require the `ci` checks.
- Pin every action to a full commit SHA (Dependabot, enabled in `.github/dependabot.yml`, then keeps them current). Today they are pinned to version tags.
- Promote by digest and sign images (cosign): today `deploy` and `promote` use the tag, and the image pushed is rebuilt, not the one Trivy scanned in `ci.yml`.
- Add a CODEOWNERS entry for `.github/` and `docker/tools/` so changes to the gate need review (a pull request runs its own copy of the workflow).
- Use a project-scoped Sonar token.
