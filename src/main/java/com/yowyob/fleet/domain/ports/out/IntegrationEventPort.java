package com.yowyob.fleet.domain.ports.out;

import com.yowyob.fleet.domain.model.ExternalReference;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Événements publiés pour les applications clientes (contrat fleetman-events.v1.asyncapi.yaml).
 * Publication « au mieux » : un échec de publication ne doit jamais faire échouer l'action métier,
 * l'implémentation journalise et rend la main.
 */
public interface IntegrationEventPort {

    /** fleet.assignment-request.decided ; {@code decision} : ACCEPTED, REFUSED ou EXPIRED. */
    record AssignmentRequestDecided(UUID requestId, String externalRef, String decision, UUID missionId, UUID vehicleId,
                                    UUID driverId, String refusalCode, String refusalReason, UUID tenantId,
                                    String correlationId) {}

    /** fleet.mission.status-changed. */
    record MissionStatusChanged(UUID missionId, String missionCode, UUID fleetId, UUID vehicleId, UUID driverId,
                                String previousStatus, String status, boolean interrupted, String reason,
                                UUID assignmentRequestId, List<ExternalReference> references, UUID tenantId,
                                String correlationId) {}

    /** fleet.mission.stop-updated ; {@code status} : ARRIVED, COMPLETED, FAILED ou SKIPPED. */
    record MissionStopUpdated(UUID missionId, UUID stopId, int sequence, String status, Instant at, String failureReason,
                              List<ExternalReference> references, UUID tenantId, String correlationId) {}

    /** fleet.vehicle.status-changed. */
    record VehicleStatusChanged(UUID vehicleId, UUID fleetId, String licensePlate, String previousStatus, String status,
                                String reason, UUID tenantId) {}

    Mono<Void> assignmentRequestDecided(AssignmentRequestDecided event);

    Mono<Void> missionStatusChanged(MissionStatusChanged event);

    Mono<Void> missionStopUpdated(MissionStopUpdated event);

    Mono<Void> vehicleStatusChanged(VehicleStatusChanged event);
}
