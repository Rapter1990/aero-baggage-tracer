# ADR 0008: where state lives and how it changes

Status: accepted (documentation issue #23; records what issues #10 and #11 built)

## Context

Two kinds of state decide what happens to a late bag: the recovery case, which people move and which
must never be lost or changed twice, and the running picture of each leg, which is derived from scan
events and must survive a restart.

## Decision

### Recovery cases: PostgreSQL, a state machine and optimistic locking

1. **One state machine** (`RecoveryStateMachine`): `OPEN` to `ASSESSING` to `RESERVED` to
   `IN_TRANSIT` to `RESOLVED`. `CANCELLED` and `CLOSED_AS_UNRECOVERABLE` can be reached from every
   open state. The three final states never move again (BR-05, BR-07). A move needs a reason.
2. **Optimistic locking.** Every change is one guarded update
   (`... where id = :id and version = :expectedVersion`) that raises the version. Zero rows changed
   means someone else was first: `409 VERSION_CONFLICT`. No row is locked while a person decides.
3. **History.** Every move and assignment writes who, when and why in the same transaction as the
   change, together with the outbox row of the event.
4. **One active case per bag and leg** is a partial unique index, not an application check (BR-01).
5. **Repeats.** A create repeated with the same `Idempotency-Key` returns the same case as it is
   now; a repeated move returns that move's answer. Assignment takes no key: assigning the same
   handler again changes nothing.

### Leg risk and scanner anomalies: Kafka Streams state stores

The risk-streams-service keeps four persistent key-value stores, backed by changelog topics, with
`processing.guarantee=exactly_once_v2`:

| Store | Holds |
|---|---|
| `scan-dedup-store` | Scan event ids already processed, evicted after 7 days (`RISK_DEDUP_RETENTION`) |
| `leg-state-store` | The state of each leg that the risk rules read |
| `departure-index-store` | Legs by departure, so quiet legs are re-evaluated and evicted |
| `anomaly-window-store` | Recent rejected transitions, for the 5 minute window (BR-03) |

The stores are a derived view: they are rebuilt from the changelog topics after a restart or a
move to another instance. Changing the application id starts them empty.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Pessimistic row locks | A case is moved by people; a lock held across their decision blocks others |
| Event sourcing for cases | The current state and a history table answer every query the service has |
| Leg state in Redis or PostgreSQL | A write per scan outside the stream transaction loses exactly-once |

## Consequences

- A client must reload after `409 VERSION_CONFLICT`.
- Standby replicas are off by default (`RISK_STREAMS_STANDBY_REPLICAS=0`), so a failover restores
  from the changelog before it processes again.
