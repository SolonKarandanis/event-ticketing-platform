package com.etp.ticketservice.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.etp.ticketservice.common.PostgresTestContainer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

// Real-Postgres tests of the outbox SQL. NOT_SUPPORTED switches off the slice's usual
// rollback-only test transaction: every OutboxStore method commits on its own, and the
// concurrency/lease tests need those commits to be visible to the other "worker" (a second
// owner string). Rows are wiped before each test instead.
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(OutboxStore.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OutboxStoreTest extends PostgresTestContainer {

    private static final String HANDLER = "test.handler";
    private static final Duration LEASE = Duration.ofSeconds(30);

    @Autowired private OutboxStore store;
    @Autowired private JdbcClient jdbcClient;
    @Autowired private PlatformTransactionManager transactionManager;

    @BeforeEach
    void wipe() {
        new TransactionTemplate(transactionManager)
                .executeWithoutResult(
                        status -> jdbcClient.sql("DELETE FROM outbox_message").update());
    }

    @Test
    void claimDue_returnsEnqueuedMessage_withFirstAttemptCounted() {
        long id = enqueue("ticket.purchased", "ticket-1", "{\"a\":1}");

        List<OutboxMessage> claimed = store.claimDue("worker-a", LEASE, 10, List.of(HANDLER));

        assertThat(claimed).hasSize(1);
        OutboxMessage message = claimed.getFirst();
        assertThat(message.id()).isEqualTo(id);
        assertThat(message.handler()).isEqualTo(HANDLER);
        assertThat(message.messageType()).isEqualTo("ticket.purchased");
        assertThat(message.orderingKey()).isEqualTo("ticket-1");
        assertThat(message.payload()).isEqualTo("{\"a\":1}");
        assertThat(message.attempts()).isEqualTo(1);
    }

    @Test
    void claimDue_concurrentWorkers_neverClaimTheSameMessage() throws Exception {
        int messages = 60;
        for (int i = 0; i < messages; i++) {
            enqueue("ticket.purchased", "ticket-" + i, "{}");
        }

        Callable<List<Long>> worker =
                () -> {
                    String owner = "worker-" + Thread.currentThread().threadId();
                    List<Long> ids = new ArrayList<>();
                    List<OutboxMessage> batch;
                    while (!(batch = store.claimDue(owner, LEASE, 3, List.of(HANDLER))).isEmpty()) {
                        batch.forEach(m -> ids.add(m.id()));
                    }
                    return ids;
                };
        List<Long> all = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            for (Future<List<Long>> result :
                    pool.invokeAll(List.of(worker, worker, worker, worker))) {
                all.addAll(result.get());
            }
        }

        assertThat(all).hasSize(messages).doesNotHaveDuplicates();
    }

    @Test
    void claimDue_holdsBackLaterMessageOfSameKey_untilEarlierOneIsDone() {
        long purchase = enqueue("ticket.purchased", "ticket-1", "{}");
        long cancel = enqueue("ticket.cancelled", "ticket-1", "{}");
        long otherTicket = enqueue("ticket.purchased", "ticket-2", "{}");

        assertThat(claimIds("worker-a")).containsExactly(purchase, otherTicket);
        assertThat(claimIds("worker-b")).isEmpty();

        assertThat(store.markDone(purchase, "worker-a")).isTrue();

        assertThat(claimIds("worker-b")).containsExactly(cancel);
    }

    @Test
    void claimDue_deadMessageBlocksLaterMessagesOfItsKey_only() {
        long purchase = enqueue("ticket.purchased", "ticket-1", "{}");
        enqueue("ticket.cancelled", "ticket-1", "{}");
        claimIds("worker-a");

        assertThat(store.markDead(purchase, "worker-a", "rejected")).isTrue();
        long otherTicket = enqueue("ticket.purchased", "ticket-2", "{}");

        assertThat(claimIds("worker-b")).containsExactly(otherTicket);
    }

    @Test
    void markRetry_makesMessageClaimableAgainOnlyOnceItsDelayHasPassed() {
        long later = enqueue("ticket.purchased", "ticket-1", "{}");
        long now = enqueue("ticket.purchased", "ticket-2", "{}");
        claimIds("worker-a");

        assertThat(store.markRetry(later, "worker-a", Duration.ofHours(1), "broker down")).isTrue();
        assertThat(store.markRetry(now, "worker-a", Duration.ZERO, "broker down")).isTrue();

        List<OutboxMessage> reclaimed = store.claimDue("worker-b", LEASE, 10, List.of(HANDLER));
        assertThat(reclaimed).extracting(OutboxMessage::id).containsExactly(now);
        assertThat(reclaimed.getFirst().attempts()).isEqualTo(2);
    }

    @Test
    void claimDue_reclaimsMessageWhoseLeaseExpired_andOldOwnerCanNoLongerFinishIt() {
        long id = enqueue("ticket.purchased", "ticket-1", "{}");
        store.claimDue("worker-a", Duration.ZERO, 10, List.of(HANDLER));

        List<OutboxMessage> reclaimed = store.claimDue("worker-b", LEASE, 10, List.of(HANDLER));

        assertThat(reclaimed).extracting(OutboxMessage::id).containsExactly(id);
        assertThat(reclaimed.getFirst().attempts()).isEqualTo(2);
        assertThat(store.markDone(id, "worker-a")).isFalse();
        assertThat(store.markDone(id, "worker-b")).isTrue();
    }

    @Test
    void claimDue_leavesMessageAlone_whileItsLeaseIsValid() {
        enqueue("ticket.purchased", "ticket-1", "{}");
        claimIds("worker-a");

        assertThat(claimIds("worker-b")).isEmpty();
    }

    @Test
    void release_handsOwnersMessagesBackAtOnce_withoutChargingTheAttempt() {
        long mine = enqueue("ticket.purchased", "ticket-1", "{}");
        store.claimDue("worker-a", Duration.ofHours(1), 10, List.of(HANDLER));
        long theirs = enqueue("ticket.purchased", "ticket-2", "{}");
        store.claimDue("worker-c", Duration.ofHours(1), 10, List.of(HANDLER));

        assertThat(store.release("worker-a")).isEqualTo(1);

        List<OutboxMessage> reclaimed = store.claimDue("worker-b", LEASE, 10, List.of(HANDLER));
        assertThat(reclaimed).extracting(OutboxMessage::id).containsExactly(mine);
        assertThat(reclaimed.getFirst().attempts()).isEqualTo(1);
        assertThat(store.markDone(theirs, "worker-c")).isTrue();
    }

    @Test
    void deadExhausted_buriesExpiredClaimsThatUsedTheirLastAttempt_only() {
        long exhausted = enqueue("ticket.purchased", "ticket-1", "{}");
        for (int i = 0; i < 3; i++) {
            store.claimDue("worker-a", Duration.ZERO, 10, List.of(HANDLER));
        }
        long stillHasAttempts = enqueue("ticket.purchased", "ticket-2", "{}");
        store.claimDue("worker-a", Duration.ZERO, 10, List.of(HANDLER));

        assertThat(store.deadExhausted(3)).containsExactly(exhausted);

        assertThat(claimIds("worker-b")).containsExactly(stillHasAttempts);
    }

    @Test
    void purgeDone_deletesFinishedMessagesPastRetention_andKeepsDeadOnes() {
        long done = enqueue("ticket.purchased", "ticket-1", "{}");
        long dead = enqueue("ticket.purchased", "ticket-2", "{}");
        claimIds("worker-a");
        store.markDone(done, "worker-a");
        store.markDead(dead, "worker-a", "rejected");
        enqueue("ticket.cancelled", "ticket-2", "{}");

        assertThat(store.purgeDone(Duration.ofHours(1), 100)).isZero();
        assertThat(store.purgeDone(Duration.ZERO, 100)).isEqualTo(1);
        assertThat(store.purgeDone(Duration.ZERO, 100)).isZero();

        assertThat(claimIds("worker-b"))
                .as("the DEAD purchase still holds back its cancel")
                .isEmpty();
    }

    @Test
    void backlog_countsEachHandlersMessagesByState_andBlockedTickets() {
        long waiting = enqueue("ticket.purchased", "ticket-waiting", "{}");
        enqueue("ticket.purchased", "ticket-processing", "{}");
        long dead = enqueue("ticket.purchased", "ticket-dead", "{}");
        claimIds("worker-a");
        store.markRetry(waiting, "worker-a", Duration.ofHours(1), "broker down");
        store.markDead(dead, "worker-a", "rejected");
        enqueue("ticket.purchased", "ticket-due", "{}");
        enqueue("ticket.cancelled", "ticket-dead", "{}");

        assertThat(store.backlog())
                .singleElement()
                .satisfies(backlog -> {
                    assertThat(backlog.handler()).isEqualTo(HANDLER);
                    assertThat(backlog.due()).isEqualTo(2);
                    assertThat(backlog.waiting()).isEqualTo(1);
                    assertThat(backlog.processing()).isEqualTo(1);
                    assertThat(backlog.dead()).isEqualTo(1);
                    assertThat(backlog.blockedGroups()).isEqualTo(1);
                    assertThat(backlog.oldestDueAgeSeconds()).isBetween(0.0, 60.0);
                });
    }

    private List<Long> claimIds(String owner) {
        return store.claimDue(owner, LEASE, 10, List.of(HANDLER)).stream()
                .map(OutboxMessage::id)
                .toList();
    }

    private long enqueue(String messageType, String orderingKey, String payload) {
        return new TransactionTemplate(transactionManager)
                .execute(status ->
                        store.enqueue(HANDLER, messageType, orderingKey, orderingKey, payload));
    }
}
