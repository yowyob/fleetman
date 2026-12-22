package com.yowyob.fleet.application.service;

import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.DriverException;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleTypeEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleTypeR2dbcRepository;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TripCouplingServiceTest {

    TripR2dbcRepository tripRepo = Reactive.mock(TripR2dbcRepository.class);
    VehicleLocalR2dbcRepository vehicleRepo = Reactive.mock(VehicleLocalR2dbcRepository.class);
    VehicleTypeR2dbcRepository typeRepo = Reactive.mock(VehicleTypeR2dbcRepository.class);
    ResourceAvailabilityService availability = Reactive.mock(ResourceAvailabilityService.class);
    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    IntegrationEventRecorder events = mock(IntegrationEventRecorder.class, inv -> Mono.empty());
    TripNotifier notifier = Reactive.mock(TripNotifier.class);
    FakeDb db = new FakeDb();
    TripCouplingService service;

    final UUID manager = UUID.randomUUID();
    final UUID driver = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final Map<UUID, VehicleLocalEntity> vehicles = new HashMap<>();
    final Map<UUID, VehicleTypeEntity> types = new HashMap<>();
    final Map<UUID, TripEntity> trips = new HashMap<>();

    @BeforeEach
    void setUp() {
        service = new TripCouplingService(tripRepo, vehicleRepo, typeRepo, availability, accessScope, db.client, events, notifier);
        when(tripRepo.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(trips.get(inv.<UUID>getArgument(0))));
        when(vehicleRepo.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(vehicles.get(inv.<UUID>getArgument(0))));
        when(vehicleRepo.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(typeRepo.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(types.get(inv.<UUID>getArgument(0))));
        when(accessScope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.<UUID>getArgument(0)));
        when(accessScope.assertTripFleetAccess(any(), any())).thenAnswer(inv -> manager.equals(inv.getArgument(0))
                ? Mono.empty() : Mono.error(new org.springframework.security.access.AccessDeniedException("no")));
        db.onUpdate("UPDATE fleet.trips SET trailer_id", 1);
        db.on("SELECT COUNT(*) > 0 AS busy", row("busy", false));
    }

    private UUID vehicle(String typeCode, String plate) {
        VehicleTypeEntity type = new VehicleTypeEntity();
        type.setId(UUID.randomUUID());
        type.setCode(typeCode);
        type.setLabel(typeCode.toLowerCase());
        types.put(type.getId(), type);
        VehicleLocalEntity v = new VehicleLocalEntity();
        v.setId(UUID.randomUUID());
        v.setFleetId(fleet);
        v.setVehicleTypeId(type.getId());
        v.setLicensePlate(plate);
        v.setStatus("AVAILABLE");
        vehicles.put(v.getId(), v);
        return v.getId();
    }

    private TripEntity trip(UUID vehicleId) {
        TripEntity t = new TripEntity();
        t.setId(UUID.randomUUID());
        t.setTripCode("TRJ-1");
        t.setFleetId(fleet);
        t.setVehicleId(vehicleId);
        t.setDriverId(driver);
        t.setStatus("SCHEDULED");
        t.setStartDate(LocalDate.now().plusDays(1));
        t.setStartTime(LocalTime.of(8, 0));
        t.setScheduledReturnDatetime(LocalDate.now().plusDays(1).atTime(18, 0));
        trips.put(t.getId(), t);
        return t;
    }

    private static String code(Throwable e) {
        return e instanceof DomainException d ? d.getBusinessCode() : e.getClass().getSimpleName();
    }

    @Test
    @DisplayName("A truck gets the trailer: trailer_id set, driver told, view shows the plate")
    void attach() {
        TripEntity t = trip(vehicle("TRUCK", "LT-100-AA"));
        UUID trailer = vehicle("TRAILER", "RM-200-BB");
        StepVerifier.create(service.attach(t.getId(), manager, trailer))
                .assertNext(v -> {
                    assertThat(v.canTow()).isTrue();
                    assertThat(v.trailer().plate()).isEqualTo("RM-200-BB");
                })
                .verifyComplete();
        assertThat(t.getTrailerId()).isEqualTo(trailer);
        assertThat(db.last("UPDATE fleet.trips SET trailer_id").bindings()).containsEntry("trailer", trailer);
    }

    @Test
    @DisplayName("Refused: a car cannot tow, a truck is not a trailer, a departed trip, another fleet, a busy trailer")
    void refusals() {
        UUID trailer = vehicle("TRAILER", "RM-1");
        TripEntity car = trip(vehicle("CAR", "LT-1"));
        StepVerifier.create(service.attach(car.getId(), manager, trailer)).expectErrorMatches(e -> code(e).equals("CPL_1004")).verify();

        TripEntity truck = trip(vehicle("TRUCK", "LT-2"));
        StepVerifier.create(service.attach(truck.getId(), manager, vehicle("TRUCK", "LT-3")))
                .expectErrorMatches(e -> code(e).equals("CPL_1003")).verify();

        TripEntity gone = trip(vehicle("TRUCK", "LT-4"));
        gone.setStatus("DEPARTED");
        StepVerifier.create(service.attach(gone.getId(), manager, trailer)).expectErrorMatches(e -> code(e).equals("CPL_1002")).verify();

        UUID foreign = vehicle("TRAILER", "RM-9");
        vehicles.get(foreign).setFleetId(UUID.randomUUID());
        StepVerifier.create(service.attach(truck.getId(), manager, foreign)).expectErrorMatches(e -> code(e).equals("CPL_1005")).verify();

        db.on("t.trailer_id = :trailer OR t.vehicle_id = :trailer) AND", row("trip_code", "TRJ-77"));
        StepVerifier.create(service.attach(truck.getId(), manager, trailer))
                .expectErrorMatches(e -> code(e).equals("CPL_1007") && e.getMessage().contains("TRJ-77")).verify();
        assertThat(truck.getTrailerId()).isNull();
    }

    @Test
    @DisplayName("The driver needs licence E to pull the trailer")
    void licenceE() {
        TripEntity t = trip(vehicle("TRACTOR", "LT-5"));
        UUID trailer = vehicle("TRAILER", "RM-5");
        when(availability.assertDriverLicensed(any(), any(), any(), any()))
                .thenReturn(Mono.error(DriverException.drivingLicenseCategoryMissing("E")));
        StepVerifier.create(service.attach(t.getId(), manager, trailer))
                .expectErrorMatches(e -> e.getMessage().contains("catégorie E")).verify();
    }

    @Test
    @DisplayName("A trailer is never the vehicle of a trip")
    void trailerNotMainVehicle() {
        StepVerifier.create(service.assertCanBeTripVehicle(vehicle("TRAILER", "RM-6")))
                .expectErrorMatches(e -> code(e).equals("CPL_1001")).verify();
        StepVerifier.create(service.assertCanBeTripVehicle(vehicle("BUS", "LT-6"))).verifyComplete();
    }

    @Test
    @DisplayName("Changing to a vehicle that cannot tow is refused while a trailer is attached")
    void changeVehicle() {
        TripEntity t = trip(vehicle("TRUCK", "LT-7"));
        t.setTrailerId(vehicle("TRAILER", "RM-7"));
        StepVerifier.create(service.beforeChange(t, vehicle("VAN", "LT-8"), driver,
                        t.getStartDate().atTime(8, 0), t.getScheduledReturnDatetime()))
                .expectErrorMatches(e -> code(e).equals("CPL_1009")).verify();
        StepVerifier.create(service.beforeChange(t, vehicle("TRACTOR", "LT-9"), driver,
                t.getStartDate().atTime(8, 0), t.getScheduledReturnDatetime())).verifyComplete();
    }

    @Test
    @DisplayName("The trailer leaves with the trip and comes back available")
    void departureAndReturn() {
        TripEntity t = trip(vehicle("TRUCK", "LT-10"));
        UUID trailer = vehicle("TRAILER", "RM-10");
        t.setTrailerId(trailer);
        StepVerifier.create(service.beforeDeparture(t, t.getStartDate().atTime(8, 0), t.getScheduledReturnDatetime()))
                .verifyComplete();
        StepVerifier.create(service.departed(t)).verifyComplete();
        assertThat(vehicles.get(trailer).getStatus()).isEqualTo("ON_TRIP");
        StepVerifier.create(service.released(t)).verifyComplete();
        assertThat(vehicles.get(trailer).getStatus()).isEqualTo("AVAILABLE");

        db.on("SELECT COUNT(*) > 0 AS busy", row("busy", true));
        StepVerifier.create(service.beforeDeparture(t, t.getStartDate().atTime(8, 0), t.getScheduledReturnDatetime()))
                .expectErrorMatches(e -> code(e).equals("CPL_1011")).verify();
    }

    @Test
    @DisplayName("Detaching clears the trailer and tells the driver")
    void detach() {
        TripEntity t = trip(vehicle("TRUCK", "LT-11"));
        t.setTrailerId(vehicle("TRAILER", "RM-11"));
        StepVerifier.create(service.detach(t.getId(), manager))
                .assertNext(v -> assertThat(v.trailer()).isNull())
                .verifyComplete();
        assertThat(t.getTrailerId()).isNull();
        assertThat(db.ran("UPDATE fleet.trips SET trailer_id")).isTrue();
    }

    @Test
    @DisplayName("A pickup gets a light trailer, but not a heavy one; leaving the pickup for a van is refused")
    void pickup() {
        TripEntity t = trip(vehicle("PICKUP", "LT-20"));
        StepVerifier.create(service.attach(t.getId(), manager, vehicle("TRAILER", "RM-20")))
                .expectErrorMatches(e -> code(e).equals("CPL_1012")).verify();
        UUID light = vehicle("LIGHT_TRAILER", "RL-21");
        StepVerifier.create(service.attach(t.getId(), manager, light))
                .assertNext(v -> assertThat(v.trailer().plate()).isEqualTo("RL-21"))
                .verifyComplete();
        StepVerifier.create(service.assertCanBeTripVehicle(light)).expectErrorMatches(e -> code(e).equals("CPL_1001")).verify();
        // Camion à la place du pickup : la remorque légère suit ; pickup avec une remorque lourde : refusé.
        StepVerifier.create(service.beforeChange(t, vehicle("TRUCK", "LT-22"), driver,
                t.getStartDate().atTime(8, 0), t.getScheduledReturnDatetime())).verifyComplete();
        t.setTrailerId(vehicle("TRAILER", "RM-23"));
        StepVerifier.create(service.beforeChange(t, vehicle("PICKUP", "LT-24"), driver,
                        t.getStartDate().atTime(8, 0), t.getScheduledReturnDatetime()))
                .expectErrorMatches(e -> code(e).equals("CPL_1009")).verify();
    }
}
