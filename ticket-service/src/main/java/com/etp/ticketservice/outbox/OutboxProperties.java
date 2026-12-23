package com.etp.ticketservice.outbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code app.outbox.*}. See docs/adr/0001-transactional-outbox-for-ticket-events.md.
 *
 * @param dispatcher whether this node delivers outbox messages; nodes with it off still write them
 *     (they are part of the business transaction) but never claim any
 * @param pollInterval pause between polls when the last one found less than a full batch
 * @param batchSize most messages claimed per poll
 * @param lease how long a claim is held before another node may take it over; a held lease also
 *     holds back the ticket's later events, so keep it short
 * @param maxAttempts deliveries tried before a message goes DEAD
 * @param backoffBase delay after the first failed attempt; doubles per attempt
 * @param backoffMax cap on that delay
 * @param retention how long DONE messages are kept before they are purged
 * @param purgeBatchSize most DONE messages deleted per housekeeping run
 * @param housekeepingInterval how often expired claims are buried, DONE messages purged and the
 *     backlog metrics refreshed
 */
@ConfigurationProperties(prefix = "app.outbox")
public record OutboxProperties(
        @DefaultValue Dispatcher dispatcher,
        @DefaultValue("1s") Duration pollInterval,
        @DefaultValue("50") int batchSize,
        @DefaultValue("60s") Duration lease,
        @DefaultValue("10") int maxAttempts,
        @DefaultValue("5s") Duration backoffBase,
        @DefaultValue("1h") Duration backoffMax,
        @DefaultValue("72h") Duration retention,
        @DefaultValue("500") int purgeBatchSize,
        @DefaultValue("30s") Duration housekeepingInterval) {

    public record Dispatcher(@DefaultValue("true") boolean enabled) {}
}
