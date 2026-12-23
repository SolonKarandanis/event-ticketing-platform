package com.etp.ticketservice.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.etp.ticketservice.common.PostgresTestContainer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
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

// The dispatcher against the real store and database. The handler is the one fake: it stands
// in for the broker, the external system at the edge of the outbox.
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(OutboxStore.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OutboxDispatcherTest extends PostgresTestContainer {

    private static final String HANDLER = "test.handler";

    @Autowired private OutboxStore store;
    @Autowired private JdbcClient jdbcClient;
    @Autowired private PlatformTransactionManager transactionManager;

    private final FakeHandler handler = new FakeHandler();

    @BeforeEach
    void wipe() {
        new TransactionTemplate(transactionManager)
                .executeWithoutResult(
                        status -> jdbcClient.sql("DELETE FROM outbox_message").update());
    }

    @Test
    void dispatchOnce_handsDueMessagesToTheirHandler_andFinishesThem() {
        long first = enqueue("ticket.purchased", "ticket-1");
        long second = enqueue("ticket.purchased", "ticket-2");

        assertThat(dispatcher().dispatchOnce()).isEqualTo(2);

        assertThat(handler.handledIds()).containsExactly(first, second);
        assertThat(store.backlog()).isEmpty();
    }

    @Test
    void dispatchOnce_transientFailure_retriesLaterWithBackoff() {
        enqueue("ticket.purchased", "ticket-1");
        handler.failEvery(() -> new IllegalStateException("broker down"));

        dispatcher().dispatchOnce();

        assertThat(store.backlog())
                .singleElement()
                .satisfies(b -> {
                    assertThat(b.waiting()).isEqualTo(1);
                    assertThat(b.dead()).isZero();
                });
        assertThat(dispatcher().dispatchOnce()).as("not due again yet").isZero();
    }

    @Test
    void dispatchOnce_permanentFailure_givesUpAtOnce() {
        enqueue("ticket.purchased", "ticket-1");
        handler.failEvery(() -> new OutboxPermanentException("unreadable payload"));

        dispatcher().dispatchOnce();

        assertThat(store.backlog()).singleElement().extracting(OutboxBacklog::dead).isEqualTo(1L);
    }

    @Test
    void dispatchOnce_transientFailureOnLastAttempt_givesUp() {
        enqueue("ticket.purchased", "ticket-1");
        handler.failEvery(() -> new IllegalStateException("broker down"));

        dispatcher(new OutboxRetryPolicy(1, Duration.ofMinutes(1), Duration.ofHours(1)))
                .dispatchOnce();

        assertThat(store.backlog()).singleElement().extracting(OutboxBacklog::dead).isEqualTo(1L);
    }

    @Test
    void dispatchOnce_deliversATicketsEventsInOrder_oneDispatchAtATime() {
        long purchase = enqueue("ticket.purchased", "ticket-1");
        long cancel = enqueue("ticket.cancelled", "ticket-1");

        dispatcher().dispatchOnce();
        assertThat(handler.handledIds()).containsExactly(purchase);

        dispatcher().dispatchOnce();
        assertThat(handler.handledIds()).containsExactly(purchase, cancel);
    }

    @Test
    void dispatchOnce_whenSwitchedOff_neverClaims() {
        enqueue("ticket.purchased", "ticket-1");

        OutboxDispatcher off =
                new OutboxDispatcher(
                        store,
                        List.of(handler),
                        new OutboxRetryPolicy(3, Duration.ofMinutes(1), Duration.ofHours(1)),
                        new OutboxDispatcher.Settings(false, 10, Duration.ofSeconds(30)),
                        "test-node/1");

        assertThat(off.dispatchOnce()).isZero();
        assertThat(handler.handledIds()).isEmpty();
        assertThat(store.backlog()).singleElement().extracting(OutboxBacklog::due).isEqualTo(1L);
    }

    @Test
    void stop_midBatch_finishesCurrentMessage_handsTheRestBack_andClaimsNoMore() {
        long first = enqueue("ticket.purchased", "ticket-1");
        long second = enqueue("ticket.purchased", "ticket-2");
        long third = enqueue("ticket.purchased", "ticket-3");
        OutboxDispatcher dispatcher = dispatcher();
        // SIGTERM arrives while the first message is being delivered.
        handler.onHandle(dispatcher::requestStop);

        dispatcher.dispatchOnce();
        dispatcher.stop();

        assertThat(handler.handledIds()).containsExactly(first);
        List<OutboxMessage> reclaimed =
                store.claimDue("other-node/1", Duration.ofSeconds(30), 10, List.of(HANDLER));
        assertThat(reclaimed).extracting(OutboxMessage::id).containsExactly(second, third);
        assertThat(reclaimed).extracting(OutboxMessage::attempts).containsOnly(1);
        assertThat(dispatcher.dispatchOnce()).isZero();
    }

    private OutboxDispatcher dispatcher() {
        return dispatcher(new OutboxRetryPolicy(3, Duration.ofMinutes(1), Duration.ofHours(1)));
    }

    private OutboxDispatcher dispatcher(OutboxRetryPolicy retryPolicy) {
        return new OutboxDispatcher(
                store,
                List.of(handler),
                retryPolicy,
                new OutboxDispatcher.Settings(true, 10, Duration.ofSeconds(30)),
                "test-node/1");
    }

    private long enqueue(String messageType, String ticket) {
        return new TransactionTemplate(transactionManager)
                .execute(status -> store.enqueue(HANDLER, messageType, ticket, ticket, "{}"));
    }

    /** Records what it was given; fails a message when told to. */
    static final class FakeHandler implements OutboxHandler {

        private final List<OutboxMessage> handled = new CopyOnWriteArrayList<>();
        private volatile Callable<Exception> failure;
        private volatile Runnable onHandle;

        void onHandle(Runnable onHandle) {
            this.onHandle = onHandle;
        }

        void failEvery(Callable<Exception> failure) {
            this.failure = failure;
        }

        @Override
        public String key() {
            return HANDLER;
        }

        @Override
        public void handle(OutboxMessage message) throws Exception {
            handled.add(message);
            if (onHandle != null) {
                onHandle.run();
            }
            if (failure != null) {
                throw failure.call();
            }
        }

        List<Long> handledIds() {
            return handled.stream().map(OutboxMessage::id).toList();
        }
    }
}
