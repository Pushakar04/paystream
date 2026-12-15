# ADR-0005: Transactional outbox instead of direct publishing

| | |
|---|---|
| **Status** | Accepted |
| **Date** | 2026-12-15 |
| **Phase** | 6 (design `docs/phases/phase-06-outbox.md`, decisions P6-1..12) |

## Context (the problem)

A service changes a row in MySQL and must tell other services about it on Kafka. The two writes can't be made atomic (the *dual write* problem):

| Order | What goes wrong |
|---|---|
| Publish, then commit | The commit fails or rolls back, but the event is out: consumers act on something that never happened |
| Commit, then publish | The process dies between the two, or Kafka is down: the change is real, but nobody hears about it |

Phase 2's revocation had exactly the second shape: commit, then Redis `DEL` + `PUBLISH`, with a `503` when Redis failed and a 10 s TTL as the safety net.

## Decision

1. **Write the event in the business transaction.** `OutboxWriter.append(envelope)` inserts into `outbox_events` and refuses to run without an active transaction (`Propagation.MANDATORY`). The row holds the event codec's exact bytes (`MEDIUMBLOB`), not a `JSON` column. Business code never uses `KafkaTemplate`, and a convention test enforces this.
2. **One relay per service publishes.** A DB lease (`outbox_relay_lease`) with a fencing token elects a leader. The leader reads pending rows **without locks**, sends them asynchronously (`acks=all`, idempotent producer), waits for the acks **in id order**, then marks the **successful prefix** in a short transaction fenced by its token.
3. **Rows are never skipped.** A row that can't be published blocks the rows behind it, with a `max.attempts` alert. Published rows are purged after 7 days.
4. **Consumers expect duplicates (at-least-once).** The first consumer, the api-gateway, has two listeners on `merchant.events`:
   - a **durable group** that deletes Redis (L2) and commits only after the delete;
   - a **group-less broadcast** that evicts each instance's in-process cache (L1), deleting L2 first.

   Only a Redis outage is retried, with unbounded blocking backoff. Everything else goes to a dead-letter topic owned by the consumer.

## Alternatives considered

| Option | Pros | Cons |
|---|---|---|
| Publish after commit (Phase 2 style) | Simple, lowest latency | Loses events on crash or broker outage; needs a TTL or a sweep to bound the damage |
| **Debezium / CDC on the binlog** | No polling, lower latency, no relay code | Kafka Connect to run and upgrade; binlog access rights; one more moving part than a 16 GB laptop and a free-tier AWS account should carry. Revisit at scale |
| Listen to yourself (publish first, consume your own event to update the DB) | One write | Read-your-writes breaks (API returns before the DB has the change); much harder reasoning |
| Kafka transactions chained with the DB transaction | "Exactly once" on paper | Not atomic across two resources (best-effort 1PC); same crash window |
| Relay on **every** instance with `SELECT … FOR UPDATE SKIP LOCKED` (blueprint's first draft) | Scales the relay horizontally | Two instances take rows of one aggregate in different batches and send them out of order; holds row locks across network I/O |

## Trade-offs

- **Latency:** event visible after the relay's next poll (100 ms idle) plus the send. Measured functionally: revoke → `401` on the gateway in 122–144 ms on the Compose stack (Phase 2 pub/sub: 38 ms). These are single E2E runs, not benchmarks.
- **Throughput:** one relay per service is a ceiling. It hasn't been measured; Phase 15 does.
- **Writes:** one extra `INSERT` per event in the business transaction, plus purging.
- **Duplicates:** a crash between send and mark republishes. Every consumer must be idempotent (the gateway's evictions are; Phase 7 adds the inbox).

## Failure implications

| Failure | Behaviour |
|---|---|
| Crash after commit, before publish | Next leader publishes it (E2E: delivered 13–14 s after restart, incl. JVM startup) |
| All Kafka brokers down | APIs keep working; rows wait; drained in per-aggregate order when brokers return (E2E: 10–11 s after `docker start`) |
| Leader paused past its lease | Two senders briefly → duplicates; fencing stops the stale leader's marks |
| Gateway Redis down during a revocation | L1 evicted at once; L2 cleaner waits and retries; revoke itself still `204` |
| Undecodable message | Dead-letter topic `paystream.merchant.events.v1.api-gateway.dlt` (30 d), partition keeps flowing |

## Scalability implications

The leader's pending scan is an index range on `idx_outbox_pending` (EXPLAIN-tested). If one relay per service becomes the bottleneck, the options are: shard the relay by `partition_key` hash (one lease per shard, order kept per aggregate), or move to CDC.

## Revisit when

- Relay lag under load (Phase 15) exceeds the alert threshold with the relay CPU-bound.
- An operations team exists that already runs Kafka Connect.

## Verification

- Library: 34 unit + 24 IT, 12/12 mutations caught (6a).
- Producers: 21 tests, 8/8 mutations (6b).
- Consumer: 9 unit + 4 IT (two gateway instances, Redis paused, durable resume, poison → DLT), 6/6 mutations (6c).
- `scripts/e2e/phase-06.sh` covers both exit criteria and revocation, including while Redis is stopped.
