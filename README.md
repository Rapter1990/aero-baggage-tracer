# AeroTrace – Baggage Tracer

Java 25 / Spring Boot microservices for tracing airport baggage.

## Contents

| Section | What it covers |
|---|---|
| [Architecture](#architecture) | Services, topics, stores, and a scan followed to the end |
| [Agents](#agents) | Claude Code subagents and skills |
| [Local configuration](#local-configuration-env) | The `.env` file and all variables |
| [Docker Compose](#running-the-stack-with-docker-compose) | Start the stack, dev accounts |
| [API and flows](#api-requests-and-flows) | [Overview](docs/apis/API.md), [business flow](docs/apis/BUSINESS-FLOW.md), [identity](docs/apis/IDENTITY-API.md), [journey](docs/apis/JOURNEY-API.md), [recovery](docs/apis/RECOVERY-API.md), [capacity](docs/apis/CAPACITY-API.md), [search](docs/apis/SEARCH-API.md), [notification](docs/apis/NOTIFICATION-API.md) |
| [Response format](#api-response-format) | Success and error envelopes |
| [Rate limits](#rate-limits-and-lockout-of-the-authentication-endpoints) | Gateway limits and login lockout |
| [Known limitations](#known-limitations-of-the-identity-service) | Weak spots of identity-service |
| [CI/CD](docs/CI-CD.md) | GitHub Actions, SonarQube gate, publishing, rollback, smoke test |
| [Performance](docs/performance.md) | The 100 scans/s load test, its limits and results |
| [Observability](#observability-opentelemetry-collector-tempo-loki-prometheus-grafana) | Traces, metrics, logs, dashboards |

Work items are in [docs/issues/GITHUB_ISSUES.md](docs/issues/GITHUB_ISSUES.md). Step-by-step commands for implementing one issue are in [docs/issues/IMPLEMENTATION-GUIDE.md](docs/issues/IMPLEMENTATION-GUIDE.md).

## Architecture

Clients call the api-gateway only. Services own their data and tell each other what happened through
Kafka; the two direct HTTP calls between services are the capacity reservation and the search rebuild.

```mermaid
flowchart LR
    C[Client] --> GW[api-gateway]
    GW --> ID[identity-service]
    GW --> J[journey-service]
    GW --> REC[recovery-service]
    GW --> CAP[capacity-service]
    GW --> S[search-service]
    GW --> N[notification-service]
    RS[risk-streams-service]

    J -- baggage.scan.received.v1 --> RS
    J -- "baggage.scan.received.v1, baggage.bag.registered.v1" --> S
    RS -- baggage.risk.changed.v1 --> REC
    RS -- baggage.risk.changed.v1 --> S
    RS -- baggage.scan.anomaly.v1 --> REC
    CAP -- recovery.capacity.changed.v1 --> REC
    REC -- recovery.case.changed.v1 --> S
    REC -- recovery.case.changed.v1 --> N
    RS & REC & S & N -- baggage.dead-letter.v1 --> DLQ[(dead-letter topic)]

    REC -- "HTTP: hold, confirm, release" --> CAP
    S -. "HTTP: rebuild export" .-> J
    S -. "HTTP: rebuild export" .-> REC

    ID & J & REC & CAP & N --> PG[(PostgreSQL)]
    GW & REC --> RD[(Redis)]
    S --> ES[(Elasticsearch)]
```

Every service registers in Eureka (`discovery-server`), which is left out of the arrows above to keep
them readable. `config-server` runs too, but no service reads its settings from it yet:

```mermaid
flowchart LR
    ALL["api-gateway and all services"] -- register and look up --> EU[discovery-server: Eureka]
    ALL -- "traces, metrics, logs (OTLP)" --> OT[OpenTelemetry Collector]
```

### From a scan to a notification

```mermaid
sequenceDiagram
    autonumber
    actor A as Agent
    actor D as Dispatcher
    participant GW as api-gateway
    participant J as journey-service
    participant K as Kafka
    participant RS as risk-streams-service
    participant REC as recovery-service
    participant CAP as capacity-service
    participant N as notification-service
    participant S as search-service

    A->>GW: POST /api/v1/scans (Idempotency-Key)
    GW->>J: route
    J-->>A: 202 queued
    J->>K: baggage.scan.received.v1 (outbox)
    K->>S: index the scan
    K->>RS: scan
    RS->>K: baggage.risk.changed.v1 HIGH
    K->>REC: open a case for the bag and leg
    REC->>K: recovery.case.changed.v1
    D->>GW: assign the case, move it to ASSESSING
    GW->>REC: route
    REC->>K: recovery.case.changed.v1
    K->>N: notify the handler
    D->>GW: move to RESERVED
    GW->>REC: route
    REC->>CAP: hold one slot
    CAP-->>REC: held
    REC->>K: recovery.case.changed.v1
    CAP->>K: recovery.capacity.changed.v1
    K->>N: notify the handler
    K->>S: index the case
```

Why state is kept this way: [ADR 0008](docs/adr/0008-state-management.md).

## Agents

Claude Code subagents are in [.claude/agents](.claude/agents). Reusable workflows are in [.claude/skills](.claude/skills).

| Agent | Responsibility | Edits files |
|---|---|---|
| `principal-engineer` | Runs an issue end to end | yes |
| `product-owner` | Scope, acceptance criteria, BR/AT mapping | no |
| `architect` | Boundaries, ADRs, Kafka topology | docs only |
| `api-contract-engineer` | REST, error envelopes, event envelopes | contracts |
| `kafka-streams-engineer` | Consumers, Streams topologies, DLQ, replay | yes |
| `database-reviewer` | Liquibase, indexes, transactions | no |
| `security-reviewer` | JWT, roles, PII, secrets | no |
| `code-reviewer` | Diff review before merge | no |
| `test-engineer` | Unit, integration, concurrency, security tests | tests |
| `devops-engineer` | Docker, CI/CD, observability | yes |
| `manual-qa-tester` | Black-box tests of the running system | no |

### Delegation map

| Need | Agent |
|---|---|
| Scope, acceptance criteria | `product-owner` |
| Boundaries, ADRs | `architect` |
| REST/event contracts | `api-contract-engineer` |
| Kafka consumers and Streams | `kafka-streams-engineer` |
| Persistence | `database-reviewer` |
| Auth, PII, secrets | `security-reviewer` |
| Docker, CI/CD | `devops-engineer` |
| Tests | `test-engineer` |
| Final review | `code-reviewer` |
| Running-system check | `manual-qa-tester` |

### Skills

`analyze-case`, `architecture-review`, `implement-feature`, `run`, `verify-project`, `create-issues`, `create-pr`.

#### Implementation procedure

Order in which the skills are used for one issue. `implement-feature` (step 0) is the driver: it runs the flow below on a `feature/<N>/<slug>` branch. Steps 1 to 4 can also be run on their own. `create-issues` opens the issue before and `create-pr` the pull request after.

| Step | Skill | When | What it does | Done when |
|---|---|---|---|---|
| 0 | `/implement-feature <N>` | To build one issue end to end | Reads the issue and confirms its dependencies are done; branches `feature/<N>/<slug>` from `main`; plans the smallest vertical slice and delegates with the delegation map above (`principal-engineer`); writes the failing test first (`test-engineer`), then the code, in Conventional Commits; runs `verify-project`; reviews with `code-reviewer` (and `security-reviewer` when auth or PII is touched); ticks the acceptance criteria; opens the PR with `create-pr` | Verify passes, review findings are fixed, criteria are ticked, and the PR is open (previewed with `-DryRun` first) |
| 1 | `/analyze-case <N>` | Before any code | Reads `docs/requirements/` (exact BR-xx and AT-xx wording, owning issue, tests); extracts modules, topics, roles, business rules (BR-xx), acceptance tests (AT-xx); compares them with `docs/issues/GITHUB_ISSUES.md`; `product-owner` words the result | Coverage table (requirement → issue) and proposed new issues; anything not defined in the repo is marked unverified |
| 2 | `/architecture-review` | After the design, before the build, and again on the finished diff | `architect` (boundaries), `api-contract-engineer` (contracts) and `database-reviewer` (persistence) review the modules touched; checks no JPA in `common-module`, no cross-service DB access, versioned events, idempotent consumers, correlation id propagated | Findings ranked blocker / should-fix / nit; an ADR in `docs/adr/` when a decision is needed |
| 3 | `/verify-project` | After every meaningful change, and before each push | `mvn -q spotless:check`, then `mvn -q verify` (Surefire, Failsafe, JaCoCo thresholds), then `git status` (no secrets, no `target/`) | Every step actually run and passing; failures reported with their output, never assumed green |
| 4 | `/run` | After verify passes, to see the change working | Builds (`mvn -q -DskipTests package`), starts the stack with Docker Compose, waits for `/actuator/health` and Eureka registration, smoke-tests through the gateway under `/api/v1` with a token per role | Report of which services are up, which are not, and the log lines of any that failed |

Then fix what the reviews and the run found, repeat steps 3 and 4, tick the issue's acceptance criteria, and open the pull request with `create-pr`.

## Local configuration (`.env`)

Passwords and some endpoints come from environment variables. The code has no default password. For local work, create a `.env` file in the repository root, one `KEY=value` per line.

| Where | How `.env` is used |
|---|---|
| The file | Git-ignored, never copied into images |
| Docker Compose | Reads it automatically |
| Spring Boot services | Import `.env` or `../.env` (IDE, Maven) |
| Real environment variables | Win over the file |
| `env_file` in compose files | Optional; dev defaults apply without it |
| Services using `env_file` | Redis, PostgreSQL, discovery, config, gateway |
| `environment:` entries | Win over `.env` |
| Warning | Every variable reaches each of those containers |

### Variables

Defaults marked "Compose" are for local use only.

| Variable | Used by | What it does | Default |
|---|---|---|---|
| `EUREKA_USER` | discovery-server, all clients | Registry user | Compose: `eureka` |
| `EUREKA_PASSWORD` | discovery-server, all clients | Registry password | Compose: `eureka` |
| `REDIS_PASSWORD` | Redis, api-gateway, recovery-service | Redis password (no default; set it for IDE runs too) | Compose: `redis` |
| `POSTGRES_USER`, `POSTGRES_PASSWORD`, `POSTGRES_DB` | PostgreSQL | Database account and name | Compose: `aerotrace` |
| `GRAFANA_ADMIN_USER`, `GRAFANA_ADMIN_PASSWORD` | Grafana | Optional admin login | `admin` / `grafana` |
| `JWT_PUBLIC_KEY_LOCATION` or `JWT_PUBLIC_KEY` | api-gateway | Public key that verifies tokens | Dev key packaged at build |
| `JWT_AUDIENCE` | api-gateway | Expected token audience | `aerotrace-api` |
| `DB_PASSWORD` | identity, journey (outside Docker) | Database password | none, required |
| `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER` | identity, journey (outside Docker) | Database address and account | `localhost`, `5433`, `aerotrace`, `aerotrace` |
| `IDENTITY_JWT_PRIVATE_KEY_LOCATION` or `IDENTITY_JWT_PRIVATE_KEY` | identity-service | Private key that signs tokens | Dev key. **Private key is in this repository** |
| `IDENTITY_JWT_PUBLIC_KEY_LOCATION` or `IDENTITY_JWT_PUBLIC_KEY` | identity, journey | Public key that verifies tokens | Dev key |
| `IDENTITY_AUDIENCE` | identity, journey | Token audience | `aerotrace-api` |
| `IDENTITY_REFRESH_TOKEN_TTL` | identity-service | Refresh token lifetime | `7d` |
| `IDENTITY_PASSWORD_RESET_TTL` | identity-service | Reset token lifetime | `15m` |
| `IDENTITY_MAX_FAILED_LOGINS` | identity-service | Wrong passwords before lockout | `5` |
| `IDENTITY_FAILURE_WINDOW` | identity-service | Window for counting wrong passwords | `15m` |
| `IDENTITY_LOCKOUT_DURATION` | identity-service | How long a name stays locked | `15m` |
| `IDENTITY_MAX_RESET_REQUESTS` | identity-service | Reset requests per name per window | `3` |
| `IDENTITY_RESET_REQUEST_WINDOW` | identity-service | Window for reset requests | `15m` |
| `IDENTITY_SESSION_MAX_LIFETIME` | identity-service | A session ends this long after its sign-in, however often it is refreshed | `30d` |
| `IDENTITY_MAX_ACTIVE_SESSIONS` | identity-service | Active sessions per user; signing in past it ends the oldest | `10` |
| `IDENTITY_EMAIL_VERIFICATION_REQUIRED` | identity-service | A new passenger signs in only after using the token of the verification mail. `docker-compose.yml` sets `false` (the mail provider is a mock) | `true` |
| `IDENTITY_EMAIL_VERIFICATION_TTL` | identity-service | How long the token works; an unverified account is deleted a day after it | `24h` |
| `IDENTITY_MAX_CONCURRENT_HASHES` | identity-service | Password hashes running at once | `0` = one per CPU (min 2) |
| `IDENTITY_HASH_WAIT` | identity-service | Wait for a hash slot, then `429` | `2s` |
| `JOURNEY_MIN_CONNECTION_TIME` | journey-service | Shortest time between two legs | `45m` |
| `JOURNEY_LATE_EVENT_GRACE` | journey-service | Age after which a scan is late | `10m` |
| `JOURNEY_MAX_CLOCK_SKEW` | journey-service | Furthest future time a scan may have | `5m` |
| `JOURNEY_OUTBOX_RELAY_DELAY` | journey-service | Pause between relay runs | `200ms` |
| `JOURNEY_OUTBOX_BATCH_SIZE` | journey-service | Events sent per relay run | `200` |
| `JOURNEY_OUTBOX_RETENTION` | journey-service | How long published events are kept | `7d` |
| `CAPACITY_SERVICE_URL` | recovery-service | Where the capacity-service answers | `http://localhost:1116` |
| `CAPACITY_READ_TIMEOUT` | recovery-service | A slower capacity-service counts as unavailable (503) | `5s` |
| `CAPACITY_HOLD_TIMEOUT` | recovery-service | A case RESERVED longer than this is cancelled and its hold released | `15m` |
| `CAPACITY_SERVICE_TOKEN` | recovery-service, capacity-service | Shared secret for calls without a user token (the sweeper's releases); set the same value in both | empty (Compose: a local-only default) |
| `CAPACITY_HOLD_EXPIRY_ENABLED` | capacity-service | Whether holds that nobody confirmed expire (the recovery-service confirms the holds of its cases) | `true` |
| `CAPACITY_HOLD_TTL` | capacity-service | How long an unconfirmed hold lives when expiry is on | `1h` |
| `CAPACITY_OUTBOX_RELAY_DELAY` | capacity-service | Pause between relay runs | `200ms` |
| `RECOVERY_POLICY_CACHE_TTL` | recovery-service | How long Redis may serve the cached recovery policy | `5m` |
| `RECOVERY_DEDUPE_RETENTION` | recovery-service | How long processed event ids are remembered (keep above the topics' retention) | `14d` |
| `REDIS_TIMEOUT` | recovery-service | Redis command timeout; after it the database answers | `500ms` |
| `KAFKA_BOOTSTRAP_SERVERS` | journey, risk-streams | Kafka address | `localhost:9092` (Compose: `kafka:9092`) |
| `TRUSTED_PROXIES` | api-gateway | Proxies whose `X-Forwarded-For` is trusted | empty = header ignored |
| `AUTH_RATE_LIMIT_REPLENISH_RATE` | api-gateway | Auth tokens refilled per second | `0.2` (12 a minute) |
| `AUTH_RATE_LIMIT_BURST_CAPACITY` | api-gateway | Auth burst size | `10` |
| `DOCS_ENABLED` | gateway, identity, journey | Serve OpenAPI and Swagger UI | `true` |
| `ELASTIC_PASSWORD` | Elasticsearch, search-service | Password of the `elastic` user. Both Compose files have the same clearly marked dev-only default, so the stack starts without a `.env`; set your own anywhere else | `dev-only-elastic-password` |
| `ELASTICSEARCH_USERNAME` | search-service | The Elasticsearch user. Required outside the `local`/`dev`/`test` profiles; use a least-privilege user ([SEARCH-API.md](docs/apis/SEARCH-API.md#a-least-privilege-elasticsearch-user)) | `elastic` under the dev profiles; Compose: `elastic` |
| `ELASTICSEARCH_URIS` | search-service | Where Elasticsearch answers | `http://localhost:9200` (Compose: `http://elasticsearch:9200`) |
| `SEARCH_CURSOR_SECRET` | search-service | HMAC key of the paging cursors, the same on every instance, at least 32 bytes (e.g. `openssl rand -base64 48`). The service refuses to start without one outside the `local`/`dev`/`test` profiles; `docker-compose.yml` has a dev-only default | none in the service; under the dev profiles a random key per start |
| `SEARCH_EXPORT_SERVICE_TOKEN` | search-, journey- and recovery-service | The shared secret of the internal export endpoints of #26 and #27 (at least 16 characters); `docker-compose.yml` passes the same dev-only default to all three, so a rebuild works out of the box | `aerotrace-local-export-token` in Compose; none in the services |
| `IDENTITY_JWT_PUBLIC_KEY_LOCATION` | search-service | The identity-service public key. Required outside the `local`/`dev`/`test` profiles | Compose: the development key bundled in the image (`classpath:keys/public.pem`) |
| `JOURNEY_SERVICE_URL`, `RECOVERY_SERVICE_URL` | search-service | Where the export endpoints answer | `http://localhost:1113`, `http://localhost:1115` |
| `IDENTITY_JWT_PUBLIC_KEY_LOCATION` or `IDENTITY_JWT_PUBLIC_KEY` | notification-service | The identity-service public key. Required under every profile: the service refuses to start without one (from the IDE, set e.g. `IDENTITY_JWT_PUBLIC_KEY_LOCATION=classpath:keys/public.pem` in `.env`) | none; Compose: the development key bundled in the image (`classpath:keys/public.pem`) |

Notes on keys:

| Topic | Rule |
|---|---|
| Format | PEM. Private key is PKCS#8 (`BEGIN PRIVATE KEY`) |
| Location | Spring resource (`file:...`) or file path |
| Inline text | Wins over a location |
| `DOCS_ENABLED` | Docs need no token; `false` hides them |
| `TRUSTED_PROXIES` | Behind a proxy, else one shared bucket |

## Running the stack with Docker Compose

`docker-compose.yml` runs every service with its infrastructure and observability. The commands below are the same in PowerShell and Bash. Run them from the repository root.

### Get the code

```bash
git clone https://github.com/Rapter1990/aero-baggage-tracer.git
```

```bash
cd aero-baggage-tracer
```

### Prerequisites

| Need | Value |
|---|---|
| Docker | Docker Desktop or Engine with BuildKit and Compose v2 (tested with 2.33.1). No local Java or Maven |
| Python | Python 3, standard library only, for the seed and demo scripts (not needed to run the stack). On Linux and macOS the command may be `python3` |
| Memory for Docker | 8 GB (tested; the running containers used about 5.5 GB) |
| Free disk | Plan for about 20 GB of images, build cache and volumes (an estimate, not measured) |
| Network | The first build downloads base images and Maven dependencies. No registry login |
| Ports | 1111-1118, 3000, 8025, 8080, 8090, 8761, 9090, 9091, 9093, 9200, 29092 |

The stack uses fixed container names, so stop the infrastructure of `docker-compose-local.yml` (or any other copy of the stack) first: `docker compose -f docker-compose-local.yml down`.

### Start

```bash
docker compose up -d
```

The command builds the images from your working tree and starts everything. Docker reuses its cache, so after a change in the sources the images are built again and the base and dependency layers are reused.

It can return before every service is ready. Check the state and repeat until nothing says `starting`:

```bash
docker compose ps -a
```

Ready means that every container is `healthy`, except `otel-collector` (`running`, see below) and `kafka-init` (exited with code 0). After the build this can take a few minutes. For a container that is `unhealthy` or keeps restarting, read `docker compose logs <name>`.

| Topic | What to know |
|---|---|
| Readiness | Every long-running container has a healthcheck except `otel-collector`: its stock image has no shell and no health command, so Docker only reports that it is running. If traces, metrics or logs are missing, read `docker compose logs otel-collector`. Loki is checked with `loki -health`. Both Compose files do this |
| First minute | Right after start-up, and after a service restarts, the gateway can answer `503 SERVICE_UNAVAILABLE` for that service for about half a minute, until its copy of the registry has it. Retry shortly. The seed and demo scripts wait for this (see also the gateway answers under [API response format](#api-response-format)) |
| Eureka | `http://localhost:8761` (user and password `eureka`) lists, as `UP`: `API-GATEWAY`, `CONFIG-SERVER`, `IDENTITY-SERVICE`, `JOURNEY-SERVICE`, `RISK-STREAMS-SERVICE`, `RECOVERY-SERVICE`, `CAPACITY-SERVICE`, `SEARCH-SERVICE`, `NOTIFICATION-SERVICE`. This can take a minute after the containers are healthy |
| Published images | CI publishes them (issue #20, see [docs/CI-CD.md](docs/CI-CD.md)): put `AEROTRACE_PULL_POLICY=always`, `REGISTRY` and `TAG` in `.env`, then `docker compose up -d --no-build`. Keep them there: without them, a later `docker compose up` builds your working tree again |

### Seed data and the duplicate/late scan demo

With the stack running:

```bash
python docker/tools/seed.py
```

```bash
python docker/tools/demo.py
```

```bash
python docker/tools/trace_check.py
```

| Command | What it does |
|---|---|
| `seed` | Waits for the services in Eureka and for the gateway to route to them. Registers bag `9900000001` (IST-FRA-LHR, passenger `dummy.passenger`) and gives each of its legs 5 recovery slots, through the APIs. A second run adds nothing |
| `demo` | Registers a new bag, sends a scan twice with one `Idempotency-Key` (the second is `duplicate: true`, one change, one audit row), then a scan 30 minutes old (kept in the audit, flagged late, journey unchanged). Exits non-zero if any check fails. Repeatable |
| `trace_check` | AT-20 and AT-21. Registers a bag, then reads Tempo and Loki through Grafana (`GRAFANA_URL`, `GRAFANA_ADMIN_USER`, `GRAFANA_ADMIN_PASSWORD`; the Compose defaults) and checks that one trace holds the gateway, the journey-service, the relay's Kafka send and the search-service consumer, and that the registration log line is in Loki with that trace's id. It also checks the scan path (risk-streams-service span "risk process"), a recovery case and a capacity change. Exits non-zero if a check fails |

Both need the dev accounts below (`LIQUIBASE_CONTEXTS=dev`, the Compose default). They call the published ports (8080, 1113, 8761) and use the dev-only defaults of `docker-compose.yml`. They do not read `.env`: if you override `SEARCH_EXPORT_SERVICE_TOKEN`, `EUREKA_USER` or `EUREKA_PASSWORD`, set the same variable in your shell. The dev accounts' password is not a setting of the stack: it comes from the sample data. `DEV_ACCOUNT_PASSWORD` only tells the scripts which password to send, for accounts whose password you have changed. The scripts are in [docker/tools](docker/tools). For late, duplicate and out-of-order input to the Kafka consumers only, see [kafka/replay](kafka/replay/README.md).

### Stop and reset

| Command | Effect |
|---|---|
| `docker compose down` | Stops and removes the containers. The named volumes (PostgreSQL, Elasticsearch, Tempo, Loki, Streams state) stay. Kafka topics and Prometheus data are lost |
| `docker compose down -v` | Also deletes the volumes: **all stack data is gone** |

### Settings

| Topic | What to know |
|---|---|
| Gateway | Port 8080, all interfaces; add a TLS proxy that talks HTTP/1.1 to the gateway ([why](#api-response-format)) |
| Passengers | Anyone can register |
| Staff accounts | Only an ADMIN token can create them |
| API docs | On by default. `DOCS_ENABLED=false` turns them off |
| Kafka UI | Port 8090, cluster `local` |
| Elasticsearch | `ELASTIC_PASSWORD`, `SEARCH_CURSOR_SECRET` and `SEARCH_EXPORT_SERVICE_TOKEN` have dev-only defaults in `docker-compose.yml` (and `ELASTIC_PASSWORD` in `docker-compose-local.yml`): set your own in `.env` for anything shared. Port 9200 is published on the host in both files (user `elastic`). Both files use `docker.elastic.co/elasticsearch/elasticsearch:9.5.6`, Elastic's newest release: Elastic publishes no `latest` tag, and a tag that cannot be pulled would fail every `docker compose up` (see [SEARCH-API.md](docs/apis/SEARCH-API.md#the-elasticsearch-image-tag)) |

### Dev accounts

Compose starts identity-service with `LIQUIBASE_CONTEXTS=dev`. Changeset `003-sample-data.sql` then creates five accounts. All use the password `dummy-password-1`.

| Account | Role |
|---|---|
| `dummy.passenger` | PASSENGER |
| `dummy.passenger2` | PASSENGER |
| `dummy.agent` | AGENT |
| `dummy.dispatcher` | DISPATCHER |
| `dummy.admin` | ADMIN |

| `LIQUIBASE_CONTEXTS` | Dummy accounts | Default where |
|---|---|---|
| `dev` | created | Docker Compose |
| `schema` | not created | outside Compose |

**Never run a real deployment with the `dev` context.**

The journey-service has its own switch, `JOURNEY_LIQUIBASE_CONTEXTS` (Compose default `expand,contract`: no sample data). `expand,contract,dev` adds 20 sample bags `9000000001`-`9000000020`; see [docs/migrations/README.md](docs/migrations/README.md).

### First administrator without the dev context

Register a passenger, then give that user the role in the database:

```sql
INSERT INTO identity.user_role (user_id, role)
SELECT id, 'ADMIN' FROM identity.app_user WHERE username = 'your-username';
```

## API requests and flows

| Document | What it has |
|---|---|
| [docs/apis/API.md](docs/apis/API.md) | Overview and the Postman collection |
| [docs/apis/BUSINESS-FLOW.md](docs/apis/BUSINESS-FLOW.md) | Business flow per service, by role and Postman request |
| [docs/apis/IDENTITY-API.md](docs/apis/IDENTITY-API.md) | Identity calls, tokens, flows, requests |
| [docs/apis/JOURNEY-API.md](docs/apis/JOURNEY-API.md) | Journey calls, scans, events, flows, requests |
| [docs/apis/RECOVERY-API.md](docs/apis/RECOVERY-API.md) | Recovery cases, moves, capacity, policy, events |
| [docs/apis/CAPACITY-API.md](docs/apis/CAPACITY-API.md) | Capacity reservations, release, resources |
| [docs/apis/SEARCH-API.md](docs/apis/SEARCH-API.md) | Bag search, airport report, index status, rebuild |
| [docs/apis/NOTIFICATION-API.md](docs/apis/NOTIFICATION-API.md) | Own notifications, paging, consumed case event, dead letter |

| Service | Address |
|---|---|
| api-gateway (clients call this) | `http://localhost:8080` |
| identity-service (direct) | `http://localhost:1112` |
| journey-service (direct) | `http://localhost:1113` |
| risk-streams-service (actuator only, no public API) | `http://localhost:1114` |
| recovery-service (direct) | `http://localhost:1115` |
| capacity-service (direct) | `http://localhost:1116` |
| search-service (direct) | `http://localhost:1117` |
| notification-service (direct) | `http://localhost:1118` |

In Compose, the one-shot `kafka-init` job creates the Kafka topics before journey-service, risk-streams-service and recovery-service start (idempotent, `--if-not-exists`):

| Topic | Partitions | Retention |
|---|---|---|
| `baggage.scan.received.v1` | 6 | 7d |
| `baggage.risk.changed.v1` | 6 | 90d, `compact,delete` (the search rebuild replays it from offset 0) |
| `baggage.scan.anomaly.v1` | 6 | 7d |
| `recovery.case.changed.v1` | 6 | 7d |
| `recovery.capacity.changed.v1` | 6 | 7d |
| `baggage.dead-letter.v1` | 3 | 30d |
| `baggage.bag.registered.v1` | 6 | 7d (published by the journey-service, read by the search-service) |
| `identity.account.verification.v1` | 3 | 1h (published by the identity-service, read by the notification-service; carries an address and a one-time token) |

All use `cleanup.policy=delete` (except `baggage.risk.changed.v1`) and replication factor 1. The job re-applies the `compact,delete` policy of `baggage.risk.changed.v1` on every run. For another topic that already exists (for example auto-created earlier with 1 partition) the partitions are not changed: delete it once in Kafka UI to get these settings. `docker-compose-local.yml` has the same `kafka-init` job, so the topics exist with these settings when you run the services from the IDE.

Kafka tooling (issue #15): `kafka/replay/` holds a replay dataset with a duplicate, an out-of-order and a late scan and `replay.ps1` to publish it; `kafka/dlq/inspect-dlq.ps1` lists `baggage.dead-letter.v1` (read only). The delivery, idempotency and dead-letter rules are in [ADR 0006](docs/adr/0006-exactly-once-business-effects-and-dead-letters.md).

Database migrations (issue #16): every service owns one Liquibase changelog for its schema, changed only by new changesets (expand, then contract) as described in [ADR 0007](docs/adr/0007-data-migration-strategy.md). `docs/migrations/zero-data-loss-demo.ps1` shows a migration over legacy rows with equal row counts and checksums before and after, and [docs/migrations/README.md](docs/migrations/README.md) holds the rollback recipe and its limits. The automated proof is `ScanSourceMigrationTest` (AT-17). The journey-service reads its Liquibase contexts from `JOURNEY_LIQUIBASE_CONTEXTS` (default `expand,contract`; add `dev` for 20 sample bags, `expand` alone to hold back the `NOT NULL` step for one release; an empty value counts as the default).

Compose publishes the direct ports. Each service has `/actuator/health` and `/v3/api-docs`. The Postman collection `AeroTrace` is in `postman/`, see [Postman collection](docs/apis/API.md#postman-collection).

## API response format

| Envelope | Used for | Fields |
|---|---|---|
| `ApiResponse` | success | `success`, `data`, `timestamp` |
| `ApiError` | failure | `code`, `message`, `status`, `path`, `validationErrors`, `timestamp`, `correlationId` |

| Field | Rule |
|---|---|
| `code` | Stable value, e.g. `VALIDATION_ERROR` |
| `validationErrors` | Field and broken rule, never the value |
| Standard formats | Not wrapped |

| Gateway answer | When |
|---|---|
| `503` `SERVICE_UNAVAILABLE` | The request was not delivered. The gateway has no instance of the target service (e.g. until its copy of the Eureka registry lists a service that just started), or cannot connect to it (e.g. the registry still lists an instance that stopped), or all 50 of its connections to that instance stayed busy for 2 s. Retry shortly |
| `502` `BAD_GATEWAY` | No valid answer, e.g. the connection was closed or reset, also partway through an answer of which nothing had been passed on yet. The request may have been processed |
| `504` `GATEWAY_TIMEOUT` | Connected, but no answer within the read timeout (30s), or the answer stalled that long before any of it was passed on. The request may have been processed |
| The connection is closed early | The service failed after part of its answer was already on the way. The status (for example `200`) has been sent and cannot change, so the gateway adds nothing and closes the connection without finishing the response |

Treat a response that ends early (a chunked body without its last chunk, or fewer bytes than its `Content-Length`) as failed, whatever its status. HTTP/1.1 clients report this as an error.

**A reverse proxy in front of the gateway must talk HTTP/1.1 to it.** Over HTTP/1.0 a response with no `Content-Length` has no way to show that it was cut off: it arrives as a `200` with an ordinary close and looks complete. Some proxies use HTTP/1.0 towards their upstreams unless told otherwise (in nginx, set `proxy_http_version 1.1`).

After a `502`, a `504` or a response that ended early, do not blindly repeat a call that changes data: check what happened first, or repeat it only where the API makes that safe, e.g. with the same `Idempotency-Key`.

## Rate limits and lockout of the authentication endpoints

Two places slow down guessing, flooding and costly password hashes.

### api-gateway

Needs Redis. All gateway instances share the buckets.

| Topic | What happens |
|---|---|
| Bucket | One per auth endpoint and client address |
| Default | 12 calls a minute, burst of 10 |
| Refused call | `429` with `ApiError` and `Retry-After` |
| Client address | The connecting peer |
| Behind a TLS proxy | Set `TRUSTED_PROXIES` |
| `X-Forwarded-For` | Read only from trusted proxies |
| Forged headers | Ignored, so no fresh bucket |

### identity-service

Uses PostgreSQL. Instances share the counters, which survive restarts.

| Protection | What happens |
|---|---|
| Lockout trigger | 5 wrong passwords in 15 minutes |
| Lockout length | 15 minutes, fixed, never extended |
| While locked | `login` answers `429` with `Retry-After` |
| While locked | Even the right password is refused |
| While locked | Unknown names get the same answer |
| The failing attempt | Still gets the usual `401` |
| Successful sign-in | Clears the count |
| Reset requests | 3 per name per 15 minutes |
| Over the limit | `429` for 15 minutes, same for unknown names |
| Password hashing | One BCrypt hash per CPU core (min 2) |
| No hash slot in 2 s | `429` with `Retry-After: 1` |
| Stored counters | SHA-256 hash of the name, never the text |
| Audit trail | Lock written once (`LOGIN_LOCKED`, `PASSWORD_RESET_LOCKED`) |
| Metrics | Counted by reason, never by name |
| Cleanup | Idle counters deleted hourly after a day |

### How many requests are allowed?

| Limit | Allowed |
|---|---|
| General API | **10 per second** (burst 20) |
| One auth endpoint, e.g. `login` | **12 per minute** (burst 10) |

### How long must I wait for the next one?

| You sent at once | General API | `login` |
|---|---|---|
| 10 requests | no wait | wait **5 seconds** |
| 20 requests | wait **1 second** | first 10 allowed, wait **5 seconds** |

A request that is too early gets a `429`. Its `Retry-After` header gives the seconds to wait. Change the limits with the `IDENTITY_*` and `AUTH_RATE_LIMIT_*` [variables](#variables).

## Known limitations of the identity-service

| Area | Limitation |
|---|---|
| Lockout | Per typed name, fixed length |
| Lockout | Repeated guessing keeps a victim locked |
| Lockout | Unknown names can be locked too |
| Lockout | Password reset works while locked |
| Password reset | `forgot-password` returns the reset token (no mail yet) |
| Password reset | Anyone knowing a username can take over |
| Password reset | **Keep it away from untrusted callers** |
| Registration | A passenger registration answers `201` with a fixed message, the same for a taken name. A new account signs in only after its owner uses the token of the verification mail; unverified accounts are deleted after 24 h plus a day |
| Registration | Staff creation by an ADMIN still answers `409` for a taken name |
| Sessions | A refresh token is valid 7 days, but a session ends 30 days after its sign-in |
| Sessions | At most 10 active sessions per user; the oldest is ended |
| Staff accounts | Creating staff reads the caller's roles and enabled flag from the database |
| Refresh tokens | Reuse after 10 seconds ends all sessions |
| Refresh tokens | Expired rows deleted hourly after a day |
| Access tokens | Cannot be revoked before they expire (a disabled or demoted user keeps what the token allows, except creating staff) |
| Access tokens | Valid 15 minutes plus a minute of skew |
| Audit trail | Triggers keep it immutable; owner can drop them |
| Audit trail | Use a restricted runtime role where it matters |
| Signing keys | One static pair, read at start-up |
| Signing keys | No JWKS, no `kid`, no rotation |
| Signing keys | Replacing the pair needs restarts, old tokens fail |
| Signing keys | Gateway and journey-service hold the public key |
| Development key | Its private key is in this repository |

## Observability (OpenTelemetry Collector, Tempo, Loki, Prometheus, Grafana)

Both compose files start these tools:

```bash
docker compose -f docker-compose-local.yml up -d otel-collector tempo loki pushgateway prometheus grafana
```

Kafka UI starts with Kafka: `docker compose -f docker-compose-local.yml up -d kafka kafka-ui`.

| Tool | Where | What it does |
|---|---|---|
| OpenTelemetry Collector | `localhost:4318` (HTTP), `localhost:4317` (gRPC) | Routes traces, metrics, logs to the stores |
| Tempo | internal `tempo:3200` | Traces, kept 24 hours |
| Loki | internal `loki:3100` | Logs with trace ids, kept 24 hours |
| Pushgateway | http://localhost:9091 | Holds coverage numbers for Prometheus |
| Prometheus | http://localhost:9090 | Scrapes collector and Pushgateway; alert rules on `/alerts` (`observability/prometheus-rules.yml`) |
| Alertmanager | http://localhost:9093 (no login) | Groups and silences Prometheus alerts and emails them to Mailpit |
| Mailpit | http://localhost:8025 (no login) | Test inbox for the alert emails; forwards nothing, so no real person is notified |
| Grafana | http://localhost:3000 (`admin` / `grafana`) | Dashboards for all three stores |
| Kafka UI | http://localhost:8090 | Browse Kafka topics and messages |

### How the services connect

| Topic | What to know |
|---|---|
| Senders | In Compose every service: the gateway, identity, journey, risk-streams, recovery, capacity, search, notification, config and discovery |
| Protocol | OTLP to the collector, default `localhost:4318` |
| Settings | `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT`, `OTEL_EXPORTER_OTLP_METRICS_ENDPOINT`, `OTEL_EXPORTER_OTLP_LOGS_ENDPOINT` |
| Prometheus | Needs no token, calls no service |
| New services | Get settings from the shared config-repo template |
| Trace in Grafana | Links to request rate and p95 latency |
| Tempo 3 "no jobs found" | Harmless idle message |
| discovery-server traces | Mostly Eureka heartbeats, many and small |

### Dashboards

They are in the AeroTrace folder, provisioned from `observability/grafana`.

| Dashboard | What it shows |
|---|---|
| **AeroTrace - Services** | Request rate, errors, latency, JVM |
| **AeroTrace - Traces** | Single requests, one row per span |
| **AeroTrace - Logs** | Service logs from Loki |
| **AeroTrace - Coverage** | JaCoCo coverage of every module |
| **AeroTrace - Kafka Topics** | Messages, errors, send time per topic |
| **AeroTrace - Kafka Streams** | Streams state, HIGH-risk bags, lag, risk/anomaly/dead-letter events, state stores |
| **AeroTrace - Outbox** | Outbox backlog, delay, failures, relay runs |
| **AeroTrace - Alerts** | Pending and firing alerts, Alertmanager state, the pending contract migration step |
| **AeroTrace - Elasticsearch** | Search indexing lag, outcomes and rebuilds (search-service); cluster health, heap, index sizes and search/indexing rates (`elasticsearch-exporter`) |

| Dashboard | How to use it |
|---|---|
| Services | Pick the service in the dropdown |
| Traces | Filter by service and "Slower than" |
| Traces | Click **Trace ID** to open the whole request |
| Logs | Filter by service, level, text |
| Logs | **Open trace in Tempo** from any line |
| Logs | **Logs for this span** from a trace |
| Logs | "Logs of one trace": paste a *Trace ID* |
| Coverage | Green = gateway gate (90 % lines) |
| Coverage | Branch gate is 60 % |
| Coverage | Lists classes below the 90 % line gate |
| Kafka Topics | Pick topics, open a send trace |
| Kafka Topics | Link opens Kafka UI for messages |
| Kafka Streams | Pick the application; Running, lag and processing errors should stay green |
| Kafka Streams | Dead letters or processing errors above 0 need a look |
| Kafka Streams | Link opens the consumer group in Kafka UI |
| Outbox | Waiting and oldest should stay near 0 |
| Outbox | Parked above 0 needs a person |
| Outbox | Open a relay run to see its sends |

Tables of the Traces dashboard:

| Table | Content |
|---|---|
| Requests | Requests the service handled |
| Failed | HTTP 4xx/5xx or errors |
| Slow | 500 ms or more |
| Calls to other services | Outgoing calls |
| Eureka | Heartbeats and fetches, kept apart |

Logs reach the collector through Spring Boot's OTLP export and a Logback appender in each `logback-spring.xml`. The console output is unchanged.

### Coverage script

Grafana cannot read JaCoCo reports. Run this from the project root (PowerShell or the IntelliJ terminal). It builds, then pushes the numbers:

```bash
powershell -ExecutionPolicy Bypass -File .\observability\push-jacoco.ps1
```

| Topic | What to know |
|---|---|
| Needs | Pushgateway, Prometheus and Docker running |
| Build | Runs `mvn verify`, pushes nothing if it fails |
| `-SkipBuild` | Pushes reports of an earlier build |
| `-MavenArgs '-pl','identity-service','-am'` | Builds only some modules |
| Source | `<module>/target/site/jacoco/jacoco.csv` |
| Target | `http://localhost:9091` (`-PushgatewayUrl` or `PUSHGATEWAY_URL`) |
| Pushing again | Replaces that module's numbers |
| Trend charts | Use Prometheus history, lost if container removed |
| No branches | Shows "n/a" for branch coverage |

If you add a dashboard file while Grafana runs, restart it: `docker restart grafana`.
