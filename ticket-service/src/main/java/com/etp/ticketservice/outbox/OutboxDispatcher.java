package com.etp.ticketservice.outbox;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;

/**
 * One poller: claims a batch of due messages and hands each to its handler, recording the outcome.
 * Runs no transaction of its own; every store call commits on its own, so no connection is held
 * while a handler works.
 */
@Slf4j
public class OutboxDispatcher {

    /**
     * @param enabled false on nodes that only write outbox rows and never deliver them
     * @param batchSize most messages claimed per poll
     * @param lease how long a claim is held before another poller may take it over
     */
    public record Settings(boolean enabled, int batchSize, Duration lease) {}

    private static final int MAX_ERROR_LENGTH = 4000;

    private final OutboxStore store;
    private final Map<String, OutboxHandler> handlers;
    private final OutboxRetryPolicy retryPolicy;
    private final Settings settings;
    private final String owner;
    // Held for the whole of a poll, so stop() waits for the in-flight message to finish.
    private final ReentrantLock polling = new ReentrantLock();
    private volatile boolean stopping;

    public OutboxDispatcher(
            OutboxStore store,
            List<OutboxHandler> handlers,
            OutboxRetryPolicy retryPolicy,
            Settings settings,
            String owner) {
        this.store = store;
        this.handlers =
                handlers.stream()
                        .collect(Collectors.toMap(OutboxHandler::key, Function.identity()));
        this.retryPolicy = retryPolicy;
        this.settings = settings;
        this.owner = owner;
    }

    /**
     * Claims one batch and processes it.
     *
     * @return how many messages were claimed
     */
    public int dispatchOnce() {
        if (!settings.enabled() || stopping) {
            return 0;
        }
        polling.lock();
        try {
            if (stopping) {
                return 0;
            }
            List<OutboxMessage> batch =
                    store.claimDue(
                            owner, settings.lease(), settings.batchSize(), handlers.keySet());
            for (OutboxMessage message : batch) {
                if (stopping) {
                    break; // the rest stay claimed by us; stop() hands them back
                }
                process(message);
            }
            return batch.size();
        } finally {
            polling.unlock();
        }
    }

    /** Asks the poller to stop after the message it is delivering now. Returns at once. */
    public void requestStop() {
        stopping = true;
    }

    /**
     * Graceful shutdown: stops claiming, waits for the message in flight to finish, then hands
     * every message this poller still holds back to PENDING, so another poller delivers them
     * without waiting for the lease to expire.
     */
    public void stop() {
        requestStop();
        polling.lock();
        try {
            int released = store.release(owner);
            if (released > 0) {
                log.info("outbox.released|owner={}|count={}", owner, released);
            }
        } finally {
            polling.unlock();
        }
    }

    private void process(OutboxMessage message) {
        try {
            handlers.get(message.handler()).handle(message);
            record(store.markDone(message.id(), owner), message, "done");
        } catch (OutboxPermanentException e) {
            log.error(
                    "outbox.dead|id={}|handler={}|correlation={}|permanent failure",
                    message.id(),
                    message.handler(),
                    message.correlation(),
                    e);
            record(store.markDead(message.id(), owner, describe(e)), message, "dead");
        } catch (Exception e) {
            if (retryPolicy.isExhausted(message.attempts())) {
                log.error(
                        "outbox.dead|id={}|handler={}|correlation={}|attempts exhausted ({})",
                        message.id(),
                        message.handler(),
                        message.correlation(),
                        message.attempts(),
                        e);
                record(
                        store.markDead(
                                message.id(),
                                owner,
                                "Attempts exhausted (" + message.attempts() + "): " + describe(e)),
                        message,
                        "dead");
            } else {
                Duration delay = retryPolicy.delay(message.attempts());
                log.warn(
                        "outbox.retry|id={}|handler={}|attempt={}|delay={}|error={}",
                        message.id(),
                        message.handler(),
                        message.attempts(),
                        delay,
                        describe(e));
                record(store.markRetry(message.id(), owner, delay, describe(e)), message, "retry");
            }
        }
    }

    /** A {@code false} from the store means another poller took the message over. */
    private static void record(boolean recorded, OutboxMessage message, String outcome) {
        if (!recorded) {
            log.warn(
                    "outbox.lease.lost|id={}|handler={}|outcome={}",
                    message.id(),
                    message.handler(),
                    outcome);
        }
    }

    private static String describe(Exception e) {
        String text = e.getClass().getName() + ": " + e.getMessage();
        return text.length() > MAX_ERROR_LENGTH ? text.substring(0, MAX_ERROR_LENGTH) : text;
    }
}
