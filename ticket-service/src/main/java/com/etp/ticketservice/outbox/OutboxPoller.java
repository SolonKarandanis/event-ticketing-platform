package com.etp.ticketservice.outbox;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs the dispatcher on every node ({@code @Scheduled}, not Quartz: clustered Quartz would run it
 * on one node only, while {@code SKIP LOCKED} already lets all nodes poll side by side), and stops
 * it gracefully on shutdown.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxPoller implements SmartLifecycle {

    private final OutboxDispatcher dispatcher;
    private final OutboxProperties properties;
    private volatile boolean running;

    /** Polls until a poll finds less than a full batch, then waits for the next tick. */
    @Scheduled(fixedDelayString = "${app.outbox.poll-interval:1s}")
    public void poll() {
        if (!running) {
            return;
        }
        try {
            while (running && dispatcher.dispatchOnce() >= properties.batchSize()) {
                // a full batch: there may be more due right now
            }
        } catch (RuntimeException e) {
            // e.g. the database is unreachable; the next tick tries again
            log.error("outbox.poll.failed", e);
        }
    }

    @Override
    public void start() {
        running = true;
    }

    /**
     * Stops claiming, lets the message in flight finish and hands every claimed message back
     * (SIGTERM, VM reboot, pod eviction), so the other node picks them up at once instead of after
     * the lease. Runs before the database and RabbitMQ connections are closed.
     */
    @Override
    public void stop() {
        running = false;
        dispatcher.stop();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
