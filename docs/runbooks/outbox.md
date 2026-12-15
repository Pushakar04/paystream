# Runbook: transactional outbox

Applies to every service that uses `libs/paystream-outbox` (merchant-service, payment-service).
Design: [Phase 6](../phases/phase-06-outbox.md). Alert wiring is Phase 18; the thresholds below
are what it will use.

## How it works, in 4 lines

1. A business transaction writes its event into `outbox_events` (same commit or nothing).
2. One instance per service holds the lease in `outbox_relay_lease` and relays pending rows to
   Kafka in `id` order, `acks=all`.
3. It marks only the rows Kafka acknowledged, up to the first failure. Everything after it is
   sent again next round, so consumers may see duplicates.
4. Published rows are deleted after 7 days. Pending rows are never deleted or skipped.

## Signals

| Metric | Normal | Look at it when |
|---|---|---|
| `paystream_outbox_oldest_pending_age_seconds` (leader only, refreshed every 5 s) | < 1 | > 60 for 2 min |
| `paystream_outbox_pending` | ~0 | growing |
| `paystream_outbox_max_attempts` | 0 | ≥ 10: one row keeps failing (poison) |
| `sum(paystream_outbox_relay_leader)` per service | 1 | 0 for > 1 min (nobody relays), or > 1 (should be impossible) |
| `paystream_outbox_publish_failures_total{reason}` | 0 | rising: `reason` names the Kafka exception |
| `paystream_outbox_fenced_total` | 0 | rising: an instance kept relaying after losing its lease (GC pauses, frozen VM) |

## Inspect

Run these in the service's own database (`merchant_db` or `payment_db`).

```sql
-- backlog and the row everything is waiting behind
SELECT COUNT(*) AS pending, MIN(created_at) AS oldest FROM outbox_events WHERE published_at IS NULL;
SELECT id, event_type, partition_key, publish_attempts, last_error, created_at
  FROM outbox_events WHERE published_at IS NULL ORDER BY id LIMIT 5;
```
```sql
-- who leads, and until when (DB clock)
SELECT owner, token, expires_at, NOW(6) FROM outbox_relay_lease;
```
```sql
-- "was this payment announced, and when?" (payments are keyed by their public id)
SELECT event_type, aggregate_version, created_at, published_at
  FROM outbox_events WHERE partition_key = 'pay_...' ORDER BY id;
```

## Situations

**Kafka down or unreachable.** Expected behaviour, nothing to do in the database: rows wait, the
relay backs off (up to 5 s), and the backlog drains in order when Kafka is back (Phase 6 E2E:
15 events drained 8 s after the brokers started). Fix Kafka. If the outage is long, watch the
database size: one row is ~1 KB.

**No leader** (`sum(relay_leader) = 0`). Either every instance has `paystream.outbox.enabled=false`
(`OUTBOX_RELAY_ENABLED`), or none can reach the database (lease attempts log
`Outbox lease attempt failed`). A crashed leader is replaced within the lease TTL (10 s) plus one
attempt interval (3 s); a graceful shutdown hands over at once.

**One row keeps failing** (`max_attempts` ≥ 10, same `id` at the head of the backlog). Every row
behind it waits: this is deliberate, skipping it could drop a revocation. Read `last_error`:

- `RecordTooLargeException`: the relay's `max.request.size` (2 MiB) or the broker/topic
  `max.message.bytes` was lowered below the event size. Restore the limit.
- `UnknownTopicOrPartitionException` / authorization errors: the topic is missing or the
  producer lost its ACL. Recreate the topic (IaC) or the ACL.
- Anything else: fix the cause. **Never delete or mark the row by hand** unless an incident
  decision says so in writing: the event would be lost for every consumer.

**Duplicates seen downstream.** Expected after a relay crash, a failover or a Kafka timeout
(at-least-once). Consumers deduplicate by `event_id` and ignore `aggregate_version` ≤ what they
applied. If a consumer can't cope, that consumer has the bug.

**Pausing the relay on one instance** (chaos tests, debugging): start it with
`OUTBOX_RELAY_ENABLED=false`. It still writes events; another instance relays them.
