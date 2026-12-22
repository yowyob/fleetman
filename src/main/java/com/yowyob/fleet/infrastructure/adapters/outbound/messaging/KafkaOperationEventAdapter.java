package com.yowyob.fleet.infrastructure.adapters.outbound.messaging;

import com.yowyob.fleet.domain.ports.out.OperationEventPort;
import com.yowyob.fleet.infrastructure.messaging.EventTypes;
import com.yowyob.fleet.infrastructure.messaging.VersionedEventPublisher;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Publishes the Operations module events on Kafka, wrapped in the versioned envelope
 * (see docs/events.md). Implements OperationEventPort.
 *
 * <p>Publishing is best-effort: {@link VersionedEventPublisher} applies a timeout and swallows
 * (logs) Kafka errors, so services calling this port are never failed by a Kafka outage.
 * The fleet manager id is used as tenant id: in FleetMan the manager account is the company tenant.
 */
@Slf4j
public class KafkaOperationEventAdapter implements OperationEventPort {

    private final VersionedEventPublisher publisher;
    private final String operationEventsTopic;

    public KafkaOperationEventAdapter(VersionedEventPublisher publisher, String operationEventsTopic) {
        this.publisher = publisher;
        this.operationEventsTopic = operationEventsTopic;
    }

    @Override
    public Mono<Void> publishMaintenanceCreated(MaintenanceCreatedEvent event) {
        log.info("Publishing {} v{}: maintenanceId={}, vehicleId={}", EventTypes.MAINTENANCE_CREATED,
                EventTypes.MAINTENANCE_CREATED_VERSION, event.maintenanceId(), event.vehicleId());
        return publisher.publish(operationEventsTopic, event.maintenanceId().toString(),
                EventTypes.MAINTENANCE_CREATED, EventTypes.MAINTENANCE_CREATED_VERSION,
                event.fleetManagerId(), event);
    }

    @Override
    public Mono<Void> publishIncidentReported(IncidentReportedEvent event) {
        log.info("Publishing {} v{}: incidentId={}, severity={}, critical={}", EventTypes.INCIDENT_REPORTED,
                EventTypes.INCIDENT_REPORTED_VERSION, event.incidentId(), event.severity(), event.isCritical());
        return publisher.publish(operationEventsTopic, event.incidentId().toString(),
                EventTypes.INCIDENT_REPORTED, EventTypes.INCIDENT_REPORTED_VERSION,
                event.fleetManagerId(), event);
    }
}
