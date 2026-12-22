package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.TripCrewException;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.TripCrewMember;
import com.yowyob.fleet.domain.model.TripCrewRules;
import com.yowyob.fleet.domain.ports.out.AssignmentPersistencePort;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.domain.ports.out.ResourceLockPort;
import com.yowyob.fleet.domain.ports.out.TripCrewPersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;

/**
 * Contrôles de l'équipage, partagés par la gestion de l'équipage, le départ et la modification du trajet.
 * <ul>
 *   <li>second chauffeur : les MÊMES contrôles que le chauffeur principal (même flotte, actif et engageable,
 *       présent sur le créneau, dossier conforme, permis valable pour le véhicule jusqu'à la fin du créneau,
 *       libre sur le créneau) ;</li>
 *   <li>assistant chauffeur de la flotte : même flotte, engageable, présent et libre (pas de permis exigé) ;</li>
 *   <li>libre = ni chauffeur principal, ni équipier d'un autre trajet non terminé, ni en poste sur le créneau.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class TripCrewGuard {

    private final ResourceAvailabilityService availability;
    private final TripR2dbcRepository trips;
    private final AssignmentPersistencePort assignments;
    private final DriverPersistencePort drivers;
    private final TripCrewPersistencePort crew;
    private final ResourceLockPort resourceLock;

    /** Créneau [départ prévu → retour prévu] du trajet. */
    public static LocalDateTime start(TripEntity trip) {
        return ResourceAvailabilityService.slotStart(trip.getStartDate(), trip.getStartTime());
    }

    public static LocalDateTime end(TripEntity trip) {
        return ResourceAvailabilityService.slotEnd(trip.getScheduledReturnDatetime());
    }

    /** Le chauffeur est-il libre sur le créneau (trajets principaux, équipages, postes), hors {@code excludeTripId} ? */
    public Mono<Boolean> isFree(UUID driverId, LocalDateTime start, LocalDateTime end, UUID excludeTripId) {
        LocalDateTime now = LocalDateTime.now();
        return trips.existsOverlappingTripForDriver(driverId, start, end, now, excludeTripId)
                .defaultIfEmpty(false)
                .flatMap(busy -> Boolean.TRUE.equals(busy) ? Mono.just(true)
                        : availability.driverIsCrewOnOverlappingTrip(driverId, start, end, excludeTripId))
                .flatMap(busy -> Boolean.TRUE.equals(busy) ? Mono.just(true)
                        : assignments.findConflictingByDriver(driverId, start, end, null).hasElements())
                .map(busy -> !Boolean.TRUE.equals(busy));
    }

    /** Verrouille le chauffeur jusqu'à la fin de la transaction puis vérifie qu'il est libre. */
    public Mono<Void> assertFree(UUID driverId, String name, LocalDateTime start, LocalDateTime end, UUID excludeTripId) {
        return resourceLock.lock(driverId)
                .then(isFree(driverId, start, end, excludeTripId))
                .flatMap(free -> free ? Mono.<Void>empty() : Mono.<Void>error(TripCrewException.memberBusy(name)));
    }

    /**
     * Qualification d'un chauffeur équipier hors disponibilité : flotte, engageable, présence, et pour un
     * second chauffeur dossier et permis pour ce véhicule. Les erreurs remontent telles quelles.
     */
    public Mono<Void> qualification(UUID actorId, UUID tripFleetId, String role, Driver driver,
                                    UUID vehicleId, LocalDateTime start, LocalDateTime end) {
        if (!Objects.equals(driver.fleetId(), tripFleetId)) {
            return Mono.error(TripCrewException.otherFleet());
        }
        Mono<Void> base = availability.assertDriverEngageable(actorId, driver, TripCrewException::memberInactive)
                .then(availability.assertDriverPresent(driver.userId(), start, end));
        if (!TripCrewRules.CO_DRIVER.equals(role)) return base;
        return base
                .then(availability.assertDriverFileCompliant(driver.userId(), start, end))
                .then(vehicleId != null ? availability.assertDriverLicensed(driver.userId(), vehicleId, start, end) : Mono.empty());
    }

    /** Ajout : qualification puis disponibilité ; les refus sont rendus explicites pour l'équipier nommé. */
    public Mono<Void> assertCanJoin(UUID actorId, TripEntity trip, String role, Driver driver, String name) {
        LocalDateTime start = start(trip);
        LocalDateTime end = end(trip);
        return qualification(actorId, trip.getFleetId(), role, driver, trip.getVehicleId(), start, end)
                .onErrorMap(e -> named(e, name, TripCrewException::memberNotQualified, false))
                .then(assertFree(driver.userId(), name, start, end, trip.getId()));
    }

    /** Places : chauffeur + équipiers + passagers ≤ places du véhicule (si connues). */
    public Mono<Void> assertSeats(UUID vehicleId, UUID tripId, int crewMembers) {
        return Mono.zip(crew.seatCount(vehicleId).map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty()),
                        crew.passengerCount(tripId).defaultIfEmpty(0))
                .flatMap(t -> {
                    try {
                        TripCrewRules.assertSeats(t.getT1().orElse(null), crewMembers, t.getT2());
                        return Mono.<Void>empty();
                    } catch (TripCrewException e) {
                        return Mono.<Void>error(e);
                    }
                });
    }

    /**
     * Au départ réel : chaque chauffeur équipier doit toujours être engageable, présent, libre et, pour le
     * second chauffeur, qualifié pour le véhicule (le permis a pu expirer depuis la planification).
     */
    public Mono<Void> assertReadyToDepart(TripEntity trip, UUID actorId, LocalDateTime start, LocalDateTime end) {
        return crew.findActiveByTrip(trip.getId()).collectList().flatMap(members -> {
            if (members.isEmpty()) return Mono.<Void>empty();
            return Flux.fromIterable(members)
                    .filter(m -> m.driverId() != null)
                    .concatMap(m -> drivers.findById(m.driverId())
                            .switchIfEmpty(Mono.error(TripCrewException.driverNotFound()))
                            .flatMap(d -> qualification(actorId, trip.getFleetId(), m.role(), d, trip.getVehicleId(), start, end))
                            .then(isFree(m.driverId(), start, end, trip.getId())
                                    .flatMap(free -> free ? Mono.<Void>empty()
                                            : Mono.<Void>error(TripCrewException.memberBusy(m.fullName()))))
                            .onErrorMap(e -> named(e, m.fullName(), TripCrewException::departureBlocked, true)))
                    .then(assertSeats(trip.getVehicleId(), trip.getId(), members.size()));
        });
    }

    /**
     * Modification du trajet (véhicule, chauffeur principal, horaire) : le nouveau chauffeur principal ne doit
     * pas être équipier, le second chauffeur doit pouvoir conduire le nouveau véhicule, les places suffire, et
     * les chauffeurs équipiers rester libres et présents sur le nouveau créneau. {@code trip} est l'état AVANT.
     */
    public Mono<Void> assertStillValid(TripEntity trip, UUID actorId, UUID nextVehicleId, UUID nextDriverId,
                                       LocalDateTime start, LocalDateTime end) {
        return crew.findActiveByTrip(trip.getId()).collectList().flatMap(members -> {
            if (members.isEmpty()) return Mono.<Void>empty();
            if (members.stream().anyMatch(m -> nextDriverId != null && nextDriverId.equals(m.driverId()))) {
                return Mono.<Void>error(TripCrewException.alreadyOnTrip());
            }
            boolean vehicleChanged = !Objects.equals(nextVehicleId, trip.getVehicleId());
            boolean slotChanged = !start.equals(start(trip)) || !end.equals(end(trip));
            if (!vehicleChanged && !slotChanged) return Mono.<Void>empty();
            List<TripCrewMember> drivingMembers = members.stream().filter(m -> m.driverId() != null).toList();
            Mono<Void> perMember = Flux.fromIterable(drivingMembers)
                    .concatMap(m -> drivers.findById(m.driverId())
                            .switchIfEmpty(Mono.error(TripCrewException.driverNotFound()))
                            .flatMap(d -> qualification(actorId, trip.getFleetId(), m.role(), d, nextVehicleId, start, end))
                            .onErrorMap(e -> named(e, m.fullName(), TripCrewException::memberNotQualified, false))
                            .then(slotChanged ? assertFree(m.driverId(), m.fullName(), start, end, trip.getId()) : Mono.empty()))
                    .then();
            return perMember.then(vehicleChanged ? assertSeats(nextVehicleId, trip.getId(), members.size()) : Mono.empty());
        });
    }

    /**
     * Une erreur métier d'un contrôle commun (permis, absence, dossier...) devient une erreur d'équipage qui
     * nomme la personne. Les erreurs d'équipage passent telles quelles, sauf au départ ({@code wrapCrewErrors}).
     */
    static Throwable named(Throwable e, String name, BiFunction<String, String, TripCrewException> wrap,
                           boolean wrapCrewErrors) {
        if (e instanceof TripCrewException && !wrapCrewErrors) return e;
        if (e instanceof DomainException domain) return wrap.apply(name, domain.getMessage());
        return e;
    }
}
