package com.yowyob.fleet.domain.ports.in;

import com.yowyob.fleet.domain.model.GeofenceAlert;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

/** Alertes Geofence : réception (webhook, lecture périodique) et consultation. */
public interface GeofenceAlertsUseCase {

    /** Enregistre et notifie une alerte distante ; ignore celles d'autres environnements ou déjà reçues. */
    Mono<Boolean> ingest(GeofenceAlert.Remote remote);

    Flux<GeofenceAlert> list(UUID actorId, UUID fleetId, UUID vehicleId, boolean unreadOnly, boolean withDuplicates, int limit);

    Mono<Void> markRead(UUID actorId, UUID alertId);

    Mono<Long> markAllRead(UUID actorId, UUID fleetId);
}
