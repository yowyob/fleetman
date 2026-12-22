package com.yowyob.fleet.domain.ports.in;

import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;

/** Suivi des véhicules par Geofence : positions envoyées pendant les trajets, zones appliquées. */
public interface GeofenceTrackingUseCase {

    /** État du suivi d'un véhicule. */
    record TrackingStatus(
            boolean enabled,
            boolean tracked,
            String remoteObjectId,
            boolean zonesUpToDate,
            Instant zonesSyncedAt,
            Instant lastPositionAt,
            String lastError
    ) {}

    /**
     * Point GPS d'un trajet : crée l'objet Geofence du véhicule au premier point, lui applique les
     * zones de sa flotte si besoin, puis envoie la position (et la vitesse). Ne lève jamais d'erreur.
     */
    Mono<Void> onPosition(UUID vehicleId, UUID fleetId, double lat, double lng, Double speedKmh, Instant at);

    /** Réapplique les zones de la flotte à ses véhicules déjà suivis. */
    Mono<Void> resyncFleet(UUID fleetId);

    Mono<TrackingStatus> status(UUID actorId, UUID vehicleId);
}
