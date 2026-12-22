package com.yowyob.fleet.application.service.integration.assignment;

import com.yowyob.fleet.application.service.TripAvailabilityService;
import com.yowyob.fleet.domain.model.ExternalReference;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Vues et commandes de la décision du gestionnaire sur les demandes d'affectation
 * (routes /api/v1/assignment-requests). Heures en heure du Cameroun, comme les trajets.
 */
public final class AssignmentDecisionDtos {

    private AssignmentDecisionDtos() {
    }

    /** Arrêt demandé, dans l'ordre de passage ({@code rank} à partir de 1). */
    public record StopView(int rank, String type, String location, BigDecimal latitude, BigDecimal longitude,
                           LocalDateTime plannedArrival, String contactName, String contactPhone, String instructions,
                           List<ExternalReference> references) {}

    /**
     * Demande telle que la voit le gestionnaire. {@code expired} : encore PENDING mais échéance dépassée
     * (le passage à EXPIRED est fait par la tâche d'expiration).
     */
    public record RequestView(UUID id, UUID clientId, String clientName, String clientSystem, String externalRef,
                              UUID fleetId, String fleetName, LocalDateTime slotStart, LocalDateTime slotEnd,
                              String object, String departureLocation, List<StopView> stops,
                              List<ExternalReference> references,
                              UUID preferredVehicleId, String preferredVehiclePlate,
                              UUID preferredDriverId, String preferredDriverName,
                              String status, LocalDateTime expiresAt, boolean expired,
                              UUID tripId, String tripCode, UUID vehicleId, String vehiclePlate,
                              UUID driverId, String driverName,
                              String refusalCode, String refusalReason, UUID decidedBy, LocalDateTime decidedAt,
                              String cancelReason, LocalDateTime cancelledAt, String correlationId,
                              LocalDateTime createdAt) {}

    /** Ressources libres sur le créneau de la demande, et si les préférences de l'application le sont. */
    public record RequestAvailability(UUID requestId, UUID fleetId, LocalDateTime slotStart, LocalDateTime slotEnd,
                                      UUID preferredVehicleId, boolean preferredVehicleFree,
                                      UUID preferredDriverId, boolean preferredDriverFree,
                                      List<TripAvailabilityService.VehicleOption> vehicles,
                                      List<TripAvailabilityService.DriverOption> drivers,
                                      int unavailableVehicles, int unavailableDrivers) {}

    /** Acceptation : véhicule et chauffeur retenus ; nuls = ceux préférés par l'application. */
    public record AcceptCommand(UUID vehicleId, UUID driverId) {}

    /** Refus : {@code code} facultatif (MANAGER_REFUSED par défaut), motif obligatoire. */
    public record RefuseCommand(String code, String reason) {}
}
