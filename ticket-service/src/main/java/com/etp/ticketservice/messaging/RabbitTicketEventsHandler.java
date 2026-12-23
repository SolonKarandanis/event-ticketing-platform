package com.etp.ticketservice.messaging;

import com.etp.ticketservice.config.RabbitMqConfig;
import com.etp.ticketservice.outbox.OutboxHandler;
import com.etp.ticketservice.outbox.OutboxMessage;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Delivers ticket events from the outbox to the {@code ticket-platform.events} exchange, with the
 * event type ({@code ticket.purchased}, {@code ticket.cancelled}) as routing key.
 *
 * <p>Returns only once the broker has confirmed the message (publisher confirms). A nack, a message
 * no queue took (returned, because the template publishes {@code mandatory}) or no confirm in time
 * is a failure, and the outbox retries it. Without the confirm, a message lost on the way would be
 * marked delivered, and the ticket's next event released too early.
 *
 * <p>The message id is {@code outbox-<id>}, stable across retries, for consumers that want an
 * idempotency key.
 */
@Component
public class RabbitTicketEventsHandler implements OutboxHandler {

    private final RabbitTemplate rabbitTemplate;
    private final Duration confirmTimeout;

    public RabbitTicketEventsHandler(
            RabbitTemplate rabbitTemplate,
            @Value("${app.outbox.confirm-timeout:10s}") Duration confirmTimeout) {
        this.rabbitTemplate = rabbitTemplate;
        this.confirmTimeout = confirmTimeout;
    }

    @Override
    public String key() {
        return TicketEventPublisher.HANDLER;
    }

    @Override
    public void handle(OutboxMessage message) throws Exception {
        String messageId = "outbox-" + message.id();
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setContentEncoding(StandardCharsets.UTF_8.name());
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        properties.setMessageId(messageId);
        CorrelationData correlation = new CorrelationData(messageId);

        rabbitTemplate.send(
                RabbitMqConfig.EVENTS_EXCHANGE,
                message.messageType(),
                new Message(message.payload().getBytes(StandardCharsets.UTF_8), properties),
                correlation);

        // A return always arrives before its confirm, so it is known once the confirm is.
        CorrelationData.Confirm confirm =
                correlation.getFuture().get(confirmTimeout.toMillis(), TimeUnit.MILLISECONDS);
        if (correlation.getReturned() != null) {
            throw new IllegalStateException(
                    "Message "
                            + messageId
                            + " was unroutable: no queue is bound to "
                            + message.messageType()
                            + " ("
                            + correlation.getReturned().getReplyText()
                            + ")");
        }
        if (!confirm.ack()) {
            throw new IllegalStateException(
                    "Message " + messageId + " was nacked by the broker: " + confirm.reason());
        }
    }
}
