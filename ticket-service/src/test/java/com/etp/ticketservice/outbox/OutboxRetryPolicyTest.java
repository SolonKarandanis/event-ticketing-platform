package com.etp.ticketservice.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class OutboxRetryPolicyTest {

    // base 5 s, cap 1 h, 10 attempts
    private final OutboxRetryPolicy policy =
            new OutboxRetryPolicy(10, Duration.ofSeconds(5), Duration.ofHours(1));

    @ParameterizedTest(name = "attempt {0} -> {1} s")
    @CsvSource({"1, 5", "2, 10", "3, 20", "5, 80", "8, 640", "10, 2560", "11, 3600", "64, 3600"})
    void delay_doublesPerAttempt_upToTheCap_withoutJitterAtMidpoint(int attempts, long seconds) {
        assertThat(policy.delay(attempts, 0.5)).isEqualTo(Duration.ofSeconds(seconds));
    }

    @Test
    void delay_jittersByTwentyPercentEitherWay() {
        assertThat(policy.delay(3, 0.0)).isEqualTo(Duration.ofSeconds(16));
        assertThat(policy.delay(3, 1.0)).isEqualTo(Duration.ofSeconds(24));
    }

    @Test
    void isExhausted_onceTheLastAllowedAttemptHasBeenClaimed() {
        assertThat(policy.isExhausted(9)).isFalse();
        assertThat(policy.isExhausted(10)).isTrue();
    }
}
