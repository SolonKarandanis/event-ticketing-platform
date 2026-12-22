---
status: accepted
---

# Transactional outbox for ticket events, ordered per ticket

ticket-service publishes `ticket.purchased` and `ticket.cancelled` to RabbitMQ from an `AFTER_COMMIT` listener, so a broker outage at commit time silently loses the event and analytics-service drifts from the truth. We replace that with a transactional outbox: the event is written to an `outbox_message` table in the same transaction as the ticket change, and a poller on each ticket-service node publishes it afterwards, retrying with backoff until RabbitMQ confirms it. Events of the same ticket are published strictly in the order they were written (an `ordering_key` per ticket), because a cancel that reaches analytics before its purchase is silently lost there.

The design is a cut-down port of the EPPS outbox engine (reference: `0007-epps-outbox-engine.md`, outside this repo).

## What we keep from EPPS

- One `outbox_message` row per event, JSON payload in `TEXT`, statuses `PENDING → PROCESSING → DONE | DEAD`.
- Claim with `UPDATE … WHERE id IN (SELECT … FOR UPDATE SKIP LOCKED) RETURNING`, so both nodes poll the same table without blocking each other or double-claiming.
- A lease (`lease_owner`, `lease_until`) on every claim; a crashed node's rows are reclaimed when the lease expires. `lease_owner` includes a per-start instance id.
- Every state change guarded by `status = 'PROCESSING' AND lease_owner = ?`, so a node that lost its lease cannot overwrite another node's outcome.
- `attempts` counted at claim time; exponential backoff with ±20 % jitter; a permanent failure goes `DEAD` at once.
- All timestamps compared against the database clock (`now()`), never a node's clock.
- The ordering gate: a message is not claimable while an earlier message with the same `ordering_key` is `PENDING`, `PROCESSING` or `DEAD`.
- `DONE` rows purged after a retention period; `DEAD` rows kept until an operator retries or deletes them.
- Backlog and blocked-group counts exposed as metrics (Micrometer/Prometheus instead of JMX).

## What we leave out, and why

- **Lanes, the wake semaphore and cluster slots (`outbox_lane_slot`).** They exist in EPPS to share threads between many handlers and to keep many nodes from flooding slow receivers. We have one handler, two nodes with one poller each, and RabbitMQ as the only receiver. `SKIP LOCKED` plus leases is what two nodes need. A wake-after-commit hook can be added later for latency.
- **Handler pause/probe and the `wait`/`fail` unavailability policies.** Backoff alone copes with a broker outage at our volume.
- **Admin UI, trace propagation, `payload_kind`/`payload_version`.** Not needed yet. Payloads are always snapshots of the event.

## Decisions specific to this project

- **The poller runs on `@Scheduled`, not Quartz.** Quartz is clustered in staging and runs a job on one node only. The outbox wants both nodes polling, and `SKIP LOCKED` already keeps them apart.
- **A message is `DONE` only after a RabbitMQ publisher confirm.** `convertAndSend` alone is fire-and-forget. Marking `DONE` without a confirm would also release the next message of the same ticket too early.

- **Short leases and graceful shutdown.** A lease lasts 30–60 s, not EPPS's 300 s: a publish takes milliseconds, and because of the ordering gate a held lease also holds back that ticket's later events. On shutdown (SIGTERM, VM reboot, pod eviction) the poller stops claiming, finishes its in-flight message and releases its leases instead of leaving them to expire.

## When to revisit

The decision to leave out lanes, the wake semaphore and cluster slots assumes one fast receiver (RabbitMQ) and a small, fixed number of pollers. Revisit it when either changes:

- **The number of pollers follows HTTP scaling** (for example ticket-service on Kubernetes behind an autoscaler). First, move the poller into its own Deployment with a fixed replica count and disable it in the API pods, so dispatch concurrency no longer depends on traffic.
- **A slow or rate-limited receiver is added** (webhooks, an email provider, a search index). A dedicated dispatcher Deployment comes first. Database-backed cluster slots are added only if one Deployment's replica count can't express the limit, for example several handlers needing different caps.
- **Idle polling load or latency matters with many pods.** Add a wake-after-commit hook (Spring `TransactionSynchronization.afterCommit`) and poll less often.

None of these needs a change to `outbox_message`.

## Considered options

- **Keep publishing after commit (status quo).** Loses events on a broker outage. Rejected.
- **Order-independent consumer instead of producer ordering.** analytics-service would upsert on cancel so the row ends up correct whichever event arrives first, and the outbox would need no ordering gate. Rejected in favour of making the producer guarantee per-ticket order.

## Consequences

- **Ordering holds only if analytics-service keeps it.** It must consume one message at a time (`prefetch(1)`), and a failed message must be retried rather than dropped. Otherwise the broker or consumer can reorder or lose what the outbox ordered.
- **A `DEAD` message blocks every later event of its ticket** until an operator retries or deletes it. Blocked groups therefore need a metric and an operator path (endpoint or runbook).
- **Delivery is at-least-once.** analytics-service is already idempotent on `ticket_id`.
- **The claim and state-change SQL is Postgres-specific** (`SKIP LOCKED`, `RETURNING`, arrays). Where Spring Data can't express it, it goes through a dedicated store class, a deliberate exception to the explicit-`@Query` repository convention.
