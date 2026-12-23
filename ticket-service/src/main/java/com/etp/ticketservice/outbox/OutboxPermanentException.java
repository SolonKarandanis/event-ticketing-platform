package com.etp.ticketservice.outbox;

/** Thrown by a handler when retrying cannot succeed; the message goes straight to DEAD. */
public class OutboxPermanentException extends Exception {

    public OutboxPermanentException(String message) {
        super(message);
    }

    public OutboxPermanentException(String message, Throwable cause) {
        super(message, cause);
    }
}
