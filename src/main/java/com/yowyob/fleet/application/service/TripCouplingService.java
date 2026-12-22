package com.yowyob.fleet.application.service;

import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.TripCouplingException;
import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.model.TripCouplingRules;
import com.yowyob.fleet.domain.model.TripCrewRules;
import com.yowyob.fleet.domain.model.VehicleLifecycle;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleTypeEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleTypeR2dbcRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Attelage d'une remorque au trajet.
 *
 * Une remorque ne roule jamais seule : elle est attelée au véhicule du trajet, qui doit être un camion
 * ou un tracteur routier (un pickup pour une remorque légère). Le gestionnaire attelle ou dételle la remorque tant que le trajet est planifié.
 * La remorque passe les mêmes contrôles qu'un véhicule (flotte, état, pièces à jour, créneau libre) et
 * le chauffeur principal comme le second chauffeur doivent avoir le permis de la remorque (E, ou B
 * pour une remorque légère). La remorque part et revient
 * avec le trajet (ON_TRIP au départ, AVAILABLE au retour ou à l'annulation).
 *
 * Les méthodes « hook » sont appelées par TripService (création, modification, départ, retour).
 */
@Service
@RequiredArgsConstructor
public class TripCouplingService {

    private final TripR2dbcRepository trips;
    private final VehicleLocalR2dbcRepository vehicles;
    private final VehicleTypeR2dbcRepository types;
    private final ResourceAvailabilityService availability;
    private final AccessScopeService accessScope;
    private final DatabaseClient db;
    private final IntegrationEventRecorder events;
    private final TripNotifier notifier;

    /** Équipage (second chauffeur) : injecté à part, absent des tests unitaires. */
    private TripCrewService crew;

    @Autowired(required = false)
    void setCrew(@Lazy TripCrewService crew) {
        this.crew = crew;
    }

    public record TrailerView(UUID id, String plate, String brand, String model, String status) {}

    /** État de l'attelage d'un trajet : la remorque attelée, et si le véhicule peut en tracter une. */
    public record CouplingView(UUID tripId, String tripStatus, String vehicleTypeCode, boolean canTow,
                               boolean editable, TrailerView trailer) {}

    /** Remorque de la flotte proposée à l'attelage ; {@code blocker} explique pourquoi elle ne peut pas l'être. */
    public record Candidate(TrailerView trailer, boolean available, String blocker) {}

    // ── Lecture ──────────────────────────────────────────────────────────────

    public Mono<CouplingView> get(UUID tripId, UUID actorId) {
        return trip(tripId).flatMap(trip -> readAccess(trip, actorId).then(view(trip)));
    }

    /** Remorques de la flotte du trajet, disponibles ou non sur son créneau. */
    public Flux<Candidate> candidates(UUID tripId, UUID actorId) {
        return trip(tripId).flatMapMany(trip -> accessScope.assertTripFleetAccess(actorId, trip.getFleetId())
                .thenMany(trailersOfFleet(trip.getFleetId()))
                .concatMap(trailer -> check(trip, trailer, trip.getVehicleId(), trip.getDriverId(), start(trip), end(trip))
                        .thenReturn(new Candidate(toView(trailer), true, null))
                        .onErrorResume(DomainException.class,
                                e -> Mono.just(new Candidate(toView(trailer), false, e.getMessage())))));
    }

    // ── Atteler, dételer ─────────────────────────────────────────────────────

    @Transactional
    public Mono<CouplingView> attach(UUID tripId, UUID actorId, UUID trailerId) {
        if (trailerId == null) return Mono.error(TripCouplingException.trailerNotFound());
        return trip(tripId).flatMap(trip -> accessScope.assertTripFleetAccess(actorId, trip.getFleetId())
                .then(Mono.defer(() -> {
                    if (!"SCHEDULED".equals(trip.getStatus())) return Mono.error(TripCouplingException.notEditable());
                    if (trailerId.equals(trip.getTrailerId())) return view(trip);
                    return vehicles.findById(trailerId)
                            .filter(v -> v.getDeletedAt() == null)
                            .switchIfEmpty(Mono.error(TripCouplingException.trailerNotFound()))
                            .flatMap(trailer -> check(trip, trailer, trip.getVehicleId(), trip.getDriverId(),
                                            start(trip), end(trip))
                                    .then(setTrailer(trip, trailerId))
                                    // Pas de message par trajet pendant une répétition (résumé unique).
                                    .then(TripNotifier.silenced().flatMap(silent -> silent ? Mono.<Void>empty()
                                            : notifier.updated(trip, actorId,
                                                    List.of("remorque attelée : " + trailer.getLicensePlate()))))
                                    .then(Mono.defer(() -> view(trip))));
                })));
    }

    @Transactional
    public Mono<CouplingView> detach(UUID tripId, UUID actorId) {
        return trip(tripId).flatMap(trip -> accessScope.assertTripFleetAccess(actorId, trip.getFleetId())
                .then(Mono.defer(() -> {
                    if (trip.getTrailerId() == null) return view(trip);
                    if (!"SCHEDULED".equals(trip.getStatus())) return Mono.error(TripCouplingException.notEditable());
                    return vehicles.findById(trip.getTrailerId())
                            .map(VehicleLocalEntity::getLicensePlate).defaultIfEmpty("")
                            .flatMap(plate -> setTrailer(trip, null)
                                    .then(notifier.updated(trip, actorId, List.of("remorque dételée"
                                            + (plate.isEmpty() ? "" : " : " + plate)))))
                            .then(Mono.defer(() -> view(trip)));
                })));
    }

    // ── Hooks du cycle de vie du trajet (TripService) ──────────────────────

    /** Une remorque n'est jamais le véhicule d'un trajet. */
    public Mono<Void> assertCanBeTripVehicle(UUID vehicleId) {
        return typeOf(vehicleId).flatMap(type -> TripCouplingRules.isTrailer(type.getCode())
                ? Mono.<Void>error(TripCouplingException.trailerAsMainVehicle())
                : Mono.<Void>empty());
    }

    /** Véhicule, chauffeur ou créneau modifiés sur un trajet avec remorque : l'ensemble doit rester valable. */
    public Mono<Void> beforeChange(TripEntity trip, UUID nextVehicleId, UUID nextDriverId,
                                   LocalDateTime start, LocalDateTime end) {
        if (trip.getTrailerId() == null) return Mono.empty();
        return vehicles.findById(trip.getTrailerId())
                .flatMap(trailer -> check(trip, trailer, nextVehicleId, nextDriverId, start, end)
                        .onErrorMap(e -> e instanceof TripCouplingException c
                                        && ("CPL_1004".equals(c.getBusinessCode()) || "CPL_1012".equals(c.getBusinessCode())),
                                e -> TripCouplingException.newVehicleCannotTow()));
    }

    /** Au départ : la remorque attelée est toujours disponible, en règle, et ses chauffeurs ont le permis E. */
    public Mono<Void> beforeDeparture(TripEntity trip, LocalDateTime start, LocalDateTime end) {
        if (trip.getTrailerId() == null) return Mono.empty();
        return vehicles.findById(trip.getTrailerId())
                .filter(v -> v.getDeletedAt() == null)
                .switchIfEmpty(Mono.error(TripCouplingException.trailerNotFound()))
                .flatMap(trailer -> inProgressElsewhere(trailer.getId(), trip.getId())
                        .flatMap(busy -> Boolean.TRUE.equals(busy)
                                ? Mono.<Void>error(TripCouplingException.trailerOccupied())
                                : check(trip, trailer, trip.getVehicleId(), trip.getDriverId(), start, end)));
    }

    /** Le trajet est parti : la remorque part avec lui. */
    public Mono<Void> departed(TripEntity trip) {
        if (trip.getTrailerId() == null) return Mono.empty();
        return vehicles.findById(trip.getTrailerId())
                .filter(v -> !VehicleLifecycle.ON_TRIP.equals(v.getStatus()))
                .flatMap(v -> {
                    String before = v.getStatus();
                    v.setStatus(VehicleLifecycle.ON_TRIP);
                    v.setNew(false);
                    return vehicles.save(v)
                            .then(events.vehicleStatusChanged(v.getId(), before, VehicleLifecycle.ON_TRIP,
                                    "mission:" + trip.getId()));
                });
    }

    /** Le trajet est rentré ou annulé : la remorque est libérée (sauf si un autre trajet en cours la tracte). */
    public Mono<Void> released(TripEntity trip) {
        if (trip.getTrailerId() == null) return Mono.empty();
        return inProgressElsewhere(trip.getTrailerId(), trip.getId())
                .filter(busy -> !Boolean.TRUE.equals(busy))
                .flatMap(free -> vehicles.findById(trip.getTrailerId()))
                .filter(v -> VehicleLifecycle.ON_TRIP.equals(v.getStatus()))
                .flatMap(v -> {
                    v.setStatus(VehicleLifecycle.AVAILABLE);
                    v.setNew(false);
                    return vehicles.save(v)
                            .then(events.vehicleStatusChanged(v.getId(), VehicleLifecycle.ON_TRIP,
                                    VehicleLifecycle.AVAILABLE, "mission:" + trip.getId()));
                });
    }

    /** Type de véhicule (code) d'un véhicule, pour la check-list. Vide si inconnu. */
    public Mono<String> vehicleTypeCode(UUID vehicleId) {
        return typeOf(vehicleId).map(VehicleTypeEntity::getCode);
    }

    // ── Contrôles ────────────────────────────────────────────────────────────

    /**
     * L'ensemble véhicule + remorque peut-il rouler sur ce créneau ? Véhicule tracteur, remorque de la
     * flotte, disponible, en règle et libre ; permis E du chauffeur principal et du second chauffeur.
     */
    private Mono<Void> check(TripEntity trip, VehicleLocalEntity trailer, UUID vehicleId, UUID driverId,
                             LocalDateTime start, LocalDateTime end) {
        return Mono.zip(typeOf(trailer.getId()).map(VehicleTypeEntity::getCode).defaultIfEmpty(""),
                        typeOf(vehicleId).defaultIfEmpty(new VehicleTypeEntity()))
                .flatMap(t -> {
                    if (!TripCouplingRules.isTrailer(t.getT1())) return Mono.<Void>error(TripCouplingException.notATrailer());
                    VehicleTypeEntity towing = t.getT2();
                    if (!TripCouplingRules.canTow(towing.getCode())) {
                        return Mono.<Void>error(TripCouplingException.cannotTow(
                                towing.getLabel() != null ? towing.getLabel() : "type inconnu"));
                    }
                    if (!TripCouplingRules.canTow(towing.getCode(), t.getT1())) {
                        return Mono.<Void>error(TripCouplingException.lightTrailerOnly());
                    }
                    if (!Objects.equals(trailer.getFleetId(), trip.getFleetId())) {
                        return Mono.<Void>error(TripCouplingException.otherFleet());
                    }
                    if (!VehicleLifecycle.isDispatchable(trailer.getStatus())) {
                        return Mono.<Void>error(TripCouplingException.trailerUnavailable(trailer.getStatus()));
                    }
                    return busyOn(trailer.getId(), trip.getId(), start, end)
                            .flatMap(code -> Mono.<Void>error(TripCouplingException.trailerBusy(code)))
                            .then(availability.assertVehicleCompliant(trailer.getId(), start, end))
                            .then(driverId == null ? Mono.<Void>empty()
                                    : availability.assertDriverLicensed(driverId, trailer.getId(), start, end))
                            .then(coDrivers(trip, trailer.getId(), start, end));
                });
    }

    private Mono<Void> coDrivers(TripEntity trip, UUID trailerId, LocalDateTime start, LocalDateTime end) {
        if (crew == null) return Mono.empty();
        return crew.activeMembers(trip.getId())
                .filter(m -> TripCrewRules.CO_DRIVER.equals(m.role()) && m.driverId() != null)
                .concatMap(m -> availability.assertDriverLicensed(m.driverId(), trailerId, start, end)
                        .onErrorMap(DomainException.class, e -> TripCouplingException.coDriverNotQualified(
                                m.fullName() != null ? m.fullName() : "", lower(e.getMessage()))))
                .then();
    }

    /** Code d'un autre trajet non terminé qui engage la remorque sur ce créneau (attelée ou en véhicule). */
    private Mono<String> busyOn(UUID trailerId, UUID tripId, LocalDateTime start, LocalDateTime end) {
        return db.sql("SELECT t.trip_code FROM fleet.trips t WHERE (t.trailer_id = :trailer OR t.vehicle_id = :trailer) AND "
                        + TripR2dbcRepository.OPEN_TRIP + "AND " + TripR2dbcRepository.SLOT_START + " < :slotEnd AND "
                        + TripR2dbcRepository.SLOT_END + " > :slotStart LIMIT 1")
                .bind("trailer", trailerId)
                .bind("excludeTripId", tripId)
                .bind("slotStart", start)
                .bind("slotEnd", end)
                .bind("now", LocalDateTime.now())
                .map((row, meta) -> String.valueOf(row.get("trip_code", String.class)))
                .first();
    }

    private Mono<Boolean> inProgressElsewhere(UUID trailerId, UUID tripId) {
        return db.sql("""
                        SELECT COUNT(*) > 0 AS busy FROM fleet.trips t
                        WHERE (t.trailer_id = :trailer OR t.vehicle_id = :trailer) AND t.deleted_at IS NULL
                          AND t.status IN ('DEPARTED', 'ARRIVED') AND t.id <> :trip
                        """)
                .bind("trailer", trailerId)
                .bind("trip", tripId)
                .map((row, meta) -> Boolean.TRUE.equals(row.get("busy", Boolean.class)))
                .one()
                .defaultIfEmpty(false);
    }

    // ── Outils ───────────────────────────────────────────────────────────────

    private Mono<TripEntity> trip(UUID tripId) {
        return trips.findById(tripId).switchIfEmpty(Mono.error(TripException.notFound(tripId)));
    }

    /** Chauffeur du trajet, équipier ou gestionnaire de sa flotte. */
    private Mono<Void> readAccess(TripEntity trip, UUID actorId) {
        return accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId).flatMap(localId -> {
            if (localId.equals(trip.getDriverId()) || actorId.equals(trip.getDriverId())) return Mono.<Void>empty();
            Mono<Boolean> isCrew = crew == null ? Mono.just(false)
                    : crew.activeMembers(trip.getId()).any(m -> localId.equals(m.driverId()) || actorId.equals(m.driverId()));
            return isCrew.flatMap(member -> member ? Mono.<Void>empty()
                    : accessScope.assertTripFleetAccess(actorId, trip.getFleetId()));
        });
    }

    private Mono<Void> setTrailer(TripEntity trip, UUID trailerId) {
        var sql = db.sql("UPDATE fleet.trips SET trailer_id = :trailer WHERE id = :id").bind("id", trip.getId());
        sql = trailerId == null ? sql.bindNull("trailer", UUID.class) : sql.bind("trailer", trailerId);
        return sql.fetch().rowsUpdated().doOnNext(n -> trip.setTrailerId(trailerId)).then();
    }

    private Mono<CouplingView> view(TripEntity trip) {
        Mono<String> typeCode = typeOf(trip.getVehicleId()).map(VehicleTypeEntity::getCode).defaultIfEmpty("");
        Mono<java.util.Optional<TrailerView>> trailer = trip.getTrailerId() == null
                ? Mono.just(java.util.Optional.empty())
                : vehicles.findById(trip.getTrailerId()).map(v -> java.util.Optional.of(toView(v)))
                        .defaultIfEmpty(java.util.Optional.empty());
        return Mono.zip(typeCode, trailer).map(t -> new CouplingView(trip.getId(), trip.getStatus(),
                t.getT1().isEmpty() ? null : t.getT1(), TripCouplingRules.canTow(t.getT1()),
                "SCHEDULED".equals(trip.getStatus()), t.getT2().orElse(null)));
    }

    private Flux<VehicleLocalEntity> trailersOfFleet(UUID fleetId) {
        return db.sql("""
                        SELECT v.id FROM fleet.vehicles v JOIN fleet.vehicle_types vt ON vt.id = v.vehicle_type_id
                        WHERE v.fleet_id = :fleet AND v.deleted_at IS NULL AND UPPER(vt.code) IN ('TRAILER', 'LIGHT_TRAILER')
                          AND (v.status IS NULL OR v.status <> 'RETIRED')
                        ORDER BY v.license_plate
                        """)
                .bind("fleet", fleetId)
                .map((row, meta) -> row.get("id", UUID.class))
                .all()
                .concatMap(vehicles::findById);
    }

    private Mono<VehicleTypeEntity> typeOf(UUID vehicleId) {
        if (vehicleId == null) return Mono.empty();
        return vehicles.findById(vehicleId)
                .filter(v -> v.getVehicleTypeId() != null)
                .flatMap(v -> types.findById(v.getVehicleTypeId()));
    }

    private static TrailerView toView(VehicleLocalEntity v) {
        return new TrailerView(v.getId(), v.getLicensePlate(), v.getBrand(), v.getModel(), v.getStatus());
    }

    private static LocalDateTime start(TripEntity trip) {
        return ResourceAvailabilityService.slotStart(trip.getStartDate(), trip.getStartTime());
    }

    private static LocalDateTime end(TripEntity trip) {
        return ResourceAvailabilityService.slotEnd(trip.getScheduledReturnDatetime());
    }

    private static String lower(String message) {
        if (message == null || message.isEmpty()) return "";
        return Character.toLowerCase(message.charAt(0)) + message.substring(1);
    }
}
