package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.model.GeofenceZonePlan;
import com.yowyob.fleet.domain.ports.in.GeofenceTrackingUseCase;
import com.yowyob.fleet.domain.ports.out.FleetZonePersistencePort;
import com.yowyob.fleet.domain.ports.out.GeofencePlatformPort;
import com.yowyob.fleet.domain.ports.out.GeofencePlatformPort.EnrolledObject;
import com.yowyob.fleet.domain.ports.out.GeofenceTrackingPersistencePort;
import com.yowyob.fleet.domain.ports.out.GeofenceTrackingPersistencePort.VehicleLink;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Suivi des véhicules par l'API Geofence.
 *
 * <p>Un véhicule devient un objet Geofence au premier point GPS d'un trajet (pas avant : un véhicule
 * jamais sorti ne consomme rien). Les zones de sa flotte lui sont appliquées à ce moment, puis à
 * chaque changement de zone ou de flotte. Geofence évalue les positions et renvoie les alertes
 * (voir {@link GeofenceAlertService}). Aucune erreur Geofence ne remonte au chauffeur : elle est
 * notée sur le lien du véhicule (last_error) et visible dans l'état du suivi.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GeofenceTrackingService implements GeofenceTrackingUseCase {

    private static final int RESYNC_CONCURRENCY = 4;

    private final GeofencePlatformPort platform;
    private final GeofenceTrackingPersistencePort store;
    private final FleetZonePersistencePort zones;
    private final AccessScopeService accessScope;

    /** Création d'objet en cours par véhicule : deux points simultanés ne créent qu'un objet. */
    private final ConcurrentHashMap<UUID, Mono<VehicleLink>> enrolling = new ConcurrentHashMap<>();

    @Override
    public Mono<Void> onPosition(UUID vehicleId, UUID fleetId, double lat, double lng, Double speedKmh, Instant at) {
        if (!platform.enabled() || vehicleId == null) return Mono.empty();
        return ensureLink(vehicleId)
                .flatMap(link -> syncZonesIfNeeded(link, fleetId)
                        .onErrorResume(e -> {
                            // Les zones seront retentées au prochain point ; la position part quand même.
                            log.warn("Geofence : zones non appliquées au véhicule {} : {}", vehicleId, e.getMessage());
                            return store.recordPush(vehicleId, null, "Zones : " + e.getMessage());
                        })
                        .then(platform.sendPosition(target(link), lat, lng, speedKmh, at))
                        .then(store.recordPush(vehicleId, at, null)))
                .onErrorResume(e -> {
                    log.warn("Geofence : position du véhicule {} non transmise : {}", vehicleId, e.getMessage());
                    return store.recordPush(vehicleId, null, "Position : " + e.getMessage())
                            .onErrorResume(x -> Mono.empty());
                });
    }

    @Override
    public Mono<Void> resyncFleet(UUID fleetId) {
        if (!platform.enabled() || fleetId == null) return Mono.empty();
        return store.markFleetDirty(fleetId)
                .thenMany(store.linksOfFleet(fleetId))
                .flatMap(link -> applyZones(link, fleetId)
                        .onErrorResume(e -> {
                            log.warn("Geofence : zones non réappliquées au véhicule {} : {}", link.vehicleId(), e.getMessage());
                            return store.recordPush(link.vehicleId(), null, "Zones : " + e.getMessage());
                        }), RESYNC_CONCURRENCY)
                .then();
    }

    @Override
    public Mono<TrackingStatus> status(UUID actorId, UUID vehicleId) {
        return accessScope.assertVehicleAccess(actorId, vehicleId)
                .then(store.findLink(vehicleId)
                        .map(l -> new TrackingStatus(platform.enabled(), true, l.remoteObjectId(), !l.zonesDirty(),
                                l.zonesSyncedAt(), l.lastPositionAt(), l.lastError()))
                        .defaultIfEmpty(new TrackingStatus(platform.enabled(), false, null, false, null, null, null)));
    }

    // ── Interne ───────────────────────────────────────────────────────────────

    private Mono<VehicleLink> ensureLink(UUID vehicleId) {
        return store.findLink(vehicleId)
                .flatMap(link -> link.deviceKey() != null ? Mono.just(link) : forget(link))
                .switchIfEmpty(Mono.defer(() -> enrolling.computeIfAbsent(vehicleId,
                        id -> enroll(id).doFinally(s -> enrolling.remove(id)).cache())));
    }

    /** Clé de dispositif illisible (secret changé) : l'objet distant est supprimé, le véhicule réinscrit. */
    private Mono<VehicleLink> forget(VehicleLink link) {
        log.warn("Geofence : clé du véhicule {} illisible, réinscription", link.vehicleId());
        return platform.deleteObject(link.remoteObjectId()).onErrorResume(e -> Mono.empty())
                .then(store.deleteLink(link.vehicleId()))
                .then(Mono.<VehicleLink>empty());
    }

    private Mono<VehicleLink> enroll(UUID vehicleId) {
        return store.vehicleContext(vehicleId)
                .flatMap(ctx -> platform.enroll(platform.externalIdFor(vehicleId),
                        ctx.plate() == null || ctx.plate().isBlank() ? "Véhicule " + vehicleId : ctx.plate()))
                .flatMap(obj -> {
                    VehicleLink link = new VehicleLink(vehicleId, obj.objectId(), obj.deviceKey(), obj.gpsParameterId(),
                            obj.speedParameterId(), null, true, null, null, null);
                    return store.insertLink(link).flatMap(inserted -> {
                        if (Boolean.TRUE.equals(inserted)) {
                            log.info("Geofence : véhicule {} suivi (objet {})", vehicleId, obj.objectId());
                            return Mono.just(link);
                        }
                        // Un autre envoi a créé le lien entre-temps (autre instance) : on retire notre objet.
                        return platform.deleteObject(obj.objectId()).onErrorResume(e -> Mono.empty())
                                .then(store.findLink(vehicleId));
                    });
                });
    }

    private Mono<Void> syncZonesIfNeeded(VehicleLink link, UUID fleetId) {
        if (!link.zonesDirty() && Objects.equals(link.syncedFleetId(), fleetId)) return Mono.empty();
        return applyZones(link, fleetId);
    }

    private Mono<Void> applyZones(VehicleLink link, UUID fleetId) {
        Flux<com.yowyob.fleet.domain.model.FleetZone> fleetZones = fleetId == null ? Flux.empty() : zones.findByFleet(fleetId);
        return fleetZones.collectList()
                .map(GeofenceZonePlan::of)
                .flatMap(plan -> platform.applyZones(link.remoteObjectId(), link.gpsParameterId(), plan))
                .then(store.markZonesSynced(link.vehicleId(), fleetId));
    }

    private static EnrolledObject target(VehicleLink link) {
        return new EnrolledObject(link.remoteObjectId(), link.deviceKey(), link.gpsParameterId(), link.speedParameterId());
    }
}
