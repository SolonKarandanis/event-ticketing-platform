package com.etp.ticketservice.outbox;

import java.time.Duration;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * All SQL of the outbox. Plain SQL through {@link JdbcClient}, not a Spring Data repository: the
 * claim relies on {@code FOR UPDATE SKIP LOCKED}, and {@code UPDATE ... RETURNING}, which JPQL
 * cannot express (the exception to the explicit-{@code @Query} convention recorded in ADR 0001).
 *
 * <p>{@link #enqueue} joins the caller's transaction and refuses to run without one: the row must
 * commit or roll back with the business change. Every other method commits on its own ({@code
 * REQUIRES_NEW}), so a poller never holds a connection or a lock while a handler talks to the
 * broker.
 */
@Component
@RequiredArgsConstructor
public class OutboxStore {

    private static final String COLUMNS =
            "id, handler, message_type, payload, correlation, ordering_key, attempts";

    /**
     * A message with an ordering key is claimable only while no earlier message (lower id) of the
     * same key is PENDING, PROCESSING or DEAD: messages of one key go out one at a time, in the
     * order they were written, and a DEAD one holds back the rest until an operator retries or
     * deletes it. The subquery reads without locking, so a row another poller is claiming right now
     * still counts (as its committed PENDING state).
     */
    private static final String ORDERING_GATE =
            """
             AND (o.ordering_key IS NULL OR NOT EXISTS (
                   SELECT 1 FROM outbox_message e
                    WHERE e.ordering_key = o.ordering_key AND e.id < o.id
                      AND e.status IN ('PENDING', 'PROCESSING', 'DEAD')))
            """;

    private static final String CLAIM_DUE =
            """
            UPDATE outbox_message m
               SET status = 'PROCESSING',
                   lease_owner = :owner,
                   lease_until = now() + make_interval(secs => :leaseSeconds),
                   attempts = m.attempts + 1,
                   updated_at = now()
             WHERE m.id IN (
                   SELECT o.id FROM outbox_message o
                    WHERE ((o.status = 'PENDING' AND o.next_attempt_at <= now())
                           OR (o.status = 'PROCESSING' AND o.lease_until < now()))
                      AND o.handler IN (:handlers)
            """
                    + ORDERING_GATE
                    + """
                            ORDER BY o.id
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED)
                    RETURNING\s\
                    """
                    + COLUMNS;

    private final JdbcClient jdbcClient;

    @Transactional(propagation = Propagation.MANDATORY)
    public long enqueue(
            String handler,
            String messageType,
            String correlation,
            String orderingKey,
            String payload) {
        return jdbcClient
                .sql(
                        """
                        INSERT INTO outbox_message
                            (handler, message_type, status, payload, correlation, ordering_key,
                             attempts, next_attempt_at, created_at)
                        VALUES (:handler, :messageType, 'PENDING', :payload, :correlation,
                                :orderingKey, 0, now(), now())
                        RETURNING id
                        """)
                .param("handler", handler)
                .param("messageType", messageType)
                .param("payload", payload)
                .param("correlation", correlation)
                .param("orderingKey", orderingKey)
                .query(Long.class)
                .single();
    }

    /**
     * Claims up to {@code limit} due messages of the given handlers for {@code owner}, oldest
     * first, skipping rows another poller has locked. Due means PENDING and past its
     * next_attempt_at, or PROCESSING with an expired lease (its poller died or hung). Counts an
     * attempt on each. Sorted by id here because {@code UPDATE ... RETURNING} returns rows in no
     * particular order.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<OutboxMessage> claimDue(
            String owner, Duration lease, int limit, Collection<String> handlers) {
        if (handlers.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql(CLAIM_DUE)
                .param("owner", owner)
                .param("leaseSeconds", seconds(lease))
                .param("handlers", List.copyOf(handlers))
                .param("limit", limit)
                .query(OutboxMessage.class)
                .list()
                .stream()
                .sorted(Comparator.comparingLong(OutboxMessage::id))
                .toList();
    }

    /**
     * The handler succeeded. Guarded by the lease: returns {@code false}, and changes nothing, when
     * {@code owner} no longer holds the message (its lease expired and another poller claimed it).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markDone(long id, String owner) {
        return jdbcClient
                        .sql(
                                """
                                UPDATE outbox_message
                                   SET status = 'DONE', done_at = now(), updated_at = now(),
                                       lease_owner = NULL, lease_until = NULL, last_error = NULL
                                 WHERE id = :id AND status = 'PROCESSING' AND lease_owner = :owner
                                """)
                        .param("id", id)
                        .param("owner", owner)
                        .update()
                == 1;
    }

    /**
     * The message can never succeed (permanent failure, or attempts used up). It stays in the table
     * until an operator retries or deletes it, and holds back later messages of its ordering key
     * meanwhile. Guarded by the lease, like {@link #markDone}.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markDead(long id, String owner, String error) {
        return jdbcClient
                        .sql(
                                """
                                UPDATE outbox_message
                                   SET status = 'DEAD', updated_at = now(),
                                       lease_owner = NULL, lease_until = NULL, last_error = :error
                                 WHERE id = :id AND status = 'PROCESSING' AND lease_owner = :owner
                                """)
                        .param("id", id)
                        .param("owner", owner)
                        .param("error", error)
                        .update()
                == 1;
    }

    /**
     * The handler failed but may succeed later: back to PENDING, due again after {@code delay}. The
     * attempt the claim counted stays counted. Guarded by the lease, like {@link #markDone}.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markRetry(long id, String owner, Duration delay, String error) {
        return jdbcClient
                        .sql(
                                """
                                UPDATE outbox_message
                                   SET status = 'PENDING',
                                       next_attempt_at = now() + make_interval(secs => :delaySeconds),
                                       updated_at = now(), lease_owner = NULL, lease_until = NULL,
                                       last_error = :error
                                 WHERE id = :id AND status = 'PROCESSING' AND lease_owner = :owner
                                """)
                        .param("id", id)
                        .param("owner", owner)
                        .param("delaySeconds", seconds(delay))
                        .param("error", error)
                        .update()
                == 1;
    }

    /**
     * Graceful shutdown: hands every message {@code owner} still holds back to PENDING, due at
     * once, and gives back the attempt its claim counted (it was never tried). The other poller
     * picks them up without waiting for the lease to expire.
     *
     * @return how many messages were released
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int release(String owner) {
        return jdbcClient
                .sql(
                        """
                        UPDATE outbox_message
                           SET status = 'PENDING', next_attempt_at = now(),
                               attempts = greatest(attempts - 1, 0), updated_at = now(),
                               lease_owner = NULL, lease_until = NULL
                         WHERE status = 'PROCESSING' AND lease_owner = :owner
                        """)
                .param("owner", owner)
                .update();
    }

    /**
     * Housekeeping: a PROCESSING message whose lease expired after its last allowed claim never
     * finished (the handler hung past the lease, or the node died while running it, every time). It
     * goes DEAD instead of being claimed again forever.
     *
     * @return the ids sent to DEAD
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Long> deadExhausted(int maxAttempts) {
        return jdbcClient
                .sql(
                        """
                        UPDATE outbox_message
                           SET status = 'DEAD', updated_at = now(),
                               lease_owner = NULL, lease_until = NULL,
                               last_error = 'Attempts exhausted: lease expired on claim '
                                            || attempts || '; last error: '
                                            || coalesce(last_error, 'none')
                         WHERE status = 'PROCESSING' AND lease_until < now()
                           AND attempts >= :maxAttempts
                        RETURNING id
                        """)
                .param("maxAttempts", maxAttempts)
                .query(Long.class)
                .list();
    }

    /**
     * Housekeeping: deletes up to {@code limit} DONE messages finished at least {@code retention}
     * ago, oldest first, so one run never issues a huge DELETE. DEAD messages are never purged; an
     * operator retries or deletes them.
     *
     * @return how many were deleted
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int purgeDone(Duration retention, int limit) {
        return jdbcClient
                .sql(
                        """
                        DELETE FROM outbox_message
                         WHERE id IN (
                               SELECT id FROM outbox_message
                                WHERE status = 'DONE'
                                  AND done_at <= now() - make_interval(secs => :retentionSeconds)
                                ORDER BY id
                                LIMIT :limit)
                        """)
                .param("retentionSeconds", seconds(retention))
                .param("limit", limit)
                .update();
    }

    /** Per handler with any unfinished message: the counts behind the outbox metrics. */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public List<OutboxBacklog> backlog() {
        return jdbcClient
                .sql(
                        """
                        SELECT o.handler,
                               count(*) FILTER (WHERE o.status = 'PENDING'
                                                  AND o.next_attempt_at <= now()) AS due,
                               count(*) FILTER (WHERE o.status = 'PENDING'
                                                  AND o.next_attempt_at > now()) AS waiting,
                               count(*) FILTER (WHERE o.status = 'PROCESSING') AS processing,
                               count(*) FILTER (WHERE o.status = 'DEAD') AS dead,
                               count(*) FILTER (WHERE o.status = 'DEAD'
                                   AND o.ordering_key IS NOT NULL
                                   AND NOT EXISTS (SELECT 1 FROM outbox_message e
                                                    WHERE e.ordering_key = o.ordering_key
                                                      AND e.id < o.id AND e.status = 'DEAD')
                                   AND EXISTS (SELECT 1 FROM outbox_message p
                                                WHERE p.ordering_key = o.ordering_key
                                                  AND p.id > o.id AND p.status = 'PENDING'))
                                   AS blocked_groups,
                               coalesce(extract(epoch FROM now() - min(o.created_at)
                                   FILTER (WHERE o.status = 'PENDING'
                                             AND o.next_attempt_at <= now())), 0)::float8
                                   AS oldest_due_age_seconds
                          FROM outbox_message o
                         WHERE o.status IN ('PENDING', 'PROCESSING', 'DEAD')
                         GROUP BY o.handler
                         ORDER BY o.handler
                        """)
                .query(OutboxBacklog.class)
                .list();
    }

    private static double seconds(Duration duration) {
        return duration.toMillis() / 1000.0;
    }
}
