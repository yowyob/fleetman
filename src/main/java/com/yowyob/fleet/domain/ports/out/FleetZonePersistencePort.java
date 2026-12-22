package com.yowyob.fleet.domain.ports.out;

import com.yowyob.fleet.domain.model.FleetZone;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

/** Zones des flottes (fleet.geofence_zones, lignes avec géométrie). */
public interface FleetZonePersistencePort {

    /** Le tenant est celui de la flotte. */
    Mono<FleetZone> insert(FleetZone zone);

    Mono<FleetZone> update(FleetZone zone);

    Mono<FleetZone> findById(UUID id);

    /** Zones de la flotte, dans l'ordre de création. */
    Flux<FleetZone> findByFleet(UUID fleetId);

    /** Zones des flottes que l'utilisateur gère, ou de son entreprise s'il en est l'administrateur. */
    Flux<FleetZone> findVisibleTo(UUID localUserId);

    Mono<Boolean> nameTaken(UUID fleetId, String name, UUID exceptId);

    Mono<Void> delete(UUID id);
}
