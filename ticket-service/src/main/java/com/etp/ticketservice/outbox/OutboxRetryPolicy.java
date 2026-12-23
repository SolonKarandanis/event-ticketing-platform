package com.etp.ticketservice.outbox;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Exponential backoff with ±20 % jitter: attempt n waits {@code base · 2^(n-1)}, capped at {@code
 * max}. The jitter keeps messages that failed together (everything queued during a broker outage)
 * from all retrying at the same instant.
 */
public class OutboxRetryPolicy {

    private static final double JITTER = 0.2;
    // 2^30 times any sensible base is already far past any sensible cap; stopping there keeps
    // the shift from overflowing before the cap applies.
    private static final int MAX_EXPONENT = 30;

    private final int maxAttempts;
    private final long baseMillis;
    private final long maxMillis;

    public OutboxRetryPolicy(int maxAttempts, Duration base, Duration max) {
        this.maxAttempts = Math.max(1, maxAttempts);
        this.baseMillis = Math.max(1, base.toMillis());
        this.maxMillis = Math.max(this.baseMillis, max.toMillis());
    }

    /**
     * @param attempts attempts made so far, including the one that just failed (the claim counts
     *     them)
     */
    public Duration delay(int attempts) {
        return delay(attempts, ThreadLocalRandom.current().nextDouble());
    }

    /** As {@link #delay(int)}, with the random draw in [0, 1] supplied, for tests. */
    Duration delay(int attempts, double random) {
        int exponent = Math.min(Math.max(attempts, 1) - 1, MAX_EXPONENT);
        long raw = Math.min(maxMillis, baseMillis * (1L << exponent));
        double factor = 1.0 - JITTER + 2 * JITTER * random;
        return Duration.ofMillis(Math.max(1L, Math.round(raw * factor)));
    }

    /**
     * {@code >=}, not {@code >}: attempts are counted at claim time, so after the last allowed
     * attempt the counter already equals the maximum.
     */
    public boolean isExhausted(int attempts) {
        return attempts >= maxAttempts;
    }
}
