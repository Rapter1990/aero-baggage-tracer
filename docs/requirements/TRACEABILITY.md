# Traceability: business rules and acceptance tests to issues

Sources of truth: [BUSINESS_RULES.md](BUSINESS_RULES.md) and [ACCEPTANCE_TESTS.md](ACCEPTANCE_TESTS.md) (copied from the case study, sections 6 and 18). The owning issue is taken from `docs/issues/GITHUB_ISSUES.md`.

**Convention.** A test that proves a rule or scenario carries its id in the `@DisplayName` (for example `AT-09 two parallel requests create one case`). The "Test" column is filled in by the PR that adds the test. Backlog issue #21 reviews the whole table.

## Business rules

| Rule | Owning issue | Test |
|------|--------------|------|
| BR-01 | #11 Recovery Service | `RecoveryCaseApiTest` (AT-09 and the BR-01 cases), `RiskEventHandlerTest` (events never open a second case) |
| BR-02 | #10 Risk Streams | `LegRiskTest` (the threshold boundary), `AcceptanceScenariosTest` (AT-07) |
| BR-03 | #10 Risk Streams | `ScanAnomalyTest`, `AcceptanceScenariosTest` (AT-06); consumed in #11: `ScanAnomalyHandlerTest` |
| BR-04 | #12 Capacity Service | `ReservationApiTest` (AT-11 and the BR-04 cases), `RedisOfflineTest` (AT-19), `OpenApiDocsTest` (the 409 contract) |
| BR-05 | #11 Recovery Service | `RecoveryStateMachineTest`, `RecoveryCaseApiTest` |
| BR-06 | #9 Journey Service (also #10 for the stream grace) | journey side: `ScanAcceptanceTest` (flagged, kept, never replaces a newer state); stream side: `LateEventGraceTest` (the grace edge, to the millisecond) |
| BR-07 | #11 Recovery Service | `RecoveryStateMachineTest`, `RecoveryCaseApiTest` |
| BR-08 | #14 Notification Service | `NotificationRepositoryTest` (the unique `(recipient, event_id, template)` key), `CaseChangedHandlerTest`, `RecipientResolverTest`, `TemplateSelectorTest`, `DeliveryDispatcherTest` (retries never make a second row), `BackoffPolicyTest`, `PiiLoggingTest` |

## Acceptance tests

| Scenario | Owning issue | Test |
|----------|--------------|------|
| AT-01 | #9 | `RegistrationAcceptanceTest` |
| AT-02 | #9 | `RegistrationAcceptanceTest` (also under 8 parallel registrations of one tag) |
| AT-03 | #9, #10 | journey side: `ScanAcceptanceTest` (same Idempotency-Key); stream side: `ScanDeduplicationTest`, `ScanAnomalyTest` (one scan delivered three times counts once); consumers: `RiskEventHandlerTest`, `CapacityEventHandlerTest`, `ScanAnomalyHandlerTest` |
| AT-04 | #9, #10 | journey side: `ScanAcceptanceTest` (ordered by event time); stream side: `LateEventGraceTest` |
| AT-05 | #9 | `ScanAcceptanceTest`; input data: `ReplayDatasetTest` |
| AT-06 | #10 | `AcceptanceScenariosTest` |
| AT-07 | #10 | `AcceptanceScenariosTest` |
| AT-08 | #10 | `AcceptanceScenariosTest` |
| AT-09 | #11 | `RecoveryCaseApiTest` |
| AT-10 | #11 | `RecoveryStateMachineTest`, `RecoveryCaseApiTest` |
| AT-11 | #12 | `ReservationApiTest` (50 parallel requests, 10 slots, real PostgreSQL) |
| AT-12 | #11 | `CapacitySagaTest` (against a stub capacity-service; the real service is #12) |
| AT-13 | #14 | `CaseChangedKafkaTest` (same event published twice, redelivery after a consumer restart), `CaseChangedHandlerTest` (16 threads, one event), `NotificationRepositoryTest` (16 writers, one winner) |
| AT-14 | #11, #15 | `KafkaOutageTest` (a real broker is paused during a move: it commits, the events stay pending, and are published in order after the broker is back, at least once: an attempt the outage cut off may land twice with the same event id, which consumers dedupe); `RecoveryCaseApiTest` (case level). The journey-service's outbox is #15's: `JourneyKafkaOutageTest` (a real broker is paused while three scans are accepted: they commit, their events stay pending, and are published in commit order after the broker is back, at least once). Contracts: `TopicContractTest`, `ReplayDatasetTest` (AT-03, AT-04, AT-05 input data) |
| AT-15 | #9, #8 | `OwnershipAndRolesTest` (another passenger's bag answers 404, the same as an unknown tag) |
| AT-16 | #7 | `GatewaySecurityTest`; role by endpoint in each service: `SecurityMatrixTest` (capacity, search, recovery), `AuthorizationMatrixTest` (identity), `OwnershipAndRolesTest` (journey), `NotificationApiTest` |
| AT-17 | #16 | `ScanSourceMigrationTest` (the real journey-service changelog on PostgreSQL in Testcontainers: V1 applied, legacy rows loaded, V2 and V3 applied; row count and checksum of every old column equal before and after, `scan_source` mandatory, `scan_audit` still append-only, a second run changes nothing, V3 halts while a row has no source, V3 waits for its `contract` context, an unknown source is refused by the CHECK, a failed backfill rolls back as a whole, the rollback and the `dev` sample data are exercised, and an empty contexts setting does not run the sample data: `LiquibaseContextsGuardTest`, `EmptyLiquibaseContextsTest`). Demo: `docs/migrations/zero-data-loss-demo.ps1`; strategy: ADR 0007 |
| AT-18 | #13 (sources #28, #29) | End to end: `RebuildAgainstRealOwnersTest`. The search-service's real export client and rebuild job (scope `ALL`) read the real `/internal/v1/export/...` endpoints of the packaged recovery-service and journey-service jars, running as their own processes on a real PostgreSQL and publishing through their outboxes to the Kafka the search-service consumes; Elasticsearch is the pinned Testcontainers image. The source is created through the owners' public APIs: 150 cases (more than one export page of 100) at versions 1, 2, 3 and 5, and 120 bags. Asserted against the owners' own tables: `_count == N`, the ids equal the source ids, no id twice, stored versions equal the source versions, `_alias/cases-read` names one index, stale events written during the build leave the newest version and a move the owner makes during the build ends at its new version, every bag has one journey with its legs and airlines, a second run gives the same result, and every table of both schemas is unchanged by the rebuilds (row counts and checksums). Not on the path: the gateway (no route to `/internal/**` by design), Compose and the identity-service (tokens are signed with a key made for the run); the stale events are handed to the indexer directly, the owner's move arrives through Kafka. Search side with a steerable stand-in (a race at a chosen page, failing and misbehaving pages): `RebuildFromSourceTest`, `JourneyRebuildTest`, `ReindexSafetyTest`. Owner side: `CaseExportApiTest` (#29), `BagExportApiTest` (#28) |
| AT-19 | #12 | capacity side: `RedisOfflineTest` (the service has no Redis; an unreachable Redis cannot change the 50-for-10 result); recovery side (no duplicate case with Redis down): `RedisDownTest` |
| AT-20 | #19 | `OutboxRelayKafkaTest` (an event is published with a `traceparent` on the trace of the request that stored it); on the running stack `python docker/tools/trace_check.py` finds one Tempo trace holding the gateway, the journey-service, the relay's Kafka send and the search-service consumer span |
| AT-21 | #19 | `RegistrationAcceptanceTest` (the registration INFO line, free of the bag tag and the passenger), `StructuredLogTest` (JSON fields); on the running stack `trace_check.py` finds that line in Loki by the trace's `trace_id` |
| AT-22 | #11 | application level: `ApplicationRestartTest` (a second instance on the same database finds the committed case, history and events). |
| AT-23 | #20 | `WorkflowTest` in `docker/tools/test_workflows.py` (`test_AT_23_*`: every release job depends on verify, scan, tooling-tests and images with no `always()`, only on main; the gate waits for SonarQube; `simulate_gate_failure` makes it fail on purpose). Run evidence: `ci-cd.yml` run by hand on main with `simulate_gate_failure`, see docs/CI-CD.md |
| AT-24 | #20 | `DeployTest` in `docker/tools/test_deploy.py` (a failed smoke test or compose up redeploys the previous tag and smoke tests it; the drill; a failed rollback is reported), `WorkflowTest` (`test_AT_24_*`). Run evidence: `ci-cd.yml` run by hand on main with `rollback_drill`, see docs/CI-CD.md |

`docker/tools/test_traceability.py` (CI job `tooling-tests`) fails when a rule or scenario has no test carrying its id, when its row here is empty, or when a row names a test that does not exist.

## Test strategy (issue #21)

| Level | Tools | Where |
|-------|-------|-------|
| Unit | JUnit 5, Mockito | domain rules, validators, state machine |
| Stream topology | `TopologyTestDriver`, fixed event times | risk-streams-service, including the grace edge |
| Integration | Spring Boot, Testcontainers (PostgreSQL, Kafka, Redis, Elasticsearch) | every service that owns data or consumes events, except risk-streams-service (topology tests above) |
| Concurrency | real database, parallel callers | AT-09 (one case from two attempts), AT-11 and AT-19 (50 requests, 10 slots) |
| Security | role by endpoint, token verification, token forwarding at the gateway | AT-15, AT-16 |
| Outbound HTTP | a stub server | `CapacitySagaTest` (timeouts and errors of the `@HttpExchange` capacity client), `HttpSourceExportClientTest` (the export client: error answers and the read timeout) |
| Delivery | Python `unittest` | AT-23, AT-24, this table |

**Coverage gate.** Every module with Java code fails `mvn verify` below 80 % line coverage (`jacoco:check`; the api-gateway asks for 90 % lines and 60 % branches). The services leave their application's `main` class out of the gate; the api-gateway counts it. The table in CI leaves out the same classes as the gates. CI shows the coverage of every module in the job summary and uploads the reports.
