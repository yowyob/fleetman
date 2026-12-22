package com.yowyob.fleet.infrastructure.adapters.outbound.messaging;

import com.yowyob.fleet.domain.ports.out.IntegrationEventPort;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Simulateur des événements d'intégration : journalise au lieu de publier sur Kafka.
 * Activé par application.kafka.mode=fake (valeur par défaut, Kafka absent) ; en mode real,
 * {@link KafkaIntegrationEventAdapter} publie l'enveloppe versionnée (voir IntegrationEventConfig).
 */
@Slf4j
public class LoggingIntegrationEventAdapter implements IntegrationEventPort {

    @Override
    public Mono<Void> assignmentRequestDecided(AssignmentRequestDecided event) {
        log.info("[FAKE EVENT] fleet.assignment-request.decided {}", event);
        return Mono.empty();
    }

    @Override
    public Mono<Void> missionStatusChanged(MissionStatusChanged event) {
        log.info("[FAKE EVENT] fleet.mission.status-changed {}", event);
        return Mono.empty();
    }

    @Override
    public Mono<Void> missionStopUpdated(MissionStopUpdated event) {
        log.info("[FAKE EVENT] fleet.mission.stop-updated {}", event);
        return Mono.empty();
    }

    @Override
    public Mono<Void> vehicleStatusChanged(VehicleStatusChanged event) {
        log.info("[FAKE EVENT] fleet.vehicle.status-changed {}", event);
        return Mono.empty();
    }
}
