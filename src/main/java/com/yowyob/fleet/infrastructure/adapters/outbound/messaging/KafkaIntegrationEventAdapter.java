package com.yowyob.fleet.infrastructure.adapters.outbound.messaging;

import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.domain.ports.out.IntegrationEventPort;
import com.yowyob.fleet.infrastructure.messaging.EventEnvelope;
import com.yowyob.fleet.infrastructure.messaging.EventTypes;
import com.yowyob.fleet.infrastructure.messaging.VersionedEventPublisher;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Publishes the events of the client applications contract (docs/api-contracts/fleetman-events.v1.asyncapi.yaml)
 * on Kafka, in the versioned envelope: missions, stops and assignment requests on the mission events topic,
 * vehicles on the resource events topic.
 *
 * <p>The record key is the id of the business object (mission, assignment request, vehicle), so all the
 * events of one object stay ordered in one partition. A stop event is keyed by its mission, to stay ordered
 * with the mission status events. The tenant and the correlation id go in the envelope, not in the payload.
 *
 * <p>Best effort: {@link VersionedEventPublisher} bounds the send with a timeout and logs failures; this
 * adapter also turns any unexpected error into an empty completion, so the business action never fails.
 */
@Slf4j
public class KafkaIntegrationEventAdapter implements IntegrationEventPort {

    /** Payload of fleet.assignment-request.decided v1. */
    public record AssignmentRequestDecidedPayload(UUID requestId, String externalRef, String decision, UUID missionId,
                                                  UUID vehicleId, UUID driverId, String refusalCode,
                                                  String refusalReason) {}

    /** Payload of fleet.mission.status-changed v1. */
    public record MissionStatusChangedPayload(UUID missionId, String missionCode, UUID fleetId, UUID vehicleId,
                                              UUID driverId, String previousStatus, String status, boolean interrupted,
                                              String reason, UUID assignmentRequestId,
                                              List<ExternalReference> references) {}

    /** Payload of fleet.mission.stop-updated v1. */
    public record MissionStopUpdatedPayload(UUID missionId, UUID stopId, int sequence, String status, Instant at,
                                            String failureReason, List<ExternalReference> references) {}

    /** Payload of fleet.vehicle.status-changed v1. */
    public record VehicleStatusChangedPayload(UUID vehicleId, UUID fleetId, String licensePlate, String previousStatus,
                                              String status, String reason) {}

    private final VersionedEventPublisher publisher;
    private final String missionEventsTopic;
    private final String resourceEventsTopic;

    public KafkaIntegrationEventAdapter(VersionedEventPublisher publisher, String missionEventsTopic,
                                        String resourceEventsTopic) {
        this.publisher = publisher;
        this.missionEventsTopic = missionEventsTopic;
        this.resourceEventsTopic = resourceEventsTopic;
    }

    @Override
    public Mono<Void> assignmentRequestDecided(AssignmentRequestDecided e) {
        var payload = new AssignmentRequestDecidedPayload(e.requestId(), e.externalRef(), e.decision(), e.missionId(),
                e.vehicleId(), e.driverId(), e.refusalCode(), e.refusalReason());
        return send(missionEventsTopic, e.requestId(), EventTypes.ASSIGNMENT_REQUEST_DECIDED,
                EventTypes.ASSIGNMENT_REQUEST_DECIDED_VERSION, e.tenantId(), e.correlationId(), payload);
    }

    @Override
    public Mono<Void> missionStatusChanged(MissionStatusChanged e) {
        var payload = new MissionStatusChangedPayload(e.missionId(), e.missionCode(), e.fleetId(), e.vehicleId(),
                e.driverId(), e.previousStatus(), e.status(), e.interrupted(), e.reason(), e.assignmentRequestId(),
                refs(e.references()));
        return send(missionEventsTopic, e.missionId(), EventTypes.MISSION_STATUS_CHANGED,
                EventTypes.MISSION_STATUS_CHANGED_VERSION, e.tenantId(), e.correlationId(), payload);
    }

    @Override
    public Mono<Void> missionStopUpdated(MissionStopUpdated e) {
        var payload = new MissionStopUpdatedPayload(e.missionId(), e.stopId(), e.sequence(), e.status(), e.at(),
                e.failureReason(), refs(e.references()));
        return send(missionEventsTopic, e.missionId(), EventTypes.MISSION_STOP_UPDATED,
                EventTypes.MISSION_STOP_UPDATED_VERSION, e.tenantId(), e.correlationId(), payload);
    }

    @Override
    public Mono<Void> vehicleStatusChanged(VehicleStatusChanged e) {
        var payload = new VehicleStatusChangedPayload(e.vehicleId(), e.fleetId(), e.licensePlate(), e.previousStatus(),
                e.status(), e.reason());
        return send(resourceEventsTopic, e.vehicleId(), EventTypes.VEHICLE_STATUS_CHANGED,
                EventTypes.VEHICLE_STATUS_CHANGED_VERSION, e.tenantId(), null, payload);
    }

    private Mono<Void> send(String topic, UUID key, String type, int version, UUID tenantId, String correlationId,
                            Object payload) {
        return Mono.defer(() -> {
                    log.info("Publishing {} v{} on {}: key={}", type, version, topic, key);
                    return publisher.publish(topic, key != null ? key.toString() : null,
                            EventEnvelope.of(type, version, tenantId, correlationId, payload));
                })
                .onErrorResume(err -> {
                    log.warn("Event {} not published (key={}): {}", type, key, err.toString());
                    return Mono.empty();
                });
    }

    private static List<ExternalReference> refs(List<ExternalReference> refs) {
        return refs != null ? refs : List.of();
    }
}
