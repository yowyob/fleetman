package com.yowyob.fleet.domain.ports.out;

import com.yowyob.fleet.domain.model.GeofenceAlert;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

/** Liens véhicule ↔ objet Geofence et alertes reçues. */
public interface GeofenceTrackingPersistencePort {

    /** Lien d'un véhicule suivi ; {@code deviceKey} est en clair (déchiffré par l'adaptateur). */
    record VehicleLink(
            UUID vehicleId,
            String remoteObjectId,
            String deviceKey,
            String gpsParameterId,
            String speedParameterId,
            UUID syncedFleetId,
            boolean zonesDirty,
            Instant zonesSyncedAt,
            Instant lastPositionAt,
            String lastError
    ) {}

    /** Véhicule vu par Geofence, pour l'état du suivi. */
    record VehicleContext(UUID vehicleId, String plate, UUID fleetId) {}

    Mono<VehicleLink> findLink(UUID vehicleId);

    Mono<VehicleLink> findLinkByRemoteObject(String remoteObjectId);

    /** Faux si un lien existe déjà pour ce véhicule (deux envois simultanés). */
    Mono<Boolean> insertLink(VehicleLink link);

    Mono<Void> deleteLink(UUID vehicleId);

    Mono<Void> markZonesSynced(UUID vehicleId, UUID fleetId);

    /** Les véhicules de la flotte devront recevoir à nouveau les zones. */
    Mono<Void> markFleetDirty(UUID fleetId);

    /** Liens des véhicules actuellement rattachés à la flotte. */
    Flux<VehicleLink> linksOfFleet(UUID fleetId);

    Mono<Void> recordPush(UUID vehicleId, Instant at, String error);

    Mono<VehicleContext> vehicleContext(UUID vehicleId);

    /** Trajet en cours du véhicule à cet instant (parti ou arrivé, non clôturé). */
    Mono<UUID> activeTrip(UUID vehicleId);

    /** Faux si l'alerte distante est déjà enregistrée (webhook et lecture périodique). */
    Mono<Boolean> insertAlert(GeofenceAlert alert);

    Mono<Boolean> hasSimilarSince(UUID vehicleId, GeofenceAlert.Kind kind, String zoneName, LocalDateTime since);

    /**
     * Alertes visibles par l'utilisateur (flottes qu'il gère ou de son entreprise), les plus récentes
     * d'abord ; sans les répétitions sauf {@code withDuplicates}.
     */
    Flux<GeofenceAlert> alertsVisibleTo(UUID localUserId, UUID fleetId, UUID vehicleId, boolean unreadOnly,
                                        boolean withDuplicates, int limit);

    Mono<GeofenceAlert> findAlert(UUID id);

    Mono<Void> markRead(UUID alertId, UUID userId);

    /** Marque lues les alertes visibles par l'utilisateur ; renvoie le nombre de lignes. */
    Mono<Long> markAllRead(UUID localUserId, UUID fleetId);
}
