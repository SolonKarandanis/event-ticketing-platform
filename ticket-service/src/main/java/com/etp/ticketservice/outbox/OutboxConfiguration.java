package com.etp.ticketservice.outbox;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
@EnableConfigurationProperties(OutboxProperties.class)
public class OutboxConfiguration {

    @Bean
    public OutboxDispatcher outboxDispatcher(
            OutboxStore store, List<OutboxHandler> handlers, OutboxProperties properties) {
        return new OutboxDispatcher(
                store,
                handlers,
                new OutboxRetryPolicy(
                        properties.maxAttempts(),
                        properties.backoffBase(),
                        properties.backoffMax()),
                new OutboxDispatcher.Settings(
                        properties.dispatcher().enabled(),
                        properties.batchSize(),
                        properties.lease()),
                owner());
    }

    /**
     * {@code <host>/<instance>/1}: the host (the pod name on Kubernetes) for people reading the
     * table, and an id new on every start so a restarted node never mistakes its predecessor's
     * claims for its own. One poller thread per node, hence the fixed 1.
     */
    private static String owner() {
        String host = System.getenv("HOSTNAME");
        if (host == null || host.isBlank()) {
            try {
                host = InetAddress.getLocalHost().getHostName();
            } catch (UnknownHostException e) {
                host = "unknown-host";
            }
        }
        return host + "/" + UUID.randomUUID().toString().substring(0, 8) + "/1";
    }
}
