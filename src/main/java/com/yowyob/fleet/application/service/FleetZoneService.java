package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.GeofenceException;
import com.yowyob.fleet.domain.model.FleetZone;
import com.yowyob.fleet.domain.ports.in.GeofenceTrackingUseCase;
import com.yowyob.fleet.domain.ports.in.ManageFleetZonesUseCase;
import com.yowyob.fleet.domain.ports.out.FleetZonePersistencePort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Zones des flottes. Le gestionnaire de la flotte (ou l'administrateur de son entreprise) les crée
 * et les modifie ; chaque changement est réappliqué, en arrière-plan, aux véhicules de la flotte déjà
 * suivis par Geofence. La flotte d'une zone ne change pas : on supprime et on recrée.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FleetZoneService implements ManageFleetZonesUseCase {

    private final FleetZonePersistencePort zones;
    private final AccessScopeService accessScope;
    private final GeofenceTrackingUseCase tracking;

    @Override
    public Mono<FleetZone> create(UUID actorId, FleetZone zone) {
        FleetZone valid = zone.validated();
        return accessScope.assertFleetAccess(actorId, valid.fleetId())
                .then(assertNameFree(valid.fleetId(), valid.name(), null))
                .then(accessScope.resolveLocalUserId(actorId))
                .flatMap(localId -> {
                    LocalDateTime now = LocalDateTime.now();
                    return zones.insert(new FleetZone(UUID.randomUUID(), valid.fleetId(), localId, valid.name(),
                            valid.shape(), valid.centerLat(), valid.centerLng(), valid.radiusM(), valid.vertices(),
                            valid.alertOn(), true, now, now));
                })
                .doOnSuccess(z -> resync(z.fleetId()));
    }

    @Override
    public Mono<FleetZone> update(UUID actorId, UUID zoneId, FleetZone changes) {
        return owned(actorId, zoneId).flatMap(current -> {
            FleetZone.Shape shape = changes.shape() != null ? changes.shape() : current.shape();
            boolean sameShape = shape == current.shape();
            FleetZone merged = new FleetZone(current.id(), current.fleetId(), current.managerId(),
                    changes.name() != null ? changes.name() : current.name(),
                    shape,
                    pick(changes.centerLat(), sameShape ? current.centerLat() : null),
                    pick(changes.centerLng(), sameShape ? current.centerLng() : null),
                    pick(changes.radiusM(), sameShape ? current.radiusM() : null),
                    changes.vertices() != null && !changes.vertices().isEmpty() ? changes.vertices()
                            : (sameShape ? current.vertices() : null),
                    changes.alertOn() != null ? changes.alertOn() : current.alertOn(),
                    current.active(), current.createdAt(), LocalDateTime.now()).validated();
            return assertNameFree(merged.fleetId(), merged.name(), merged.id())
                    .then(zones.update(merged));
        }).doOnSuccess(z -> resync(z.fleetId()));
    }

    @Override
    public Mono<FleetZone> setActive(UUID actorId, UUID zoneId, boolean active) {
        return owned(actorId, zoneId)
                .flatMap(z -> z.active() == active ? Mono.just(z)
                        : zones.update(new FleetZone(z.id(), z.fleetId(), z.managerId(), z.name(), z.shape(), z.centerLat(),
                                z.centerLng(), z.radiusM(), z.vertices(), z.alertOn(), active, z.createdAt(), LocalDateTime.now()))
                                .doOnSuccess(u -> resync(u.fleetId())));
    }

    @Override
    public Mono<Void> delete(UUID actorId, UUID zoneId) {
        return owned(actorId, zoneId)
                .flatMap(z -> zones.delete(z.id()).then(Mono.fromRunnable(() -> resync(z.fleetId()))))
                .then();
    }

    @Override
    public Mono<FleetZone> get(UUID actorId, UUID zoneId) {
        return owned(actorId, zoneId);
    }

    @Override
    public Flux<FleetZone> list(UUID actorId, UUID fleetId) {
        if (fleetId != null) {
            return accessScope.assertFleetAccess(actorId, fleetId).thenMany(zones.findByFleet(fleetId));
        }
        return accessScope.resolveLocalUserId(actorId).flatMapMany(zones::findVisibleTo);
    }

    // ── Interne ───────────────────────────────────────────────────────────────

    private Mono<FleetZone> owned(UUID actorId, UUID zoneId) {
        return zones.findById(zoneId)
                .switchIfEmpty(Mono.error(GeofenceException.zoneNotFound(zoneId)))
                .flatMap(z -> accessScope.assertFleetAccess(actorId, z.fleetId()).thenReturn(z));
    }

    private Mono<Void> assertNameFree(UUID fleetId, String name, UUID exceptId) {
        return zones.nameTaken(fleetId, name, exceptId)
                .flatMap(taken -> Boolean.TRUE.equals(taken) ? Mono.<Void>error(GeofenceException.nameTaken(name)) : Mono.<Void>empty());
    }

    /** En arrière-plan : la réponse au gestionnaire n'attend pas Geofence. */
    private void resync(UUID fleetId) {
        tracking.resyncFleet(fleetId).subscribe(
                v -> {},
                e -> log.warn("Geofence : zones de la flotte {} non réappliquées : {}", fleetId, e.getMessage()));
    }

    private static Double pick(Double value, Double fallback) {
        return value != null ? value : fallback;
    }
}
