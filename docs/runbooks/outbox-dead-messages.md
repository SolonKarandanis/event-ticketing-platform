# Runbook: DEAD outbox messages

ticket-service delivers ticket events (`ticket.purchased`, `ticket.cancelled`) to RabbitMQ through the transactional outbox (`outbox_message` table, [ADR 0001](../adr/0001-transactional-outbox-for-ticket-events.md)). A message goes **DEAD** when delivery failed permanently or used all its attempts (default 10, the last ones about an hour apart). A DEAD message is never retried on its own.

**Why it matters:** a ticket's events are delivered in order. A DEAD purchase **holds back** that ticket's cancel until someone acts, so analytics keeps counting a cancelled ticket as sold.

## 1. Notice

On `/actuator/prometheus` of ticket-service:

| Metric | Meaning | Act when |
|---|---|---|
| `outbox_messages{state="dead"}` | DEAD messages | above 0 |
| `outbox_blocked_groups` | tickets whose later events are held back by a DEAD one | above 0 |
| `outbox_oldest_due_age_seconds` | how far delivery is behind | stays above a few minutes |
| `outbox_messages{state="waiting"}` | messages waiting out a retry | climbing: deliveries are failing right now |

Logs: `outbox.dead|...` (ERROR) for every message that went DEAD, `outbox.retry|...` (WARN) for every failed attempt.

## 2. Look

Run against the ticket-service database.

```sql
-- What is DEAD, and why
SELECT id, message_type, correlation AS ticket_id, attempts, updated_at AS dead_since, last_error
  FROM outbox_message
 WHERE status = 'DEAD'
 ORDER BY id;

-- Which tickets are blocked, and how much is waiting behind each
SELECT d.id AS dead_id, d.ordering_key AS ticket_id, d.message_type,
       (SELECT count(*) FROM outbox_message p
         WHERE p.ordering_key = d.ordering_key AND p.id > d.id AND p.status = 'PENDING') AS waiting_behind
  FROM outbox_message d
 WHERE d.status = 'DEAD' AND d.ordering_key IS NOT NULL
 ORDER BY d.id;

-- One message in full
SELECT * FROM outbox_message WHERE id = :id;
```

## 3. Decide

Read `last_error`:

| `last_error` says | Cause | Do |
|---|---|---|
| `unroutable: no queue is bound to ticket.…` | No consumer queue exists yet, e.g. analytics-service has never started against this broker | Start analytics-service (it declares its queue), then **retry** |
| `nacked by the broker` | RabbitMQ refused it (queue limit, disk or memory alarm) | Fix the broker, then **retry** |
| connection refused, timeout, `Attempts exhausted` | RabbitMQ was down longer than the retries lasted | Check RabbitMQ is up, then **retry** |
| `Attempts exhausted: lease expired on claim …` | The poller died or hung while delivering it, every time | Check the ticket-service logs around `dead_since`, then **retry** |
| anything about the payload | The event itself is bad | Do not retry. Open an issue with the payload. **Delete** only once analytics has been put right by hand |

When in doubt, **retry**. Delivery is at-least-once and analytics-service ignores duplicates, so retrying a message that was in fact delivered is harmless.

## 4. Act

Retry puts the message back in the queue with a fresh set of attempts. The pollers pick it up within a second, and once it is delivered the events held behind it follow in order.

```sql
-- Retry one message
UPDATE outbox_message
   SET status = 'PENDING', attempts = 0, next_attempt_at = now(), updated_at = now(),
       lease_owner = NULL, lease_until = NULL
 WHERE id = :id AND status = 'DEAD';

-- Retry every DEAD message (after fixing a broker-wide cause)
UPDATE outbox_message
   SET status = 'PENDING', attempts = 0, next_attempt_at = now(), updated_at = now(),
       lease_owner = NULL, lease_until = NULL
 WHERE status = 'DEAD';

-- Delete one message: it will never be delivered, and the ticket's held-back events go out next
DELETE FROM outbox_message WHERE id = :id AND status = 'DEAD';
```

Always keep `AND status = 'DEAD'`: it stops these statements from touching a message a poller is delivering right now.

## 5. Check

- `outbox_messages{state="dead"}` and `outbox_blocked_groups` go back to 0 within a minute (metrics refresh every 30 s).
- If a retried message goes DEAD again, its `last_error` says why. Go back to step 3.
