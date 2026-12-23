package com.etp.ticketservice.outbox;

/**
 * A claimed outbox message, as a handler sees it. {@code attempts} already counts the claim that
 * produced this value.
 */
public record OutboxMessage(
        long id,
        String handler,
        String messageType,
        String payload,
        String correlation,
        String orderingKey,
        int attempts) {}
