package com.etp.ticketservice.outbox;

/**
 * Delivers one kind of outbox message to its destination.
 *
 * <ul>
 *   <li>Called with no transaction. Must not hold a database connection while it talks to an
 *       external system.
 *   <li>Returning normally means delivered: the message becomes DONE.
 *   <li>{@link OutboxPermanentException} means retrying cannot help: the message becomes DEAD at
 *       once.
 *   <li>Any other exception is transient: retried with backoff until attempts run out.
 *   <li>Delivery is at-least-once: a crash after delivery but before DONE delivers again. The
 *       receiver must tolerate duplicates.
 * </ul>
 */
public interface OutboxHandler {

    /** The value of {@code outbox_message.handler} this handler takes. */
    String key();

    void handle(OutboxMessage message) throws Exception;
}
