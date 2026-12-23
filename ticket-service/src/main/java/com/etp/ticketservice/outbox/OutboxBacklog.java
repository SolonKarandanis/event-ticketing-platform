package com.etp.ticketservice.outbox;

/**
 * One handler's queue across the whole cluster at one moment.
 *
 * @param due PENDING and due now (includes messages held back by the ordering gate)
 * @param waiting PENDING but waiting out a retry delay
 * @param processing claimed by some poller right now
 * @param dead given up on; waiting for an operator
 * @param blockedGroups ordering keys held back by a DEAD message with PENDING messages behind it,
 *     i.e. tickets whose later events cannot go out
 * @param oldestDueAgeSeconds age of the oldest due message, 0 when none is due
 */
public record OutboxBacklog(
        String handler,
        long due,
        long waiting,
        long processing,
        long dead,
        long blockedGroups,
        double oldestDueAgeSeconds) {}
