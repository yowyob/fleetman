package com.yowyob.fleet.infrastructure.config;

import com.yowyob.fleet.domain.ports.out.IntegrationEventPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.messaging.KafkaIntegrationEventAdapter;
import com.yowyob.fleet.infrastructure.adapters.outbound.messaging.LoggingIntegrationEventAdapter;
import com.yowyob.fleet.infrastructure.messaging.VersionedEventPublisher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Événements pour les applications clientes (contrat fleetman-events.v1) : même choix que les
 * événements opérationnels ({@link OperationEventConfig}) selon application.kafka.mode.
 * <ul>
 *   <li>{@code fake} (défaut, Kafka absent) : les événements sont seulement journalisés ;</li>
 *   <li>{@code real} : enveloppe versionnée publiée sur Kafka (missions / ressources).</li>
 * </ul>
 */
@Configuration
public class IntegrationEventConfig {

    @Bean
    @ConditionalOnProperty(name = "application.kafka.mode", havingValue = "fake", matchIfMissing = true)
    public IntegrationEventPort loggingIntegrationEventPort() {
        return new LoggingIntegrationEventAdapter();
    }

    @Bean
    @ConditionalOnProperty(name = "application.kafka.mode", havingValue = "real")
    public IntegrationEventPort kafkaIntegrationEventPort(
            VersionedEventPublisher publisher,
            @Value("${application.kafka.topics.mission-events:fleet-mission-events}") String missionEventsTopic,
            @Value("${application.kafka.topics.resource-events:fleet-resource-events}") String resourceEventsTopic
    ) {
        return new KafkaIntegrationEventAdapter(publisher, missionEventsTopic, resourceEventsTopic);
    }
}
