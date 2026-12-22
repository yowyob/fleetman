package com.yowyob.fleet.application.service;

import com.yowyob.fleet.application.service.AppNotifier.Level;
import com.yowyob.fleet.domain.exception.GeofenceException;
import com.yowyob.fleet.domain.model.FleetZone;
import com.yowyob.fleet.domain.model.GeofenceAlert;
import com.yowyob.fleet.domain.model.GeofenceAlert.Kind;
import com.yowyob.fleet.domain.ports.in.GeofenceAlertsUseCase;
import com.yowyob.fleet.domain.ports.out.FleetZonePersistencePort;
import com.yowyob.fleet.domain.ports.out.GeofencePlatformPort;
import com.yowyob.fleet.domain.ports.out.GeofenceTrackingPersistencePort;
import com.yowyob.fleet.domain.ports.out.GeofenceTrackingPersistencePort.VehicleContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;

/**
 * Alertes Geofence : rattachées au véhicule, à sa flotte, au trajet en cours et à la zone, puis
 * notifiées au gestionnaire de la flotte. Une alerte reçue deux fois (webhook et lecture
 * périodique) n'est enregistrée qu'une fois ; une répétition (même véhicule, même type, même zone
 * dans les 15 minutes) est gardée sans notification.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GeofenceAlertService implements GeofenceAlertsUseCase {

    public static final String EVENT = "GEOFENCE_ALERT";
    private static final int MAX_LIMIT = 200;

    private final GeofencePlatformPort platform;
    private final GeofenceTrackingPersistencePort store;
    private final FleetZonePersistencePort zones;
    private final AccessScopeService accessScope;
    private final AppNotifier notifier;

    @Override
    public Mono<Boolean> ingest(GeofenceAlert.Remote remote) {
        if (remote == null || remote.remoteAlertId() == null) return Mono.just(false);
        return resolveVehicle(remote)
                .flatMap(store::vehicleContext)
                .flatMap(ctx -> record(remote, ctx))
                .defaultIfEmpty(false);
    }

    @Override
    public Flux<GeofenceAlert> list(UUID actorId, UUID fleetId, UUID vehicleId, boolean unreadOnly,
                                    boolean withDuplicates, int limit) {
        int size = limit <= 0 ? 50 : Math.min(limit, MAX_LIMIT);
        Mono<Void> check = fleetId != null ? accessScope.assertFleetAccess(actorId, fleetId)
                : vehicleId != null ? accessScope.assertVehicleAccess(actorId, vehicleId) : Mono.empty();
        return check.then(accessScope.resolveLocalUserId(actorId))
                .flatMapMany(localId -> store.alertsVisibleTo(localId, fleetId, vehicleId, unreadOnly, withDuplicates, size));
    }

    @Override
    public Mono<Void> markRead(UUID actorId, UUID alertId) {
        return store.findAlert(alertId)
                .switchIfEmpty(Mono.error(GeofenceException.alertNotFound(alertId)))
                .flatMap(a -> accessScope.assertFleetAccess(actorId, a.fleetId())
                        .then(accessScope.resolveLocalUserId(actorId))
                        .flatMap(localId -> store.markRead(a.id(), localId)));
    }

    @Override
    public Mono<Long> markAllRead(UUID actorId, UUID fleetId) {
        Mono<Void> check = fleetId != null ? accessScope.assertFleetAccess(actorId, fleetId) : Mono.empty();
        return check.then(accessScope.resolveLocalUserId(actorId))
                .flatMap(localId -> store.markAllRead(localId, fleetId));
    }

    // ── Interne ───────────────────────────────────────────────────────────────

    /** Par l'identifiant externe (webhook) ou par l'objet distant (lecture de /v1/alertes). */
    private Mono<UUID> resolveVehicle(GeofenceAlert.Remote remote) {
        Optional<UUID> byExternal = remote.externalId() == null ? Optional.empty() : platform.vehicleIdFrom(remote.externalId());
        if (byExternal.isPresent()) return Mono.just(byExternal.get());
        if (remote.objectId() == null) return Mono.empty();
        return store.findLinkByRemoteObject(remote.objectId()).map(GeofenceTrackingPersistencePort.VehicleLink::vehicleId);
    }

    private Mono<Boolean> record(GeofenceAlert.Remote remote, VehicleContext ctx) {
        Kind kind = GeofenceAlert.kindOf(remote, platform.speedParameterName());
        String zoneName = kind == Kind.ZONE_EXIT || kind == Kind.ZONE_ENTRY ? GeofenceAlert.zoneNameOf(remote.message()) : null;
        LocalDateTime occurred = LocalDateTime.ofInstant(
                remote.occurredAt() != null ? remote.occurredAt() : Instant.now(), ZoneId.systemDefault());
        Mono<UUID> zoneId = zoneName == null || ctx.fleetId() == null ? Mono.empty()
                : zones.findByFleet(ctx.fleetId()).filter(z -> z.name().equalsIgnoreCase(zoneName)).next().map(FleetZone::id);
        return Mono.zip(
                        zoneId.map(Optional::of).defaultIfEmpty(Optional.empty()),
                        store.activeTrip(ctx.vehicleId()).map(Optional::of).defaultIfEmpty(Optional.empty()),
                        store.hasSimilarSince(ctx.vehicleId(), kind, zoneName, occurred.minus(GeofenceAlert.DUPLICATE_WINDOW)))
                .flatMap(t -> {
                    boolean duplicate = Boolean.TRUE.equals(t.getT3());
                    GeofenceAlert alert = new GeofenceAlert(UUID.randomUUID(), remote.remoteAlertId(), ctx.vehicleId(),
                            ctx.plate(), ctx.fleetId(), t.getT2().orElse(null), t.getT1().orElse(null), kind, zoneName,
                            remote.severity(), truncate(remote.value(), 120),
                            truncate(GeofenceAlert.frenchMessage(kind, ctx.plate(), zoneName, remote), 500),
                            duplicate, occurred, null);
                    return store.insertAlert(alert).flatMap(inserted -> {
                        if (!Boolean.TRUE.equals(inserted) || duplicate) return Mono.just(Boolean.TRUE.equals(inserted));
                        return notify(alert).thenReturn(true);
                    });
                });
    }

    private Mono<Void> notify(GeofenceAlert a) {
        String title = switch (a.kind()) {
            case ZONE_EXIT -> "Sortie de zone";
            case ZONE_ENTRY -> "Entrée dans une zone";
            case SPEED -> "Excès de vitesse";
            case OTHER -> "Alerte Geofence";
        };
        return notifier.toFleetManager(a.fleetId(), null, title, a.message(), Level.WARNING, EVENT,
                        AppNotifier.refs("alertId", a.id(), "vehicleId", a.vehicleId(), "tripId", a.tripId(), "zoneId", a.zoneId()))
                .onErrorResume(e -> {
                    log.warn("Geofence : notification de l'alerte {} non envoyée : {}", a.id(), e.getMessage());
                    return Mono.empty();
                });
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
