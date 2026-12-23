package com.etp.ticketservice.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.etp.ticketservice.common.PostgresTestContainer;
import com.etp.ticketservice.events.Event;
import com.etp.ticketservice.orders.TicketOrder;
import com.etp.ticketservice.orders.TicketOrderItem;
import com.etp.ticketservice.outbox.OutboxMessage;
import com.etp.ticketservice.outbox.OutboxStore;
import com.etp.ticketservice.tickets.Ticket;
import com.etp.ticketservice.tickets.TicketCancelReasonEnum;
import com.etp.ticketservice.tickettypes.TicketType;
import com.etp.ticketservice.user.User;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

// Publishing a ticket event now means writing it to the outbox in the caller's transaction.
// The ticket graph is built in memory: the publisher only reads it, and committed fixture rows
// would leak into the other tests sharing this database. The payload assertions pin the JSON
// analytics-service reads, with literal values, so a change to that contract shows up here.
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({OutboxStore.class, TicketEventPublisher.class, TicketEventPublisherTest.Converter.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TicketEventPublisherTest extends PostgresTestContainer {

    private static final UUID TICKET = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ORDER = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @TestConfiguration
    static class Converter {
        @Bean
        JacksonJsonMessageConverter jsonMessageConverter() {
            return new JacksonJsonMessageConverter();
        }
    }

    @Autowired private TicketEventPublisher publisher;
    @Autowired private OutboxStore store;
    @Autowired private JdbcClient jdbcClient;
    @Autowired private PlatformTransactionManager transactionManager;

    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void wipe() {
        inTransaction(() -> jdbcClient.sql("DELETE FROM outbox_message").update());
    }

    @Test
    void publishTicketPurchased_writesOrderedOutboxMessage_withTheJsonAnalyticsReads() {
        inTransaction(() -> publisher.publishTicketPurchased(purchasedTicket(orderItem())));

        OutboxMessage message = claimOne();
        assertThat(message.handler()).isEqualTo(TicketEventPublisher.HANDLER);
        assertThat(message.messageType()).isEqualTo("ticket.purchased");
        assertThat(message.orderingKey()).isEqualTo(TICKET.toString());
        assertThat(message.correlation()).isEqualTo(TICKET.toString());
        JsonNode payload = json.readTree(message.payload());
        assertThat(payload.get("ticketId").asString()).isEqualTo(TICKET.toString());
        assertThat(payload.get("orderId").asString()).isEqualTo(ORDER.toString());
        assertThat(payload.get("price").asLong()).isEqualTo(2500L);
        assertThat(payload.get("currency").asString()).isEqualTo("usd");
        assertThat(payload.get("purchasedAt").asString()).isEqualTo("2026-12-01T10:15:30");
    }

    @Test
    void publishTicketCancelled_writesOrderedOutboxMessage_onTheSameKeyAsThePurchase() {
        inTransaction(() -> publisher.publishTicketCancelled(cancelledTicket(orderItem())));

        OutboxMessage message = claimOne();
        assertThat(message.messageType()).isEqualTo("ticket.cancelled");
        assertThat(message.orderingKey()).isEqualTo(TICKET.toString());
        JsonNode payload = json.readTree(message.payload());
        assertThat(payload.get("ticketId").asString()).isEqualTo(TICKET.toString());
        assertThat(payload.get("orderId").asString()).isEqualTo(ORDER.toString());
        assertThat(payload.get("cancelledAt").asString()).isEqualTo("2026-12-02T09:00:00");
        assertThat(payload.get("cancelReason").asString()).isEqualTo("ATTENDEE_REQUEST");
    }

    @Test
    void publish_withoutOrderItem_leavesOrderIdNull() {
        inTransaction(() -> publisher.publishTicketPurchased(purchasedTicket(null)));

        assertThat(json.readTree(claimOne().payload()).get("orderId").isNull()).isTrue();
    }

    @Test
    void publish_rolledBackWithTheBusinessChange_leavesNothingToDeliver() {
        new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> {
                    publisher.publishTicketPurchased(purchasedTicket(null));
                    status.setRollbackOnly();
                });

        assertThat(claim()).isEmpty();
    }

    @Test
    void publish_outsideATransaction_isRefused() {
        assertThatThrownBy(() -> publisher.publishTicketPurchased(purchasedTicket(null)))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    private OutboxMessage claimOne() {
        List<OutboxMessage> claimed = claim();
        assertThat(claimed).hasSize(1);
        return claimed.getFirst();
    }

    private List<OutboxMessage> claim() {
        return store.claimDue(
                "test", Duration.ofSeconds(30), 10, List.of(TicketEventPublisher.HANDLER));
    }

    private void inTransaction(Runnable work) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> work.run());
    }

    private Ticket purchasedTicket(TicketOrderItem orderItem) {
        Ticket ticket = baseTicket(orderItem);
        ticket.setCreatedAt(LocalDateTime.of(2026, 12, 1, 10, 15, 30));
        return ticket;
    }

    private Ticket cancelledTicket(TicketOrderItem orderItem) {
        Ticket ticket = baseTicket(orderItem);
        ticket.setCancelledAt(LocalDateTime.of(2026, 12, 2, 9, 0));
        ticket.setCancelReason(TicketCancelReasonEnum.ATTENDEE_REQUEST);
        return ticket;
    }

    private Ticket baseTicket(TicketOrderItem orderItem) {
        User organizer = new User();
        organizer.setDomainId(UUID.randomUUID());
        Event event = new Event();
        event.setDomainId(UUID.randomUUID());
        event.setOrganizer(organizer);
        TicketType ticketType = new TicketType();
        ticketType.setDomainId(UUID.randomUUID());
        ticketType.setEvent(event);
        ticketType.setPriceMinorUnits(2500L);
        ticketType.setCurrency("usd");
        User purchaser = new User();
        purchaser.setDomainId(UUID.randomUUID());

        Ticket ticket = new Ticket();
        ticket.setDomainId(TICKET);
        ticket.setTicketType(ticketType);
        ticket.setPurchaser(purchaser);
        ticket.setOrderItem(orderItem);
        return ticket;
    }

    private TicketOrderItem orderItem() {
        TicketOrder ticketOrder = new TicketOrder();
        ticketOrder.setDomainId(ORDER);
        TicketOrderItem orderItem = new TicketOrderItem();
        orderItem.setTicketOrder(ticketOrder);
        return orderItem;
    }
}
