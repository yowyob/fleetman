package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.TripCrewException;
import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.Trip;
import com.yowyob.fleet.domain.model.TripCrewMember;
import com.yowyob.fleet.domain.model.TripCrewRules;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.domain.ports.out.TripCrewPersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Équipage d'un trajet : second chauffeur (CO_DRIVER) et assistants, en plus du chauffeur principal.
 * Composition par le gestionnaire de la flotte ; lecture par le gestionnaire, le chauffeur principal et les
 * équipiers ; trajets d'un chauffeur équipier (application mobile).
 */
@Service
@RequiredArgsConstructor
public class TripCrewService {

    public static final int MAX_SUMMARY_TRIPS = 300;

    public record AddCommand(String role, UUID driverId, String fullName, String phone) {}

    /** Chauffeur de la flotte libre sur le créneau ; {@code canCoDrive} : il peut aussi être second chauffeur. */
    public record Candidate(UUID driverId, String fullName, String phone, boolean canCoDrive, String coDriveBlocker) {}

    /** Requête de candidats : par trajet existant, ou par créneau (formulaire de planification). */
    public record CandidateQuery(UUID tripId, UUID fleetId, UUID vehicleId, UUID driverId,
                                 LocalDateTime start, LocalDateTime end) {}

    /** Trajet où le chauffeur connecté est équipier. */
    public record CrewTrip(String role, UUID memberId, Trip trip) {}

    public record TripCrewSummary(UUID tripId, List<TripCrewMember> members) {}

    private final TripR2dbcRepository trips;
    private final VehicleLocalR2dbcRepository vehicles;
    private final DriverPersistencePort drivers;
    private final TripCrewPersistencePort crew;
    private final TripCrewGuard guard;
    private final TripCrewNotifier notifier;
    private final AccessScopeService accessScope;
    private final ResourceAvailabilityService availability;
    private final ManageTripUseCase tripUseCase;

    // ── Lecture ──────────────────────────────────────────────────────────────

    /** Équipage du trajet (avec les retraits si {@code history}) : gestionnaire, chauffeur principal ou équipier. */
    public Flux<TripCrewMember> list(UUID tripId, UUID actorId, boolean history) {
        return trip(tripId)
                .flatMap(trip -> assertCanRead(actorId, trip))
                .flatMapMany(trip -> history ? crew.findAllByTrip(tripId) : crew.findActiveByTrip(tripId));
    }

    /**
     * Équipiers actifs d'un trajet, sans contrôle d'accès : réservé aux services qui ont déjà vérifié
     * l'accès au trajet (trame des trajets répétés).
     */
    public Flux<TripCrewMember> activeMembers(UUID tripId) {
        return crew.findActiveByTrip(tripId);
    }

    /** Équipages actuels de plusieurs trajets (liste des trajets), limités aux flottes accessibles. */
    public Flux<TripCrewSummary> summary(UUID actorId, List<UUID> tripIds) {
        if (tripIds == null || tripIds.isEmpty()) return Flux.empty();
        if (tripIds.size() > MAX_SUMMARY_TRIPS) return Flux.error(TripCrewException.tooManyTrips(MAX_SUMMARY_TRIPS));
        return trips.findAllById(Set.copyOf(tripIds)).collectList().flatMapMany(found -> {
            Set<UUID> fleets = found.stream().map(TripEntity::getFleetId).filter(java.util.Objects::nonNull)
                    .collect(Collectors.toSet());
            return Flux.fromIterable(fleets)
                    .concatMap(f -> accessScope.assertTripFleetAccess(actorId, f).thenReturn(f).onErrorResume(e -> Mono.empty()))
                    .collect(Collectors.toSet())
                    .flatMapMany(allowed -> {
                        List<UUID> visible = found.stream().filter(t -> allowed.contains(t.getFleetId()))
                                .map(TripEntity::getId).toList();
                        return crew.findActiveByTrips(visible).collectList().flatMapMany(rows -> {
                            Map<UUID, List<TripCrewMember>> byTrip = new LinkedHashMap<>();
                            rows.forEach(r -> byTrip.computeIfAbsent(r.tripId(), k -> new java.util.ArrayList<>()).add(r));
                            return Flux.fromIterable(byTrip.entrySet())
                                    .map(e -> new TripCrewSummary(e.getKey(), e.getValue()));
                        });
                    });
        });
    }

    /** Trajets du chauffeur connecté en tant qu'équipier (à venir, en cours, terminés), avec son rôle. */
    public Flux<CrewTrip> myCrewTrips(UUID actorId) {
        return accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId)
                .flatMapMany(crew::findActiveByDriver)
                .take(200)
                .concatMap(m -> tripUseCase.getTripById(m.tripId())
                        .flatMap(this::withPlate)
                        .map(t -> new CrewTrip(m.role(), m.id(), t))
                        .onErrorResume(e -> Mono.empty()));
    }

    /**
     * Chauffeurs de la flotte libres sur le créneau, sans le chauffeur principal ni les équipiers actuels.
     * Chacun est signalé s'il peut aussi être second chauffeur (dossier conforme, permis pour le véhicule).
     */
    public Flux<Candidate> candidates(UUID actorId, CandidateQuery q) {
        Mono<CandidateQuery> resolved;
        if (q.tripId() != null) {
            resolved = trip(q.tripId())
                    .flatMap(t -> accessScope.assertTripFleetAccess(actorId, t.getFleetId())
                            .then(crew.findActiveByTrip(t.getId()).collectList())
                            .map(current -> new CandidateQuery(t.getId(), t.getFleetId(), t.getVehicleId(), t.getDriverId(),
                                    TripCrewGuard.start(t), TripCrewGuard.end(t))));
        } else {
            if (q.start() == null || q.end() == null || !q.end().isAfter(q.start())) {
                return Flux.error(TripException.invalidSchedule());
            }
            Mono<UUID> fleet = q.fleetId() != null ? Mono.just(q.fleetId())
                    : q.vehicleId() != null ? vehicles.findById(q.vehicleId()).mapNotNull(v -> v.getFleetId())
                    : Mono.empty();
            resolved = fleet.switchIfEmpty(Mono.error(TripCrewException.otherFleet()))
                    .flatMap(f -> accessScope.assertTripFleetAccess(actorId, f)
                            .thenReturn(new CandidateQuery(null, f, q.vehicleId(), q.driverId(), q.start(), q.end())));
        }
        return resolved.flatMapMany(rq -> (rq.tripId() != null ? crew.findActiveByTrip(rq.tripId()).collectList()
                        : Mono.just(List.<TripCrewMember>of()))
                .flatMapMany(current -> {
                    Set<UUID> taken = current.stream().map(TripCrewMember::driverId).filter(java.util.Objects::nonNull)
                            .collect(Collectors.toSet());
                    if (rq.driverId() != null) taken.add(rq.driverId());
                    return drivers.findAllByFleetId(rq.fleetId())
                            .filter(d -> "ACTIVE".equals(d.status()) && !taken.contains(d.userId()))
                            .concatMap(d -> candidate(actorId, d, rq));
                }))
                .sort(Comparator.comparing(c -> c.fullName().toLowerCase(java.util.Locale.ROOT)));
    }

    private Mono<Candidate> candidate(UUID actorId, Driver d, CandidateQuery q) {
        Mono<Boolean> usable = passes(availability.assertDriverEngageable(actorId, d, TripCrewException::memberInactive)
                        .then(availability.assertDriverPresent(d.userId(), q.start(), q.end())))
                .flatMap(ok -> ok ? guard.isFree(d.userId(), q.start(), q.end(), q.tripId()) : Mono.just(false));
        return usable.flatMap(ok -> {
            if (!ok) return Mono.<Candidate>empty();
            Mono<String> blocker = availability.assertDriverFileCompliant(d.userId(), q.start(), q.end())
                    .then(q.vehicleId() != null ? availability.assertDriverLicensed(d.userId(), q.vehicleId(), q.start(), q.end())
                            : Mono.empty())
                    .thenReturn("")
                    .onErrorResume(e -> Mono.just(e.getMessage() != null ? e.getMessage() : "non qualifié"));
            return Mono.zip(blocker, crew.identity(d.userId()).defaultIfEmpty(new TripCrewPersistencePort.Identity("Chauffeur", null)))
                    .map(t -> new Candidate(d.userId(), t.getT2().fullName(), t.getT2().phone(), t.getT1().isEmpty(),
                            t.getT1().isEmpty() ? null : t.getT1()));
        });
    }

    // ── Composition (gestionnaire) ───────────────────────────────────────────

    @Transactional
    public Mono<TripCrewMember> add(UUID tripId, UUID actorId, AddCommand cmd) {
        String role;
        try {
            role = TripCrewRules.normalizeRole(cmd.role());
        } catch (TripCrewException e) {
            return Mono.error(e);
        }
        return trip(tripId)
                .flatMap(trip -> accessScope.assertTripFleetAccess(actorId, trip.getFleetId()).thenReturn(trip))
                .flatMap(trip -> {
                    if (!TripCrewRules.canAdd(trip.getStatus())) return Mono.error(TripCrewException.notEditable());
                    return availability.assertFleetOperable(trip.getFleetId())
                            .then(crew.findActiveByTrip(tripId).collectList())
                            .flatMap(current -> {
                                try {
                                    TripCrewRules.assertCanJoin(current, role, cmd.driverId(), trip.getDriverId());
                                } catch (TripCrewException e) {
                                    return Mono.error(e);
                                }
                                Mono<TripCrewMember> member = cmd.driverId() != null
                                        ? driverMember(actorId, trip, role, cmd.driverId())
                                        : externalMember(trip, role, cmd, actorId);
                                return member.flatMap(m -> guard.assertSeats(trip.getVehicleId(), tripId, current.size() + 1)
                                        .then(crew.insert(m)))
                                        .flatMap(saved -> notifier.added(trip, saved, actorId).thenReturn(saved));
                            });
                });
    }

    private Mono<TripCrewMember> driverMember(UUID actorId, TripEntity trip, String role, UUID driverId) {
        return drivers.findById(driverId)
                .switchIfEmpty(Mono.error(TripCrewException.driverNotFound()))
                .flatMap(driver -> crew.identity(driverId)
                        .defaultIfEmpty(new TripCrewPersistencePort.Identity("Chauffeur", null))
                        .flatMap(id -> guard.assertCanJoin(actorId, trip, role, driver, id.fullName())
                                .thenReturn(newMember(trip, role, driverId, id.fullName(), id.phone(), actorId))));
    }

    private Mono<TripCrewMember> externalMember(TripEntity trip, String role, AddCommand cmd, UUID actorId) {
        try {
            String name = TripCrewRules.externalName(cmd.fullName());
            String phone = TripCrewRules.externalPhone(cmd.phone());
            return Mono.just(newMember(trip, role, null, name, phone, actorId));
        } catch (TripCrewException e) {
            return Mono.error(e);
        }
    }

    private static TripCrewMember newMember(TripEntity trip, String role, UUID driverId, String name, String phone, UUID actor) {
        return new TripCrewMember(UUID.randomUUID(), trip.getId(), role, driverId, name, phone, actor,
                LocalDateTime.now().withNano(0), null, null, null);
    }

    /** Retrait d'un équipier : libre avant le départ, motivé pendant le trajet ; la ligne reste pour l'historique. */
    @Transactional
    public Mono<Void> remove(UUID tripId, UUID memberId, UUID actorId, String reason) {
        String why = TripCrewRules.reason(reason);
        return trip(tripId)
                .flatMap(trip -> accessScope.assertTripFleetAccess(actorId, trip.getFleetId()).thenReturn(trip))
                .flatMap(trip -> {
                    try {
                        TripCrewRules.assertRemovable(trip.getStatus(), why);
                    } catch (TripCrewException e) {
                        return Mono.error(e);
                    }
                    return crew.findActiveByTrip(tripId)
                            .filter(m -> m.id().equals(memberId))
                            .next()
                            .switchIfEmpty(Mono.error(TripCrewException.memberNotFound()))
                            .flatMap(m -> crew.markRemoved(tripId, memberId, actorId, why, LocalDateTime.now().withNano(0))
                                    .flatMap(done -> done ? notifier.removed(trip, m, actorId, why)
                                            : Mono.<Void>error(TripCrewException.memberNotFound())));
                });
    }

    // ── Outils ───────────────────────────────────────────────────────────────

    private Mono<TripEntity> trip(UUID tripId) {
        return trips.findById(tripId)
                .switchIfEmpty(Mono.error(TripException.notFound(tripId)));
    }

    private Mono<TripEntity> assertCanRead(UUID actorId, TripEntity trip) {
        return accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId).flatMap(localId -> {
            if (localId.equals(trip.getDriverId()) || actorId.equals(trip.getDriverId())) return Mono.just(trip);
            return crew.isActiveMember(trip.getId(), localId, false).flatMap(member -> member
                    ? Mono.just(trip)
                    : accessScope.assertTripFleetAccess(actorId, trip.getFleetId()).thenReturn(trip)
                            .onErrorMap(e -> !(e instanceof TripCrewException), e -> TripCrewException.forbidden()));
        });
    }

    private Mono<Trip> withPlate(Trip trip) {
        if (trip.getVehicleId() == null) return Mono.just(trip);
        return vehicles.findById(trip.getVehicleId())
                .doOnNext(v -> trip.setVehiclePlate(v.getLicensePlate()))
                .thenReturn(trip);
    }

    private static Mono<Boolean> passes(Mono<Void> check) {
        return check.thenReturn(true).onErrorReturn(false);
    }
}
