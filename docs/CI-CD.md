# CI/CD (issue #20)

Workflows in [.github/workflows](../.github/workflows). Tests of their structure and of the deploy script: `python -m unittest discover -s docker/tools -p "test_*.py"`.

Workflow: [.github/workflows/ci-cd.yml](../.github/workflows/ci-cd.yml), one file. On pull requests to `main` it verifies and builds; on a push to `main` (or a manual run on `main`) it also releases. A push that changes only `docs/**` or `*.md` files does not run at all, so a documentation merge releases nothing; pull requests and mixed pushes run in full.

| Job | Runs on | What it does |
|---|---|---|
| `verify` | every run | Java 25, `spotless:check`, `mvn verify` once (unit and Testcontainers tests, JaCoCo), then starts SonarQube, analyses and waits for the quality gate (`sonar.qualitygate.wait=true`). Test, coverage and SonarQube reports are uploaded and summarised |
| `scan` | every run | Trivy on the repository (dependencies, committed secrets, HIGH/CRITICAL fail), dependency review on pull requests |
| `tooling-tests` | every run | The Python tests of the workflow structure and the deploy scripts |
| `images` | every run, after `verify` | Builds the ten service images (not pushed) and scans each with Trivy |
| `version`, `publish`, `deploy`, `release-tag`, `promote` | `main` only, after all of the above | See the release flow |

## SonarQube

It is not an external service. `verify` starts the `sonarqube` service of `docker-compose-local.yml` (SonarQube Community Build, `pull_policy: always`, profile `quality`) on the runner, replaces the default admin password with a random one made for the run, creates an analysis token, and passes it to the scanner as `SONAR_TOKEN` in the environment. Both are masked in the log. The runner is fresh each time, so the server starts empty; the job ends by removing only the `sonarqube` container (never `down -v`, which would also remove the dev data volumes of that compose file if the steps were run by hand), and the runner takes the volumes away. The tests run before SonarQube starts and before the token exists, so no test can read it. Nothing is configured outside the job, so the gate cannot be skipped by a missing secret, and pull requests from forks run it too.

The same service is in `docker-compose.yml` (volumes `sonarqube-data`, `sonarqube-extensions`) and in `docker-compose-local.yml` (`sonarqube-local-data`, `sonarqube-local-extensions`). Both keep its data in volumes, so a local server remembers its analyses until `docker compose down -v`. It has a profile, so `docker compose up -d` does not start it (the standard stack and its readiness criteria are unchanged); start it by name:

```powershell
docker compose up -d sonarqube
```

then open http://localhost:9000 (first login `admin` / `admin`; SonarQube asks for a new password). It uses the fixed container name `sonarqube` and port 9000, so run only one of the two compose files at a time, like the rest of the stack.

## Settings

Three repository secrets, nothing else:

| Secret | Used by | Meaning |
|---|---|---|
| `DOCKERHUB_USERNAME` | `publish`, `deploy`, `promote` | Docker Hub user. Images are `<user>/aerotrace-<service>:<tag>` |
| `DOCKER_PASSWORD` | the same jobs | Docker Hub password or, better, an access token with read/write scope |
| `AERO_BAGGAGE_TRACER_GITHUB_TOKEN` | `release-tag` | A token that may create tags in this repository (a secret cannot be named `GITHUB_...`) |

The built-in `GITHUB_TOKEN` is not used. No job has a write permission of its own. A secret is never passed between jobs (GitHub drops an output that holds one), so every job reads `DOCKERHUB_USERNAME` itself. Pull requests, including those from forks, need none of these: they only verify and build.

To run the published images with Compose, set `REGISTRY=<Docker Hub user>` and `TAG` in `.env` (see the README); the default `REGISTRY` of `docker-compose.yml` is still `ghcr.io/rapter1990`, which CI does not publish to.

## Release flow

1. `verify`, `scan`, `tooling-tests` and `images` must all succeed. Every release job `needs` them, with no `always()`: a failed gate leaves the rest skipped, so **no image is pushed or deployed (AT-23)**.
2. `version`: tag = pom version without `-SNAPSHOT`, plus the run number (`0.0.1.7`; a re-run adds `-r2`). The previous release is the newest git tag `v*`.
3. `publish`: logs in to Docker Hub and pushes each image as `:<tag>` and `:sha-<commit>`. `latest` is not touched.
4. `deploy`: on the runner, `docker/tools/deploy.py` starts the stack from the published tag (`docker compose up -d --no-build`, `AEROTRACE_PULL_POLICY=always`), waits for healthy, and runs `docker/tools/smoke.py`. On failure it redeploys the previous tag and smoke tests that too (**AT-24**), and the job fails.
5. `release-tag`: only after a good deploy, creates the git tag `v<tag>` with `AERO_BAGGAGE_TRACER_GITHUB_TOKEN` (a job that runs no project code).
6. `promote`: moves `latest` to the released tag.

## Smoke test (`docker/tools/smoke.py`)

1. The gateway routes (login and two reads through it).
2. Scan processing end to end: register a bag, send a scan, read the journey it changed.
3. Grafana is healthy and its Prometheus data source has `http_server_requests_milliseconds_count` for the journey-service.

## Rollback recipe

```powershell
# Redeploy a previous release on any machine with the stack's Docker Compose and the registry login
python docker/tools/deploy.py rollback --registry <docker hub user> --tag <previous tag>
```

It starts that tag, waits for healthy and smoke tests it. Release tags are listed with `git tag --list "v*"`. Rolling back does not undo database changes: Liquibase migrations are forward-only (see [ADR 0007](adr/0007-data-migration-strategy.md)).

## Demonstrating AT-23 and AT-24

Actions → **AeroTrace CI/CD** → Run workflow, on `main`:

- **simulate_gate_failure**: the `quality-gate` job fails on purpose; `publish`, `deploy` and `promote` show *skipped*; the registry has no new tag. That run is the AT-23 evidence.
- **rollback_drill**: the new tag is deployed, then treated as failed; the previous tag is redeployed and smoke tested. That run is the AT-24 evidence. It needs an earlier release tag, so run the workflow once normally first.

Both were run on GitHub on 2026-12-05 after the merge of PR #45:

| What | Run | Result |
|---|---|---|
| First release (push to `main`) | [47559727805](https://github.com/Rapter1990/aero-baggage-tracer/actions/runs/47559727805) | All jobs green: ten images published, deploy and smoke test passed, tag `v0.0.1.5` created, `latest` promoted |
| AT-23, `simulate_gate_failure` | [47561937083](https://github.com/Rapter1990/aero-baggage-tracer/actions/runs/47561937083) | `verify` failed on purpose; image builds, `version`, `publish`, `deploy`, `release-tag` and `promote` skipped; no new tag |
| AT-24, `rollback_drill` | [47562014906](https://github.com/Rapter1990/aero-baggage-tracer/actions/runs/47562014906) | New tag `0.0.1.12-r2` treated as failed, `0.0.1.5` redeployed and its smoke test passed, `deploy` exited 1; `release-tag` and `promote` skipped; tag unchanged (the first attempt of this run failed on a Maven Central 429 in `verify` and was re-run) |

## Maven Central rate limits (HTTP 429)

GitHub-hosted runners share addresses, and Maven Central sometimes answers a download with `429 Too Many Requests`. It shows as `Non-resolvable import POM ... HTTP Status: 429` (the Spring BOMs are the first download) and used to fail one or two of the ten image builds at random. Two settings keep it from failing the pipeline:

- `.mvn/maven.config` makes Maven retry on 429 as well as 503: up to 6 retries per download, waiting 10 s, growing to 60 s. It sets the property under **both** names, because Maven 3.9 (the `verify` job and local builds) reads `aether.connector.http.retryHandler.*` while Maven 3.10 (the `maven:3` build image) reads `aether.transport.http.retryHandler.*` and ignores the first. The file reaches the image builds because the Dockerfiles `COPY . .` and `.dockerignore` does not exclude `.mvn`. `docker/tools/test_maven_config.py` keeps both sets in place.
- `max-parallel: 3` on the `images` and `publish` matrices, so ten builds do not download at once. On its own it was not enough.

A 429 cannot be triggered on demand. To check the retry, point Maven at a server that answers every request with 429 (a few lines of Python), run `mvn -pl <service> -am validate` inside the build image with a settings file that mirrors `*` to it, and watch the request times: they should keep coming at 0, 10, 30, 60, 100 s and so on. If a build still fails with a 429, look in its log for the retries before changing anything.

## Limits

- The SonarQube container is the Community Build with its embedded database: fine for a CI gate (the runner is fresh each run, so there is no history, and "new code" is compared with nothing), not for a shared server. Its quality gate is the default one ("Sonar way").
- Trivy reads the dependencies declared in the POMs, not a resolved dependency tree; SonarQube and the dependency review cover the rest.
- The "deployment" is the Compose stack on the runner: Docker Compose is the only runtime of this project. The whole stack is heavy for a hosted runner (memory); if it does not fit, use a larger runner for the `deploy` job.
- The secret scan has one exception, `.trivyignore.yaml`: the identity-service development JWT signing key (`identity-service/src/main/resources/keys/private.pem`), a known weak spot, planned as the "Hardened Docker Compose defaults" follow-up (not yet in the backlog). It names one file and one rule; a test keeps it that way and fails if the file disappears (delete the exception when that follow-up lands). No vulnerability is ignored.
- Every action is pinned to a full commit SHA (the version is in the comment next to it). Dependabot proposes updates weekly. Floating tags had already failed once: `trivy-action@0.28.0` no longer exists, and `dependency-review-action` has no `v4` tag.
- Publishing, deploying and promoting run only on `main`; a manual run on another branch runs the gate and nothing else.
- Rollback and the database: Liquibase may already have migrated the shared database when the new tag is rolled back. Migrations must stay backward compatible with the previous release (expand, then contract; ADR 0007).
- Two quick pushes to `main`: GitHub keeps one waiting run and cancels older waiting ones, so an intermediate commit can be skipped; the next release contains it.
- The smoke test registers one bag and scan in the deployed (dev) stack on every deploy.

## Hardening still to do (needs repository settings or a decision)

Recorded from the security review; none of it can be set from the workflow files alone.

- Create a GitHub Environment `production` limited to `main` (optionally with reviewers), move the three secrets into it and attach it to `publish`, `deploy`, `release-tag` and `promote`; protect `main` and the `v*` tags, and require the `ci` checks.
- Promote by digest and sign images (cosign): today `deploy` and `promote` use the tag, and the image pushed is rebuilt, not the one Trivy scanned in the `images` job.
- Add a CODEOWNERS entry for `.github/` and `docker/tools/` so changes to the gate need review (a pull request runs its own copy of the workflow).
- Use a Docker Hub access token for `DOCKER_PASSWORD` and a fine-grained token (contents: write on this repository only) for `AERO_BAGGAGE_TRACER_GITHUB_TOKEN`.

## What was verified locally, and what was not

Run on a developer machine before the first push (the workflow file itself has not run on GitHub yet):

- `spotless:check` and a full `mvn verify`: all modules green.
- The workflow's own SonarQube steps, executed one by one against a real `sonarqube:community` container from `docker-compose-local.yml`: password change, token, analysis, quality gate **passed** (88.8 % coverage); then a deliberately strict gate (coverage at least 95 %) **failed** and ended the Maven step with exit code 1, which is what leaves the release jobs skipped (AT-23, job-level half).
- All ten images built and pushed to a local registry as two tags; `deploy.py deploy` pulled the new tag, waited for every container to be healthy, and the smoke test passed (gateway routing, a scan end to end, Grafana metrics).
- `deploy.py deploy --drill`: the new tag was treated as failed, the previous tag was redeployed and its smoke test passed, exit code 1 (AT-24).

The GitHub-hosted behaviour (SonarQube memory, Docker Hub login and push, the release-tag API call, `promote`, Trivy) has since been exercised by the runs in the table above. Dependency review is skipped with a warning while the repository's dependency graph is off.
