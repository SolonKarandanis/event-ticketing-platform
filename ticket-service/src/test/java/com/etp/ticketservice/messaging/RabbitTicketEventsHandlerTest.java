package com.etp.ticketservice.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.etp.ticketservice.config.RabbitMqConfig;
import com.etp.ticketservice.outbox.OutboxMessage;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.rabbitmq.RabbitMQContainer;

// The handler against a real broker, wired with the app's own RabbitMQ configuration
// (RabbitMqConfig plus the publisher-confirm settings in application.properties): what matters
// here is that "returned normally" really means "the broker has it".
@SpringBootTest(classes = {RabbitMqConfig.class, RabbitTicketEventsHandler.class})
@ImportAutoConfiguration(RabbitAutoConfiguration.class)
class RabbitTicketEventsHandlerTest {

    @ServiceConnection
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4-management");

    static {
        RABBIT.start();
    }

    private static final String QUEUE = "test.ticket-events";
    private static final String FULL_QUEUE = "test.full";

    @Autowired private RabbitTicketEventsHandler handler;
    @Autowired private RabbitAdmin rabbitAdmin;
    @Autowired private RabbitTemplate rabbitTemplate;

    @BeforeEach
    void declareQueues() {
        TopicExchange exchange = new TopicExchange(RabbitMqConfig.EVENTS_EXCHANGE);
        rabbitAdmin.declareExchange(exchange);
        Queue queue = new Queue(QUEUE, true);
        rabbitAdmin.declareQueue(queue);
        rabbitAdmin.purgeQueue(QUEUE, false);
        rabbitAdmin.declareBinding(
                BindingBuilder.bind(queue).to(exchange).with("ticket.purchased"));
        // A queue that refuses every publish: the broker nacks the message.
        Queue full =
                new Queue(
                        FULL_QUEUE,
                        true,
                        false,
                        false,
                        Map.of("x-max-length", 0, "x-overflow", "reject-publish"));
        rabbitAdmin.declareQueue(full);
        Binding toFull = BindingBuilder.bind(full).to(exchange).with("ticket.rejected");
        rabbitAdmin.declareBinding(toFull);
    }

    @Test
    void handle_publishesThePayloadUnderItsTypeAsRoutingKey_andReturnsOnceConfirmed()
            throws Exception {
        String payload = "{\"ticketId\":\"11111111-1111-1111-1111-111111111111\"}";

        handler.handle(message(7, "ticket.purchased", payload));

        Message received = rabbitTemplate.receive(QUEUE, 5_000);
        assertThat(received).isNotNull();
        assertThat(new String(received.getBody(), StandardCharsets.UTF_8)).isEqualTo(payload);
        assertThat(received.getMessageProperties().getContentType()).isEqualTo("application/json");
        assertThat(received.getMessageProperties().getReceivedRoutingKey())
                .isEqualTo("ticket.purchased");
        assertThat(received.getMessageProperties().getMessageId()).isEqualTo("outbox-7");
    }

    @Test
    void handle_failsWhenNoQueueTakesTheMessage() {
        assertThatThrownBy(() -> handler.handle(message(8, "ticket.nobody-listens", "{}")))
                .hasMessageContaining("unroutable");
    }

    @Test
    void handle_failsWhenTheBrokerRefusesTheMessage() {
        assertThatThrownBy(() -> handler.handle(message(9, "ticket.rejected", "{}")))
                .hasMessageContaining("nacked");
    }

    private static OutboxMessage message(long id, String type, String payload) {
        return new OutboxMessage(
                id, TicketEventPublisher.HANDLER, type, payload, "ticket", "ticket", 1);
    }
}
