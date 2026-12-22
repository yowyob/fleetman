package com.yowyob.fleet.domain.ports.in;

import com.yowyob.fleet.domain.model.FleetZone;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

/** Zones des flottes, appliquées aux véhicules suivis par Geofence. */
public interface ManageFleetZonesUseCase {

    Mono<FleetZone> create(UUID actorId, FleetZone zone);

    Mono<FleetZone> update(UUID actorId, UUID zoneId, FleetZone changes);

    Mono<FleetZone> setActive(UUID actorId, UUID zoneId, boolean active);

    Mono<Void> delete(UUID actorId, UUID zoneId);

    Mono<FleetZone> get(UUID actorId, UUID zoneId);

    /** Toutes les zones visibles, ou celles d'une flotte. */
    Flux<FleetZone> list(UUID actorId, UUID fleetId);
}
