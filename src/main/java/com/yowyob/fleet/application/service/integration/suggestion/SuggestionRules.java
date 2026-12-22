package com.yowyob.fleet.application.service.integration.suggestion;

import com.yowyob.fleet.application.service.ResourceAvailabilityService;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.model.VehicleLifecycle;
import com.yowyob.fleet.domain.ports.out.AssignmentPersistencePort;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Vérifie une suggestion de réaffectation avec les règles que {@code TripService} applique lors d'un
 * changement de véhicule ou de chauffeur (PATCH /api/v1/trips/{id}/vehicle et /driver), mais règle
 * par règle : chacune produit {@code { rule, passed, code }} au lieu de s'arrêter à la première erreur.
 *
 * <p>Les règles elles-mêmes viennent de {@link ResourceAvailabilityService} (conformité, permis,
 * absences, dossier, même flotte, chauffeur engageable) ; les chevauchements utilisent les mêmes requêtes
 * que {@code assertTripSlotFree} (trajets en excluant la mission elle-même, postes du binôme), séparées
 * pour savoir si c'est le véhicule ou le chauffeur qui est pris. Aucun verrou n'est pris ici : rien
 * n'est engagé, l'application de la suggestion revérifie tout sous verrou.
 *
 * <p>Mission déjà partie (DEPARTED, ARRIVED) : {@code TripService} accepte encore un autre chauffeur
 * (relève en route) ou un autre véhicule (remplacement, qui fait reprendre une mission interrompue).
 * La ressource proposée ne doit alors être engagée sur aucun autre trajet en cours (TRP_002 / TRP_003).
 */
@Component
@RequiredArgsConstructor
public class SuggestionRules {

    public static final String MISSION_OPEN = "MISSION_OPEN";
    public static final String SAME_FLEET = "SAME_FLEET";
    public static final String VEHICLE_DISPATCHABLE = "VEHICLE_DISPATCHABLE";
    public static final String DRIVER_ACTIVE = "DRIVER_ACTIVE";
    public static final String VEHICLE_COMPLIANT = "VEHICLE_COMPLIANT";
    public static final String LICENCE_CATEGORY = "LICENCE_CATEGORY";
    public static final String VEHICLE_FREE = "VEHICLE_FREE";
    public static final String DRIVER_FREE = "DRIVER_FREE";
    public static final String DRIVER_PRESENT = "DRIVER_PRESENT";
    public static final String DRIVER_FILE_COMPLIANT = "DRIVER_FILE_COMPLIANT";

    /** Résultat d'une règle (forme du contrat : rule, passed, code). */
    public record Check(String rule, boolean passed, String code) {
        public static Check ok(String rule) {
            return new Check(rule, true, null);
        }

        public static Check failed(String rule, String code) {
            return new Check(rule, false, code);
        }
    }

    /** Mission (trajet) telle qu'elle est au moment de la vérification. */
    public record Mission(UUID id, String code, UUID fleetId, UUID companyId, UUID vehicleId, UUID driverId,
                          String status, LocalDate startDate, LocalTime startTime, LocalDateTime scheduledReturn) {

        /** Statuts dont {@code TripService} accepte encore un changement de ressources. */
        public boolean open() {
            return "SCHEDULED".equals(status) || inProgress();
        }

        public boolean inProgress() {
            return "DEPARTED".equals(status) || "ARRIVED".equals(status);
        }

        public LocalDateTime slotStart() {
            return ResourceAvailabilityService.slotStart(startDate, startTime);
        }

        public LocalDateTime slotEnd() {
            return ResourceAvailabilityService.slotEnd(scheduledReturn);
        }
    }

    private final ResourceAvailabilityService availability;
    private final TripR2dbcRepository trips;
    private final AssignmentPersistencePort assignments;
    private final VehicleLocalR2dbcRepository vehicles;
    private final DriverPersistencePort drivers;

    /**
     * Vérifie l'équipage qui résulterait de la suggestion (ressource proposée, sinon celle déjà prévue).
     * Une mission close ne produit que l'échec de MISSION_OPEN : les autres règles n'ont plus de sens.
     */
    public Mono<List<Check>> evaluate(Mission m, UUID suggestedVehicleId, UUID suggestedDriverId) {
        String closedCode = TripException.tripNotModifiable().getBusinessCode();
        if (!m.open()) return Mono.just(List.of(Check.failed(MISSION_OPEN, closedCode)));
        UUID vehicle = suggestedVehicleId != null ? suggestedVehicleId : m.vehicleId();
        UUID driver = suggestedDriverId != null ? suggestedDriverId : m.driverId();
        boolean vehicleChanged = !Objects.equals(vehicle, m.vehicleId());
        boolean driverChanged = !Objects.equals(driver, m.driverId());
        LocalDateTime start = m.slotStart();
        LocalDateTime end = m.slotEnd();

        List<Mono<Check>> checks = new ArrayList<>();
        checks.add(Mono.just(Check.ok(MISSION_OPEN)));
        checks.add(rule(SAME_FLEET, () -> vehicleInMissionFleet(m, vehicle, vehicleChanged)
                .then(availability.assertSameFleet(driver, vehicle))));
        if (vehicleChanged) checks.add(rule(VEHICLE_DISPATCHABLE, () -> vehicleDispatchable(vehicle)));
        if (driverChanged) checks.add(rule(DRIVER_ACTIVE, () -> drivers.findById(driver)
                .switchIfEmpty(Mono.error(TripException.notFound(driver)))
                // L'administrateur de l'entreprise (id = company_id) voit toutes ses flottes : seule
                // la situation du chauffeur (effectif, compte actif) est jugée ici.
                .flatMap(d -> availability.assertDriverEngageable(m.companyId(), d, TripException::driverInactive))));
        checks.add(rule(VEHICLE_COMPLIANT, () -> availability.assertVehicleCompliant(vehicle, start, end)));
        checks.add(rule(LICENCE_CATEGORY, () -> availability.assertDriverLicensed(driver, vehicle, start, end)));
        checks.add(rule(VEHICLE_FREE, () -> vehicleFree(m, vehicle, driver, vehicleChanged, start, end)));
        checks.add(rule(DRIVER_FREE, () -> driverFree(m, vehicle, driver, driverChanged, start, end)));
        checks.add(rule(DRIVER_PRESENT, () -> availability.assertDriverPresent(driver, start, end)));
        checks.add(rule(DRIVER_FILE_COMPLIANT, () -> availability.assertDriverFileCompliant(driver, start, end)));
        return Flux.concat(checks).collectList();
    }

    public static boolean allPassed(List<Check> checks) {
        return checks.stream().allMatch(Check::passed);
    }

    private Mono<Void> vehicleInMissionFleet(Mission m, UUID vehicle, boolean changed) {
        if (!changed) return Mono.empty();
        return vehicles.findById(vehicle)
                .switchIfEmpty(Mono.error(TripException.notFound(vehicle)))
                .flatMap(v -> Objects.equals(v.getFleetId(), m.fleetId())
                        ? Mono.<Void>empty() : Mono.<Void>error(TripException.vehicleNotInFleet()));
    }

    private Mono<Void> vehicleDispatchable(UUID vehicle) {
        return vehicles.findById(vehicle)
                .filter(v -> v.getDeletedAt() == null)
                .switchIfEmpty(Mono.error(TripException.notFound(vehicle)))
                .flatMap(v -> VehicleLifecycle.isDispatchable(v.getStatus())
                        ? Mono.<Void>empty() : Mono.<Void>error(TripException.vehicleUnavailable(v.getStatus())));
    }

    /** Ordre de TripService : trajet en cours ailleurs, puis trajets et postes qui chevauchent le créneau. */
    private Mono<Void> vehicleFree(Mission m, UUID vehicle, UUID driver, boolean changed,
                                   LocalDateTime start, LocalDateTime end) {
        Mono<Void> elsewhere = m.inProgress() && changed
                ? trips.existsInProgressTripForVehicle(vehicle, m.id()).flatMap(busy -> fail(busy, TripException::vehicleOccupied))
                : Mono.empty();
        return elsewhere
                .then(Mono.defer(() -> trips.existsOverlappingTripForVehicle(vehicle, start, end, LocalDateTime.now(), m.id())))
                .flatMap(busy -> fail(busy, TripException::vehicleSlotConflict))
                // Un poste du même binôme sert de cadre au trajet : seul un poste avec un AUTRE chauffeur gêne.
                .then(Mono.defer(() -> assignments.findConflictingByVehicle(vehicle, start, end, null)
                        .filter(a -> !Objects.equals(a.getDriverId(), driver))
                        .hasElements()))
                .flatMap(busy -> fail(busy, TripException::vehicleSlotConflict));
    }

    private Mono<Void> driverFree(Mission m, UUID vehicle, UUID driver, boolean changed,
                                  LocalDateTime start, LocalDateTime end) {
        Mono<Void> elsewhere = m.inProgress() && changed
                ? trips.existsInProgressTripForDriver(driver, m.id()).flatMap(busy -> fail(busy, TripException::driverOccupied))
                : Mono.empty();
        return elsewhere
                .then(Mono.defer(() -> trips.existsOverlappingTripForDriver(driver, start, end, LocalDateTime.now(), m.id())))
                .flatMap(busy -> fail(busy, TripException::driverSlotConflict))
                .then(Mono.defer(() -> assignments.findConflictingByDriver(driver, start, end, null)
                        .filter(a -> !Objects.equals(a.getVehicleId(), vehicle))
                        .hasElements()))
                .flatMap(busy -> fail(busy, TripException::driverSlotConflict));
    }

    /** Une règle réussit si sa vérification se termine sans erreur métier ; le code de l'erreur sinon. */
    private static Mono<Check> rule(String name, Supplier<Mono<Void>> check) {
        return Mono.defer(check)
                .thenReturn(Check.ok(name))
                .onErrorResume(DomainException.class, e -> Mono.just(Check.failed(name, e.getBusinessCode())))
                .onErrorResume(org.springframework.security.access.AccessDeniedException.class,
                        e -> Mono.just(Check.failed(name, null)));
    }

    private static Mono<Void> fail(Boolean condition, Supplier<? extends RuntimeException> error) {
        return Boolean.TRUE.equals(condition) ? Mono.error(error.get()) : Mono.empty();
    }
}
