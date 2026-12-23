package com.etp.ticketservice.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic upkeep on nodes that run the dispatcher: buries claims that used their last attempt and
 * never finished, purges old DONE messages, and refreshes the backlog behind the {@code outbox_*}
 * metrics on {@code /actuator/prometheus}.
 *
 * <p>Metrics, per handler (cluster-wide counts, so every node reports the same values):
 *
 * <ul>
 *   <li>{@code outbox_messages{state=due|waiting|processing|dead}}
 *   <li>{@code outbox_blocked_groups}: tickets whose later events are held back by a DEAD one;
 *       anything above 0 needs an operator (docs/runbooks/outbox-dead-messages.md at the repo root)
 *   <li>{@code outbox_oldest_due_age_seconds}: how far delivery is behind
 * </ul>
 */
@Component
@Slf4j
public class OutboxHousekeeping {

    private final OutboxStore store;
    private final OutboxProperties properties;
    private final AtomicReference<Map<String, OutboxBacklog>> backlog =
            new AtomicReference<>(Map.of());

    public OutboxHousekeeping(
            OutboxStore store,
            OutboxProperties properties,
            List<OutboxHandler> handlers,
            MeterRegistry meterRegistry) {
        this.store = store;
        this.properties = properties;
        if (properties.dispatcher().enabled()) {
            for (OutboxHandler handler : handlers) {
                register(meterRegistry, handler.key());
            }
        }
    }

    @Scheduled(
            fixedDelayString = "${app.outbox.housekeeping-interval:30s}",
            initialDelayString = "${app.outbox.housekeeping-interval:30s}")
    public void run() {
        if (!properties.dispatcher().enabled()) {
            return;
        }
        try {
            List<Long> buried = store.deadExhausted(properties.maxAttempts());
            if (!buried.isEmpty()) {
                log.error("outbox.dead|ids={}|attempts exhausted, lease expired", buried);
            }
            int purged = store.purgeDone(properties.retention(), properties.purgeBatchSize());
            if (purged > 0) {
                log.info("outbox.purged|count={}", purged);
            }
            backlog.set(
                    store.backlog().stream()
                            .collect(
                                    Collectors.toMap(OutboxBacklog::handler, Function.identity())));
        } catch (RuntimeException e) {
            log.error("outbox.housekeeping.failed", e);
        }
    }

    private void register(MeterRegistry registry, String handler) {
        gauge(registry, "outbox.messages", handler, "due", OutboxBacklog::due);
        gauge(registry, "outbox.messages", handler, "waiting", OutboxBacklog::waiting);
        gauge(registry, "outbox.messages", handler, "processing", OutboxBacklog::processing);
        gauge(registry, "outbox.messages", handler, "dead", OutboxBacklog::dead);
        gauge(registry, "outbox.blocked.groups", handler, null, OutboxBacklog::blockedGroups);
        gauge(
                registry,
                "outbox.oldest.due.age.seconds",
                handler,
                null,
                OutboxBacklog::oldestDueAgeSeconds);
    }

    private void gauge(
            MeterRegistry registry,
            String name,
            String handler,
            String state,
            ToDoubleFunction<OutboxBacklog> value) {
        Gauge.Builder<?> builder =
                Gauge.builder(
                                name,
                                backlog,
                                current -> {
                                    OutboxBacklog b = current.get().get(handler);
                                    return b == null ? 0 : value.applyAsDouble(b);
                                })
                        .tag("handler", handler);
        if (state != null) {
            builder.tag("state", state);
        }
        builder.register(registry);
    }
}
