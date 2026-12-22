package com.yowyob.fleet.application.service;

import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Points d'appel de l'équipage dans le cycle de vie du trajet (TripService) : contrôles au départ et à la
 * modification, notifications des équipiers à l'annulation, la suppression et la modification.
 * Injecté par mutateur dans TripService pour ne pas changer son constructeur (tests existants).
 */
@Component
@RequiredArgsConstructor
public class TripCrewHooks {

    private final TripCrewGuard guard;
    private final TripCrewNotifier notifier;

    public Mono<Void> beforeDeparture(TripEntity trip, UUID actorId, LocalDateTime start, LocalDateTime end) {
        return guard.assertReadyToDepart(trip, actorId, start, end);
    }

    public Mono<Void> beforeChange(TripEntity trip, UUID actorId, UUID nextVehicleId, UUID nextDriverId,
                                   LocalDateTime start, LocalDateTime end) {
        return guard.assertStillValid(trip, actorId, nextVehicleId, nextDriverId, start, end);
    }

    public Mono<Void> cancelled(TripEntity trip, UUID actorId, String reason) {
        return notifier.cancelled(trip, actorId, reason);
    }

    public Mono<Void> deleted(TripEntity trip, UUID actorId) {
        return notifier.deleted(trip, actorId);
    }

    public Mono<Void> updated(TripEntity trip, UUID actorId, List<String> changes) {
        return notifier.updated(trip, actorId, changes);
    }
}
