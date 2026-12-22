package com.yowyob.fleet.domain.model;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Équipier d'un trajet, en plus du chauffeur principal ({@code trips.driver_id}, seul responsable et
 * noté). {@code driverId} est renseigné pour un chauffeur de la flotte, nul pour une personne externe.
 * Un équipier retiré garde sa ligne ({@code removedAt}) pour l'historique.
 */
public record TripCrewMember(
        UUID id,
        UUID tripId,
        String role,
        UUID driverId,
        String fullName,
        String phone,
        UUID addedBy,
        LocalDateTime createdAt,
        LocalDateTime removedAt,
        UUID removedBy,
        String removalReason
) {
    public boolean active() { return removedAt == null; }
    public boolean external() { return driverId == null; }
    public boolean coDriver() { return TripCrewRules.CO_DRIVER.equals(role); }
}
