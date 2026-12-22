package com.yowyob.fleet.application.service.integration.suggestion;

import com.yowyob.fleet.application.service.ResourceAvailabilityService;
import com.yowyob.fleet.application.service.integration.suggestion.SuggestionRules.Check;
import com.yowyob.fleet.application.service.integration.suggestion.SuggestionRules.Mission;
import com.yowyob.fleet.domain.exception.DriverException;
import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.exception.VehicleException;
import com.yowyob.fleet.domain.model.Assignment;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.ports.out.AssignmentPersistencePort;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Chaque règle FleetMan appliquée à une suggestion de réaffectation produit { rule, passed, code }. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SuggestionRulesTest {

    @Mock ResourceAvailabilityService availability;
    @Mock TripR2dbcRepository trips;
    @Mock AssignmentPersistencePort assignments;
    @Mock VehicleLocalR2dbcRepository vehicles;
    @Mock DriverPersistencePort drivers;

    private SuggestionRules rules;
    private final UUID fleet = UUID.randomUUID();
    private final UUID company = UUID.randomUUID();
    private final UUID trip = UUID.randomUUID();
    private final UUID currentVehicle = UUID.randomUUID();
    private final UUID currentDriver = UUID.randomUUID();
    private final UUID newVehicle = UUID.randomUUID();
    private final UUID newDriver = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        rules = new SuggestionRules(availability, trips, assignments, vehicles, drivers);
        when(availability.assertSameFleet(any(), any())).thenReturn(Mono.empty());
        when(availability.assertVehicleCompliant(any(), any(), any())).thenReturn(Mono.empty());
        when(availability.assertDriverLicensed(any(), any(), any(), any())).thenReturn(Mono.empty());
        when(availability.assertDriverPresent(any(), any(), any())).thenReturn(Mono.empty());
        when(availability.assertDriverFileCompliant(any(), any(), any())).thenReturn(Mono.empty());
        when(availability.assertDriverEngageable(any(), any(), any())).thenReturn(Mono.empty());
        when(trips.existsOverlappingTripForVehicle(any(), any(), any(), any(), any())).thenReturn(Mono.just(false));
        when(trips.existsOverlappingTripForDriver(any(), any(), any(), any(), any())).thenReturn(Mono.just(false));
        when(trips.existsInProgressTripForVehicle(any(), any())).thenReturn(Mono.just(false));
        when(trips.existsInProgressTripForDriver(any(), any())).thenReturn(Mono.just(false));
        when(assignments.findConflictingByVehicle(any(), any(), any(), any())).thenReturn(Flux.empty());
        when(assignments.findConflictingByDriver(any(), any(), any(), any())).thenReturn(Flux.empty());
        when(vehicles.findById(newVehicle)).thenReturn(Mono.just(vehicle(fleet, "AVAILABLE")));
        when(drivers.findById(newDriver)).thenReturn(Mono.just(new Driver(newDriver, fleet, "L1", "ACTIVE", null, null, null)));
    }

    private Mission mission(String status) {
        return new Mission(trip, "TRP-1", fleet, company, currentVehicle, currentDriver, status,
                LocalDate.of(2026, 12, 1), LocalTime.of(8, 0), LocalDateTime.of(2026, 12, 1, 12, 0));
    }

    private static VehicleLocalEntity vehicle(UUID fleetId, String status) {
        VehicleLocalEntity v = new VehicleLocalEntity();
        v.setFleetId(fleetId);
        v.setStatus(status);
        return v;
    }

    private Map<String, Check> evaluate(Mission m, UUID vehicle, UUID driver) {
        List<Check> checks = rules.evaluate(m, vehicle, driver).block();
        assertThat(checks).isNotNull();
        return checks.stream().collect(Collectors.toMap(Check::rule, c -> c, (a, b) -> a, java.util.LinkedHashMap::new));
    }

    @Test
    void allRulesPass_forAVehicleChange_andOnlyVehicleSpecificRulesAreAdded() {
        Map<String, Check> checks = evaluate(mission("SCHEDULED"), newVehicle, null);
        assertThat(checks.keySet()).containsExactly("MISSION_OPEN", "SAME_FLEET", "VEHICLE_DISPATCHABLE",
                "VEHICLE_COMPLIANT", "LICENCE_CATEGORY", "VEHICLE_FREE", "DRIVER_FREE", "DRIVER_PRESENT",
                "DRIVER_FILE_COMPLIANT");
        assertThat(checks.values()).allMatch(Check::passed).allMatch(c -> c.code() == null);
        assertThat(SuggestionRules.allPassed(List.copyOf(checks.values()))).isTrue();
        // Le couple vérifié est (véhicule proposé, chauffeur déjà prévu) ; la mission s'exclut d'elle-même.
        verify(availability).assertDriverLicensed(eq(currentDriver), eq(newVehicle), any(), any());
        verify(trips).existsOverlappingTripForVehicle(eq(newVehicle), any(), any(), any(), eq(trip));
        verify(trips).existsOverlappingTripForDriver(eq(currentDriver), any(), any(), any(), eq(trip));
    }

    @Test
    void driverChange_addsDriverActive_andNotVehicleDispatchable() {
        Map<String, Check> checks = evaluate(mission("SCHEDULED"), null, newDriver);
        assertThat(checks).containsKey("DRIVER_ACTIVE").doesNotContainKey("VEHICLE_DISPATCHABLE");
        verify(availability).assertDriverEngageable(eq(company), any(), any());
        verify(availability).assertSameFleet(newDriver, currentVehicle);
    }

    @Test
    void closedMission_onlyReportsMissionOpen() {
        for (String status : List.of("COMPLETED", "CANCELLED", "MISSED")) {
            assertThat(rules.evaluate(mission(status), newVehicle, null).block())
                    .containsExactly(Check.failed("MISSION_OPEN", "TRP_008"));
        }
        verify(availability, never()).assertVehicleCompliant(any(), any(), any());
    }

    @Test
    void sameFleet_failsWhenVehicleBelongsToAnotherFleet() {
        when(vehicles.findById(newVehicle)).thenReturn(Mono.just(vehicle(UUID.randomUUID(), "AVAILABLE")));
        assertThat(evaluate(mission("SCHEDULED"), newVehicle, null).get("SAME_FLEET"))
                .isEqualTo(Check.failed("SAME_FLEET", "TRP_019"));
    }

    @Test
    void sameFleet_failsWhenDriverAndVehicleFleetsDiffer() {
        when(availability.assertSameFleet(newDriver, currentVehicle))
                .thenReturn(Mono.error(DriverException.fleetMismatch("A", "B")));
        assertThat(evaluate(mission("SCHEDULED"), null, newDriver).get("SAME_FLEET"))
                .isEqualTo(Check.failed("SAME_FLEET", "DRV_026"));
    }

    @Test
    void vehicleDispatchable_failsForAVehicleInMaintenance() {
        when(vehicles.findById(newVehicle)).thenReturn(Mono.just(vehicle(fleet, "MAINTENANCE")));
        assertThat(evaluate(mission("SCHEDULED"), newVehicle, null).get("VEHICLE_DISPATCHABLE"))
                .isEqualTo(Check.failed("VEHICLE_DISPATCHABLE", "TRP_004"));
    }

    @Test
    void driverActive_failsForAnInactiveDriver() {
        when(availability.assertDriverEngageable(any(), any(), any())).thenReturn(Mono.error(TripException.driverInactive()));
        assertThat(evaluate(mission("SCHEDULED"), null, newDriver).get("DRIVER_ACTIVE"))
                .isEqualTo(Check.failed("DRIVER_ACTIVE", "TRP_018"));
    }

    @Test
    void vehicleCompliant_failsWhenPapersExpireOnTheSlot() {
        when(availability.assertVehicleCompliant(eq(newVehicle), any(), any()))
                .thenReturn(Mono.error(VehicleException.notCompliant("assurance")));
        assertThat(evaluate(mission("SCHEDULED"), newVehicle, null).get("VEHICLE_COMPLIANT"))
                .isEqualTo(Check.failed("VEHICLE_COMPLIANT", "VHC_013"));
    }

    @Test
    void licenceCategory_failsWhenTheLicenceDoesNotCoverTheVehicle() {
        when(availability.assertDriverLicensed(any(), any(), any(), any()))
                .thenReturn(Mono.error(DriverException.drivingLicenseCategoryMissing("C")));
        assertThat(evaluate(mission("SCHEDULED"), newVehicle, null).get("LICENCE_CATEGORY"))
                .isEqualTo(Check.failed("LICENCE_CATEGORY", "DRV_011"));
    }

    @Test
    void vehicleFree_failsOnAnOverlappingTrip() {
        when(trips.existsOverlappingTripForVehicle(eq(newVehicle), any(), any(), any(), eq(trip))).thenReturn(Mono.just(true));
        Map<String, Check> checks = evaluate(mission("SCHEDULED"), newVehicle, null);
        assertThat(checks.get("VEHICLE_FREE")).isEqualTo(Check.failed("VEHICLE_FREE", "TRP_013"));
        assertThat(checks.get("DRIVER_FREE").passed()).isTrue();
    }

    @Test
    void vehicleFree_failsOnlyForAnAssignmentWithAnotherDriver() {
        Assignment sameCrew = mock(Assignment.class);
        when(sameCrew.getDriverId()).thenReturn(currentDriver);
        when(assignments.findConflictingByVehicle(eq(newVehicle), any(), any(), any())).thenReturn(Flux.just(sameCrew));
        assertThat(evaluate(mission("SCHEDULED"), newVehicle, null).get("VEHICLE_FREE").passed()).isTrue();

        Assignment otherCrew = mock(Assignment.class);
        when(otherCrew.getDriverId()).thenReturn(UUID.randomUUID());
        when(assignments.findConflictingByVehicle(eq(newVehicle), any(), any(), any())).thenReturn(Flux.just(otherCrew));
        assertThat(evaluate(mission("SCHEDULED"), newVehicle, null).get("VEHICLE_FREE"))
                .isEqualTo(Check.failed("VEHICLE_FREE", "TRP_013"));
    }

    @Test
    void driverFree_failsOnAnOverlappingTrip() {
        when(trips.existsOverlappingTripForDriver(eq(newDriver), any(), any(), any(), eq(trip))).thenReturn(Mono.just(true));
        assertThat(evaluate(mission("SCHEDULED"), null, newDriver).get("DRIVER_FREE"))
                .isEqualTo(Check.failed("DRIVER_FREE", "TRP_014"));
    }

    @Test
    void departedMission_relayDriverMustNotBeOnAnotherTripInProgress() {
        when(trips.existsInProgressTripForDriver(newDriver, trip)).thenReturn(Mono.just(true));
        Map<String, Check> checks = evaluate(mission("DEPARTED"), null, newDriver);
        assertThat(checks.get("MISSION_OPEN").passed()).isTrue();
        assertThat(checks.get("DRIVER_FREE")).isEqualTo(Check.failed("DRIVER_FREE", "TRP_002"));
    }

    @Test
    void departedMission_replacementVehicleMustNotBeOnAnotherTripInProgress() {
        when(trips.existsInProgressTripForVehicle(newVehicle, trip)).thenReturn(Mono.just(true));
        assertThat(evaluate(mission("ARRIVED"), newVehicle, null).get("VEHICLE_FREE"))
                .isEqualTo(Check.failed("VEHICLE_FREE", "TRP_003"));
    }

    @Test
    void scheduledMission_doesNotLookForTripsInProgress() {
        evaluate(mission("SCHEDULED"), newVehicle, newDriver);
        verify(trips, never()).existsInProgressTripForVehicle(any(), any());
        verify(trips, never()).existsInProgressTripForDriver(any(), any());
    }

    @Test
    void driverPresent_failsDuringAnAbsence() {
        DriverException absent = DriverException.absent("LEAVE", LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 3));
        when(availability.assertDriverPresent(eq(newDriver), any(), any())).thenReturn(Mono.error(absent));
        assertThat(evaluate(mission("SCHEDULED"), null, newDriver).get("DRIVER_PRESENT"))
                .isEqualTo(Check.failed("DRIVER_PRESENT", absent.getBusinessCode()));
    }

    @Test
    void driverFileCompliant_failsWithMissingDocuments() {
        when(availability.assertDriverFileCompliant(eq(newDriver), any(), any()))
                .thenReturn(Mono.error(DriverException.documentsNotCompliant("visite médicale")));
        assertThat(evaluate(mission("SCHEDULED"), null, newDriver).get("DRIVER_FILE_COMPLIANT"))
                .isEqualTo(Check.failed("DRIVER_FILE_COMPLIANT", "DRV_021"));
    }

    @Test
    void slotUsedForChecks_isTheMissionSlot() {
        evaluate(mission("SCHEDULED"), newVehicle, null);
        verify(availability).assertVehicleCompliant(newVehicle, LocalDateTime.of(2026, 12, 1, 8, 0),
                LocalDateTime.of(2026, 12, 1, 12, 0));
    }
}
