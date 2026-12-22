package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.VehicleException;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.Vehicle;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.domain.ports.out.ExternalActorPort;
import com.yowyob.fleet.domain.ports.out.ExternalVehiclePort;
import com.yowyob.fleet.domain.ports.out.VehiclePersistencePort;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.DriverRegistrationRequest;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.ManagerDriverCreateRequest;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.ManagerDriverUpdateRequest;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.DriverEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.FleetEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.UserLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DriverR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FleetManagerR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FleetR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.UserLocalR2dbcRepository;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DriverServiceTest {

    DriverPersistencePort drivers = Reactive.mock(DriverPersistencePort.class);
    VehiclePersistencePort vehicles = Reactive.mock(VehiclePersistencePort.class);
    AuthPort authPort = Reactive.mock(AuthPort.class);
    FleetR2dbcRepository fleetRepository = Reactive.mock(FleetR2dbcRepository.class);
    FleetManagerR2dbcRepository managerRepo = Reactive.mock(FleetManagerR2dbcRepository.class);
    ExternalVehiclePort externalVehiclePort = Reactive.mock(ExternalVehiclePort.class);
    ExternalActorPort externalActorPort = Reactive.mock(ExternalActorPort.class);
    UserLocalR2dbcRepository userRepo = Reactive.mock(UserLocalR2dbcRepository.class);
    PlanLimitGuard planLimitGuard = Reactive.mock(PlanLimitGuard.class);
    TripR2dbcRepository tripRepository = Reactive.mock(TripR2dbcRepository.class);
    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    ResourceAvailabilityService availability = Reactive.mock(ResourceAvailabilityService.class);
    DriverR2dbcRepository driverRepository = Reactive.mock(DriverR2dbcRepository.class);
    DriverAbsenceService absenceService = Reactive.mock(DriverAbsenceService.class);
    FakeDb db = new FakeDb();
    AppNotifier notifier = new AppNotifier(db.client);

    DriverService service;

    final UUID manager = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final UUID otherFleet = UUID.randomUUID();
    final UUID driverId = UUID.randomUUID();
    final UUID vehicleId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new DriverService(drivers, vehicles, authPort, fleetRepository, managerRepo, externalVehiclePort,
                externalActorPort, userRepo, planLimitGuard, tripRepository, accessScope, availability,
                driverRepository, absenceService, db.client, notifier);
        ReflectionTestUtils.setField(service, "defaultTenantId", UUID.randomUUID().toString());
        when(userRepo.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(drivers.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(absenceService.openAbsencesByDriver(any(), any())).thenReturn(Mono.just(Map.of()));
        when(tripRepository.existsInProgressTripForDriver(any(), any())).thenReturn(Mono.just(false));
        when(tripRepository.existsInProgressTripForVehicle(any(), any())).thenReturn(Mono.just(false));
        when(tripRepository.findActiveTripDriverIds()).thenReturn(Flux.empty());
        when(availability.driverHasOpenCommitments(any())).thenReturn(Mono.just(false));
        when(accessScope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        db.on("SELECT license_plate", row("license_plate", "LT 123 AB"));
    }

    private Driver driver(UUID fleetId, String status, UUID vehicle) {
        return new Driver(driverId, fleetId, "LIC-1", status, vehicle, null, null);
    }

    private Vehicle vehicle(UUID fleetId, String status) {
        return new Vehicle(vehicleId, fleetId, manager, null, null, "LT 123 AB", "SN", "Toyota", "Hilux", 2020,
                "MANUAL", "DIESEL", 80.0, 5, 9.0, "white", status, null, null, null, List.of(), null, null, null,
                null, null);
    }

    private static void assertCode(Throwable e, String code) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(code, ((DomainException) e).getBusinessCode());
    }

    private AuthPort.AuthResponse auth(UUID id) {
        return new AuthPort.AuthResponse("a", "r", new AuthPort.UserDetail(id, "john", "john@x.cm", "699",
                "John", "Doe", "FLEET", List.of("FLEET_DRIVER"), List.of(), "photo", null, null, null, true, null));
    }

    private DriverRegistrationRequest registration() {
        return new DriverRegistrationRequest("john", "secret", "john@x.cm", "699", "John", "Doe", "LIC-1");
    }

    @Test
    @DisplayName("Registering a driver creates the Kernel account, the local user and an active employment")
    void registerDriver_createsLocalUserAndDriver() {
        UUID kernelId = UUID.randomUUID();
        when(authPort.registerInRemote(any())).thenReturn(Mono.just(auth(kernelId)));
        FleetEntity f = new FleetEntity();
        f.setId(fleet);
        when(fleetRepository.findById(fleet)).thenReturn(Mono.just(f));

        StepVerifier.create(service.registerDriver(fleet, registration(), manager))
                .assertNext(d -> {
                    assertEquals(kernelId, d.userId());
                    assertEquals(fleet, d.fleetId());
                    assertEquals("ACTIVE", d.status());
                    assertNull(d.kernelActorId());
                })
                .verifyComplete();
        verify(userRepo).save(argThat(u -> u.isNew() && "john@x.cm".equals(u.getEmail())));
        verify(drivers).updateEmployment(eq(kernelId), eq("ACTIVE"), any(), isNull(), isNull());
    }

    @Test
    @DisplayName("Registering a driver reuses the existing local user and provisions a Kernel actor")
    void registerDriver_reusesLocalUserAndProvisionsActor() {
        UUID kernelId = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        when(authPort.registerInRemote(any())).thenReturn(Mono.just(auth(kernelId)));
        FleetEntity f = new FleetEntity();
        f.setKernelOrganizationId(UUID.randomUUID());
        when(fleetRepository.findById(fleet)).thenReturn(Mono.just(f));
        when(externalActorPort.isEnabled()).thenReturn(true);
        when(externalActorPort.provisionDriverActor(any(), any(), any(), any(), any(), any())).thenReturn(Mono.just(actor));
        UserLocalEntity local = new UserLocalEntity();
        local.setId(kernelId);
        when(userRepo.findByKernelId(kernelId)).thenReturn(Mono.just(local));

        StepVerifier.create(service.registerDriverWithPhoto(fleet, registration(), manager, null))
                .assertNext(d -> assertEquals(actor, d.kernelActorId()))
                .verifyComplete();
        assertEquals("John", local.getFirstName());
        assertNotNull(local.getTenantId());
    }

    @Test
    @DisplayName("Registering a driver stops at the plan limit without creating any account")
    void registerDriver_blockedByPlan() {
        when(planLimitGuard.assertCanCreateDriver(manager)).thenReturn(Mono.error(new IllegalStateException("limit")));
        StepVerifier.create(service.registerDriver(fleet, registration(), manager))
                .expectErrorMessage("limit").verify();
        verify(authPort, never()).registerInRemote(any());
    }

    @Test
    @DisplayName("Recruiting fails when no Kernel driver matches the identifier")
    void recruit_noMatch() {
        when(authPort.getUsersByService(any(), any())).thenReturn(Flux.just(auth(UUID.randomUUID()).user()));
        StepVerifier.create(service.recruitDriver(fleet, "nobody@x.cm", manager, "t"))
                .expectError(RuntimeException.class).verify();
    }

    @Test
    @DisplayName("Recruiting a matching fleetless driver consumes a plan seat and attaches him")
    void recruit_attachesFleetlessDriver() {
        AuthPort.UserDetail u = auth(driverId).user();
        when(authPort.getUsersByService(any(), any())).thenReturn(Flux.just(u));
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(null, "ACTIVE", null)));
        StepVerifier.create(service.recruitDriver(fleet, "JOHN@x.cm", manager, "t")).verifyComplete();
        verify(planLimitGuard).assertCanCreateDriver(manager);
        verify(drivers).updateFleetAssignment(driverId, fleet);
    }

    @Test
    @DisplayName("Attaching a driver already in the fleet changes nothing")
    void attach_sameFleet() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "ACTIVE", null)));
        StepVerifier.create(service.attachDriverToFleet(driverId, fleet, manager)).verifyComplete();
        verify(drivers, never()).updateFleetAssignment(any(), any());
    }

    @Test
    @DisplayName("A driver of a fleet outside the manager scope cannot be taken over")
    void attach_otherCompany() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(otherFleet, "ACTIVE", null)));
        when(accessScope.assertFleetAccess(manager, otherFleet)).thenReturn(Mono.error(new AccessDeniedException("no")));
        StepVerifier.create(service.attachDriverToFleet(driverId, fleet, manager))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_007")).verify();
    }

    @Test
    @DisplayName("Transferring a driver with open commitments is refused")
    void attach_openCommitments() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(otherFleet, "ACTIVE", null)));
        when(availability.driverHasOpenCommitments(driverId)).thenReturn(Mono.just(true));
        StepVerifier.create(service.attachDriverToFleet(driverId, fleet, manager))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_006")).verify();
    }

    @Test
    @DisplayName("Transferring a free driver between fleets of the scope updates his fleet")
    void attach_transfer() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(otherFleet, "ACTIVE", null)));
        StepVerifier.create(service.attachDriverToFleet(driverId, fleet, manager)).verifyComplete();
        verify(drivers).updateFleetAssignment(driverId, fleet);
        verify(planLimitGuard, never()).assertCanCreateDriver(any());
    }

    @Test
    @DisplayName("Attaching an unknown driver fails")
    void attach_unknown() {
        StepVerifier.create(service.attachDriverToFleet(driverId, fleet, manager))
                .expectError(RuntimeException.class).verify();
    }

    @Test
    @DisplayName("Driver listing is scoped by fleet, organisation admin or manager")
    void getDrivers_scopes() {
        Driver d = driver(fleet, "ACTIVE", null);
        when(drivers.findAllByFleetId(fleet)).thenReturn(Flux.just(d));
        when(drivers.findAllByOrganizationAdminId(manager)).thenReturn(Flux.just(d, d));
        when(drivers.findAllByManagerId(manager)).thenReturn(Flux.just(d, d, d));
        StepVerifier.create(service.getDrivers(fleet, manager, false)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.getDrivers(null, manager, true)).expectNextCount(2).verifyComplete();
        StepVerifier.create(service.getDrivers(null, manager, false)).expectNextCount(3).verifyComplete();
        when(drivers.findById(driverId)).thenReturn(Mono.just(d));
        StepVerifier.create(service.getDriverById(driverId)).expectNext(d).verifyComplete();
    }

    @Test
    @DisplayName("Filtering drivers by assignment keeps only assigned or unassigned drivers")
    void getDriversWithFilters() {
        Driver assigned = new Driver(UUID.randomUUID(), fleet, "L", "ACTIVE", vehicleId, null, null);
        Driver free = new Driver(UUID.randomUUID(), fleet, "L", "ACTIVE", null, null, null);
        when(accessScope.isOrganizationAdmin(manager)).thenReturn(Mono.just(true));
        when(drivers.findAllByOrganizationAdminId(manager)).thenReturn(Flux.just(assigned, free));
        when(drivers.findAllByFleetId(fleet)).thenReturn(Flux.just(assigned, free));
        StepVerifier.create(service.getDriversWithFilters(null, true, manager)).expectNext(assigned).verifyComplete();
        StepVerifier.create(service.getDriversWithFilters(fleet, false, manager)).expectNext(free).verifyComplete();
        when(accessScope.isOrganizationAdmin(manager)).thenReturn(Mono.just(false));
        when(drivers.findAllByManagerId(manager)).thenReturn(Flux.just(free));
        StepVerifier.create(service.getDriversWithFilters(null, null, manager)).expectNext(free).verifyComplete();
    }

    @Test
    @DisplayName("Removing a driver who is not in the fleet is refused")
    void remove_notInFleet() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(otherFleet, "ACTIVE", null)));
        StepVerifier.create(service.removeDriverFromFleet(fleet, driverId, manager))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_008")).verify();
    }

    @Test
    @DisplayName("Removing a free driver detaches his vehicle and clears his fleet")
    void remove_success() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "ACTIVE", vehicleId)));
        when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle(fleet, "AVAILABLE")));
        when(vehicles.saveLocalData(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        StepVerifier.create(service.removeDriverFromFleet(fleet, driverId, manager)).verifyComplete();
        verify(drivers).updateVehicleAssignment(driverId, null);
        verify(drivers).updateFleetAssignment(driverId, null);
        verify(vehicles).saveLocalData(argThat(v -> v.currentDriverId() == null));
        assertTrue(db.ran("INSERT INTO fleet.notifications"), "driver is told his vehicle was withdrawn");
    }

    @Test
    @DisplayName("Assigning an unknown vehicle fails with VEH not found")
    void assign_unknownVehicle() {
        StepVerifier.create(service.assignVehicle(driverId, vehicleId, manager, "t"))
                .expectErrorSatisfies(e -> assertInstanceOf(VehicleException.class, e)).verify();
    }

    @Test
    @DisplayName("A retired or immobilised vehicle cannot become a regular vehicle")
    void assign_notDispatchable() {
        when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle(fleet, "IMMOBILIZED")));
        StepVerifier.create(service.assignVehicle(driverId, vehicleId, manager, "t"))
                .expectErrorSatisfies(e -> assertInstanceOf(VehicleException.class, e)).verify();
        when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle(fleet, "RETIRED")));
        StepVerifier.create(service.assignVehicle(driverId, vehicleId, manager, "t"))
                .expectErrorSatisfies(e -> assertInstanceOf(VehicleException.class, e)).verify();
    }

    @Test
    @DisplayName("Driver and vehicle must belong to the same fleet")
    void assign_fleetMismatch() {
        when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle(fleet, "AVAILABLE")));
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(otherFleet, "ACTIVE", null)));
        StepVerifier.create(service.assignVehicle(driverId, vehicleId, manager, "t"))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_008")).verify();
    }

    @Test
    @DisplayName("No reassignment while the driver or the vehicle is on a trip")
    void assign_tripInProgress() {
        when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle(fleet, "AVAILABLE")));
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "ACTIVE", null)));
        when(tripRepository.existsInProgressTripForVehicle(eq(vehicleId), any())).thenReturn(Mono.just(true));
        StepVerifier.create(service.assignVehicle(driverId, vehicleId, manager, "t"))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_004")).verify();
    }

    @Test
    @DisplayName("Assigning a vehicle frees the previous holder, syncs remotely and notifies both drivers")
    void assign_success() {
        UUID previousVehicle = UUID.randomUUID();
        UUID previousDriver = UUID.randomUUID();
        when(vehicles.getLocalDataById(any())).thenReturn(Mono.just(vehicle(fleet, "AVAILABLE")));
        when(vehicles.saveLocalData(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "ACTIVE", previousVehicle)));
        when(drivers.findByAssignedVehicleId(vehicleId))
                .thenReturn(Mono.just(new Driver(previousDriver, fleet, "L2", "ACTIVE", vehicleId, null, null)));

        StepVerifier.create(service.assignVehicle(driverId, vehicleId, manager, "t")).verifyComplete();

        verify(drivers).updateVehicleAssignment(previousDriver, null);
        verify(drivers).updateVehicleAssignment(driverId, vehicleId);
        verify(externalVehiclePort).assignDriverRemote(vehicleId, driverId, "t");
        assertEquals(2, db.count("INSERT INTO fleet.notifications"));
        assertTrue(db.last("INSERT INTO fleet.notifications").bindings().get("message").toString().contains("LT 123 AB"));
    }

    @Test
    @DisplayName("Unassigning a driver without vehicle does nothing")
    void unassign_noVehicle() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "ACTIVE", null)));
        StepVerifier.create(service.unassignVehicle(driverId, manager)).verifyComplete();
        verify(drivers, never()).updateVehicleAssignment(any(), any());
    }

    @Test
    @DisplayName("Enriched driver view combines fleet name, vehicle label, trip flag and employment")
    void enrichedViews() {
        UUID tripDriver = driverId;
        Driver d = driver(fleet, "ACTIVE", vehicleId);
        when(drivers.findById(driverId)).thenReturn(Mono.just(d));
        when(drivers.findAllByFleetId(fleet)).thenReturn(Flux.just(d));
        when(accessScope.isOrganizationAdmin(manager)).thenReturn(Mono.just(false));
        when(tripRepository.findActiveTripDriverIds()).thenReturn(Flux.just(tripDriver));
        when(tripRepository.existsInProgressTripForDriver(eq(driverId), any())).thenReturn(Mono.just(true));
        FleetEntity f = new FleetEntity();
        f.setName("North");
        when(fleetRepository.findById(fleet)).thenReturn(Mono.just(f));
        when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle(fleet, "AVAILABLE")));
        UserLocalEntity u = new UserLocalEntity();
        u.setId(driverId);
        u.setPhone("677");
        u.setFirstName("John");
        when(userRepo.findById(driverId)).thenReturn(Mono.just(u));
        DriverEntity entity = new DriverEntity();
        entity.setHireDate(LocalDate.of(2025, 1, 1));
        when(driverRepository.findById(driverId)).thenReturn(Mono.just(entity));

        StepVerifier.create(service.getDriverEnriched(driverId))
                .assertNext(r -> {
                    assertEquals("North", r.fleetName());
                    assertEquals("Toyota Hilux (LT 123 AB)", r.assignedVehicleLabel());
                    assertEquals("677", r.phone());
                })
                .verifyComplete();
        StepVerifier.create(service.getDriversEnriched(fleet, null, manager)).expectNextCount(1).verifyComplete();
    }

    @Test
    @DisplayName("Enriched view of an unknown driver fails with DRV_018")
    void enriched_unknown() {
        StepVerifier.create(service.getDriverEnriched(driverId))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_018")).verify();
    }

    private ManagerDriverCreateRequest createRequest(String phone, String password, LocalDate hire) {
        return new ManagerDriverCreateRequest(fleet, " Jean ", " Kamga ", " ce 123  ab ", null, phone, null, password,
                null, hire);
    }

    @Test
    @DisplayName("Creating a driver requires names, licence, phone, plausible hire date and a password")
    void createForManager_validation() {
        StepVerifier.create(service.createDriverForManager(new ManagerDriverCreateRequest(fleet, "", "K", "L", null,
                "6", null, "p", null, null), manager)).expectError(IllegalArgumentException.class).verify();
        StepVerifier.create(service.createDriverForManager(createRequest(" ", "p", null), manager))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_017")).verify();
        StepVerifier.create(service.createDriverForManager(createRequest("699", "p", LocalDate.now().plusMonths(4)), manager))
                .expectError(IllegalArgumentException.class).verify();
        StepVerifier.create(service.createDriverForManager(createRequest("699", null, null), manager))
                .expectError(IllegalArgumentException.class).verify();
    }

    @Test
    @DisplayName("Creating a driver with a licence already used is refused before any Kernel account")
    void createForManager_licenceTaken() {
        DriverEntity other = new DriverEntity();
        other.setUserId(UUID.randomUUID());
        when(driverRepository.findByLicenceNumberNormalized("CE 123 AB")).thenReturn(Mono.just(other));
        StepVerifier.create(service.createDriverForManager(createRequest("699", "p", null), manager))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_001")).verify();
        verify(authPort, never()).registerInRemote(any());
    }

    @Test
    @DisplayName("Creating a driver normalises the licence, uses the default password and a technical email")
    void createForManager_success() {
        ReflectionTestUtils.setField(service, "driverDefaultPassword", "Default#1");
        UUID kernelId = UUID.randomUUID();
        when(authPort.registerInRemote(any())).thenReturn(Mono.just(auth(kernelId)));
        UserLocalEntity u = new UserLocalEntity();
        u.setId(kernelId);
        when(userRepo.findById(kernelId)).thenReturn(Mono.just(u));
        when(drivers.findById(kernelId)).thenReturn(Mono.just(new Driver(kernelId, fleet, "CE 123 AB", "ACTIVE", null, null, null)));

        StepVerifier.create(service.createDriverForManager(createRequest(" 699 ", null, null), manager))
                .assertNext(r -> assertEquals(kernelId, r.userId()))
                .verifyComplete();
        verify(authPort).registerInRemote(argThat(c -> "Default#1".equals(c.password())
                && c.email().endsWith("@fleetman.local") && c.username().startsWith("jean.kamga.")));
        verify(drivers).save(argThat(d -> "CE 123 AB".equals(d.licenceNumber())));
        assertEquals("699", u.getPhone());
    }

    @Test
    @DisplayName("Updating a driver refuses leave statuses, blank phones and moving a departed driver")
    void update_validation() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "ACTIVE", null)));
        StepVerifier.create(service.updateDriverForManager(driverId,
                        new ManagerDriverUpdateRequest(null, null, null, null, null, "ON_LEAVE", null, null), manager))
                .expectError(IllegalArgumentException.class).verify();
        StepVerifier.create(service.updateDriverForManager(driverId,
                        new ManagerDriverUpdateRequest(null, null, null, " ", null, null, null, null), manager))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_017")).verify();
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "LEFT", null)));
        StepVerifier.create(service.updateDriverForManager(driverId,
                        new ManagerDriverUpdateRequest(null, null, null, null, null, null, null, otherFleet), manager))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_016")).verify();
    }

    @Test
    @DisplayName("Updating a driver saves the licence and names and notifies the driver of the changes")
    void update_success() {
        UserLocalEntity u = new UserLocalEntity();
        u.setId(driverId);
        u.setFirstName("Old");
        when(userRepo.findById(driverId)).thenReturn(Mono.just(u));
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "ACTIVE", null)));
        StepVerifier.create(service.updateDriverForManager(driverId,
                        new ManagerDriverUpdateRequest("New", "Name", "n@x.cm", "655", "lic 2", null, "p.png", null), manager))
                .expectNextCount(1)
                .verifyComplete();
        verify(drivers).save(argThat(d -> "LIC 2".equals(d.licenceNumber()) && "p.png".equals(d.photoUrl())));
        assertEquals("New", u.getFirstName());
        assertEquals("655", u.getPhone());
    }

    @Test
    @DisplayName("Departure cannot be in the future nor recorded twice")
    void leave_validation() {
        StepVerifier.create(service.leaveCompany(driverId, LocalDate.now().plusDays(1), null, manager))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_019")).verify();
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "LEFT", null)));
        StepVerifier.create(service.leaveCompany(driverId, null, null, manager))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_016")).verify();
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(null, "ACTIVE", null)));
        StepVerifier.create(service.leaveCompany(driverId, null, null, manager))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_008")).verify();
    }

    @Test
    @DisplayName("Departure records the LEFT employment with a trimmed reason and notifies the driver")
    void leave_success() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "ACTIVE", null)));
        LocalDate day = LocalDate.now().minusDays(2);
        StepVerifier.create(service.leaveCompany(driverId, day, "  resigned ", manager)).expectNextCount(1).verifyComplete();
        verify(drivers).updateEmployment(driverId, "LEFT", null, day, "resigned");
        assertTrue(db.ran("INSERT INTO fleet.notifications"));
    }

    @Test
    @DisplayName("Reinstating a departed driver checks the fleet manager plan and reactivates him")
    void reinstate() {
        UUID fleetManager = UUID.randomUUID();
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "LEFT", null)));
        FleetEntity f = new FleetEntity();
        f.setManagerId(fleetManager);
        when(fleetRepository.findById(fleet)).thenReturn(Mono.just(f));
        StepVerifier.create(service.reinstate(driverId, manager)).expectNextCount(1).verifyComplete();
        verify(planLimitGuard).assertCanCreateDriver(fleetManager);
        verify(drivers).updateEmployment(eq(driverId), eq("ACTIVE"), any(), isNull(), isNull());
    }

    @Test
    @DisplayName("Reinstating an active driver changes nothing")
    void reinstate_active() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "ACTIVE", null)));
        StepVerifier.create(service.reinstate(driverId, manager)).expectNextCount(1).verifyComplete();
        verify(drivers, never()).updateEmployment(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("A driver with history cannot be deleted")
    void delete_withHistory() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "ACTIVE", null)));
        db.on("AS used", row("used", true));
        StepVerifier.create(service.deleteDriverForManager(driverId, manager))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_020")).verify();
    }

    @Test
    @DisplayName("A fleetless driver cannot be deleted by a manager")
    void delete_noFleet() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(null, "ACTIVE", null)));
        StepVerifier.create(service.deleteDriverForManager(driverId, manager))
                .expectError(AccessDeniedException.class).verify();
    }

    @Test
    @DisplayName("Deleting a driver record created by mistake soft-deletes the driver and the user")
    void delete_success() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "ACTIVE", null)));
        db.on("AS used", row("used", false));
        UserLocalEntity u = new UserLocalEntity();
        u.setId(driverId);
        u.setActive(true);
        when(userRepo.findById(driverId)).thenReturn(Mono.just(u));
        StepVerifier.create(service.deleteDriverForManager(driverId, manager)).verifyComplete();
        verify(drivers).softDelete(driverId);
        assertNotNull(u.getDeletedAt());
        assertFalse(u.isActive());
    }

    @Test
    @DisplayName("Searching a driver by username or email")
    void search() {
        UserLocalEntity u = new UserLocalEntity();
        u.setId(driverId);
        u.setEmail("john@x.cm");
        when(userRepo.findAll()).thenReturn(Flux.just(u));
        when(drivers.findById(driverId)).thenReturn(Mono.just(driver(fleet, "ACTIVE", null)));
        StepVerifier.create(service.searchDriver("JOHN@x.cm")).expectNextCount(1).verifyComplete();
    }
}
