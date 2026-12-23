package com.etp.ticketservice.messaging;

import com.etp.ticketservice.outbox.OutboxStore;
import com.etp.ticketservice.tickets.Ticket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.stereotype.Service;

/**
 * Records ticket events in the transactional outbox, in the caller's transaction (it refuses to run
 * without one): the event commits or rolls back with the ticket change, and the outbox delivers it
 * to RabbitMQ afterwards (see ADR 0001). A ticket's events share an ordering key, so its cancel
 * never goes out before its purchase.
 */
@Service
@RequiredArgsConstructor
public class TicketEventPublisher {

    /** The outbox handler that delivers these events, {@link RabbitTicketEventsHandler}. */
    public static final String HANDLER = "rabbitmq.ticket-events";

    static final String TICKET_PURCHASED = "ticket.purchased";
    static final String TICKET_CANCELLED = "ticket.cancelled";

    private final OutboxStore outboxStore;
    // The same converter RabbitTemplate used when these events were sent directly, so the
    // JSON analytics-service receives is byte-for-byte what it received before the outbox.
    private final MessageConverter jsonMessageConverter;

    public void publishTicketPurchased(Ticket ticket) {
        enqueue(
                TICKET_PURCHASED,
                ticket,
                new TicketPurchasedEvent(
                        ticket.getDomainId(),
                        ticket.getTicketType().getDomainId(),
                        ticket.getTicketType().getEvent().getDomainId(),
                        ticket.getTicketType().getEvent().getOrganizer().getDomainId(),
                        ticket.getPurchaser().getDomainId(),
                        orderDomainId(ticket),
                        ticket.getTicketType().getPriceMinorUnits(),
                        ticket.getTicketType().getCurrency(),
                        ticket.getCreatedAt()));
    }

    public void publishTicketCancelled(Ticket ticket) {
        enqueue(
                TICKET_CANCELLED,
                ticket,
                new TicketCancelledEvent(
                        ticket.getDomainId(),
                        ticket.getTicketType().getDomainId(),
                        ticket.getTicketType().getEvent().getDomainId(),
                        ticket.getTicketType().getEvent().getOrganizer().getDomainId(),
                        ticket.getPurchaser().getDomainId(),
                        orderDomainId(ticket),
                        ticket.getCancelledAt(),
                        ticket.getCancelReason()));
    }

    private void enqueue(String messageType, Ticket ticket, Object event) {
        String payload =
                new String(
                        jsonMessageConverter.toMessage(event, new MessageProperties()).getBody(),
                        StandardCharsets.UTF_8);
        String ticketId = ticket.getDomainId().toString();
        outboxStore.enqueue(HANDLER, messageType, ticketId, ticketId, payload);
    }

    private UUID orderDomainId(Ticket ticket) {
        return null != ticket.getOrderItem()
                ? ticket.getOrderItem().getTicketOrder().getDomainId()
                : null;
    }
}
