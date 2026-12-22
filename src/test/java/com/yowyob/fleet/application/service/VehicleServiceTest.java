package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.model.Coordinates;
import com.yowyob.fleet.domain.model.Fleet;
import com.yowyob.fleet.domain.model.GeofenceZone;
import com.yowyob.fleet.domain.model.Incident;
import com.yowyob.fleet.domain.model.Vehicle;
import com.yowyob.fleet.domain.model.VehicleParameters;
import com.yowyob.fleet.domain.ports.out.*;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.VehicleRequest;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.VehicleRetireRequest;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.DriverEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.OperationalParameterEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleTypeEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.*;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.resources.*;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VehicleServiceTest {

    /** Événements des applications clientes : simulés (réponse vide), vérifiés par les tests dédiés. */
    private final com.yowyob.fleet.application.service.integration.IntegrationEventRecorder events = org.mockito.Mockito.mock(com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.class, inv -> reactor.core.publisher.Mono.empty());


    VehiclePersistencePort local = Reactive.mock(VehiclePersistencePort.class);
    ExternalVehiclePort external = Reactive.mock(ExternalVehiclePort.class);
    ExternalGeofencePort geofencePort = Reactive.mock(ExternalGeofencePort.class);
    GeofencePersistencePort geofencePersistence = Reactive.mock(GeofencePersistencePort.class);
    FleetRepositoryPort fleetRepository = Reactive.mock(FleetRepositoryPort.class);
    VehicleTypeR2dbcRepository typeRepo = Reactive.mock(VehicleTypeR2dbcRepository.class);
    IncidentPersistencePort incidents = Reactive.mock(IncidentPersistencePort.class);
    ManufacturerR2dbcRepository mfrRepo = Reactive.mock(ManufacturerR2dbcRepository.class);
    BrandR2dbcRepository brandRepo = Reactive.mock(BrandR2dbcRepository.class);
    VehicleModelR2dbcRepository modelRepo = Reactive.mock(VehicleModelR2dbcRepository.class);
    VehicleSizeR2dbcRepository sizeRepo = Reactive.mock(VehicleSizeR2dbcRepository.class);
    UsageTypeR2dbcRepository usageRepo = Reactive.mock(UsageTypeR2dbcRepository.class);
    FuelTypeR2dbcRepository fuelRepo = Reactive.mock(FuelTypeR2dbcRepository.class);
    TransmissionTypeR2dbcRepository transRepo = Reactive.mock(TransmissionTypeR2dbcRepository.class);
    VehicleColorR2dbcRepository colorRepo = Reactive.mock(VehicleColorR2dbcRepository.class);
    OperationalParameterR2dbcRepository operationalRepo = Reactive.mock(OperationalParameterR2dbcRepository.class);
    VehicleIllustrationImageR2dbcRepository galleryRepo = Reactive.mock(VehicleIllustrationImageR2dbcRepository.class);
    PlanLimitGuard planLimitGuard = Reactive.mock(PlanLimitGuard.class);
    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    ResourceAvailabilityService availability = Reactive.mock(ResourceAvailabilityService.class);
    TripR2dbcRepository tripRepository = Reactive.mock(TripR2dbcRepository.class);
    VehicleLocalR2dbcRepository vehicleRepository = Reactive.mock(VehicleLocalR2dbcRepository.class);
    DriverR2dbcRepository driverRepository = Reactive.mock(DriverR2dbcRepository.class);
    FakeDb db = new FakeDb();

    VehicleService service;
    final UUID manager = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final UUID vehicleId = UUID.randomUUID();
    final UUID typeId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new VehicleService(local, external, geofencePort, geofencePersistence, fleetRepository, typeRepo,
                incidents, mfrRepo, brandRepo, modelRepo, sizeRepo, usageRepo, fuelRepo, transRepo, colorRepo,
                operationalRepo, galleryRepo, planLimitGuard, accessScope, availability, tripRepository,
                vehicleRepository, driverRepository, db.client, events);
        when(local.saveLocalData(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(tripRepository.existsInProgressTripForVehicle(any(), any())).thenReturn(Mono.just(false));
        when(availability.vehicleHasOpenCommitments(any())).thenReturn(Mono.just(false));
        VehicleTypeEntity type = new VehicleTypeEntity();
        type.setId(typeId);
        type.setCode("CAR");
        type.setLabel("Car");
        when(typeRepo.findById(typeId)).thenReturn(Mono.just(type));
        when(typeRepo.findAll()).thenReturn(Flux.just(type));
        when(vehicleRepository.findAll()).thenReturn(Flux.empty());
    }

    private Vehicle vehicle(String status, UUID driver) {
        return new Vehicle(vehicleId, fleet, manager, driver, typeId, "LT 123 AB", "SN", "Toyota", "Hilux", 2020,
                "MANUAL", "DIESEL", 80.0, 5, 9.0, "white", status, null, null, null, List.of(), null, null, null,
                "geo-1", null);
    }

    private static void assertCode(Throwable e, String code) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(code, ((DomainException) e).getBusinessCode());
    }

    private VehicleRequest request(UUID type, String plate, String fuel, Double tank, String status) {
        return new VehicleRequest(fleet, null, type, null, null, null, null, null, null, null, null, plate, " SN-1 ",
                2021, tank, 5, 8.5, 1200.0, null, null, null, "Toyota", "Hilux", fuel, "Automatique", "Blanc", status);
    }

    // ── Specification rules ─────────────────────────────────────────────

    @Test
    @DisplayName("Specs: fuel and tank are required for a thermal vehicle, not for a trailer or an electric one")
    void validateSpecs_rules() {
        assertDoesNotThrow(() -> VehicleService.validateSpecs("TRAILER", null, null, null, null, null));
        assertDoesNotThrow(() -> VehicleService.validateSpecs("CAR", "ELECTRIC", null, 4, 15.0, 2024));
        assertThrows(DomainException.class, () -> VehicleService.validateSpecs("CAR", null, 50.0, null, null, null));
        assertThrows(DomainException.class, () -> VehicleService.validateSpecs("CAR", "DIESEL", null, null, null, null));
        assertThrows(DomainException.class, () -> VehicleService.validateSpecs("CAR", "DIESEL", 2500.0, null, null, null));
        assertThrows(DomainException.class, () -> VehicleService.validateSpecs("CAR", "DIESEL", 50.0, 0, null, null));
        assertThrows(DomainException.class, () -> VehicleService.validateSpecs("CAR", "DIESEL", 50.0, 4, 120.0, null));
        assertThrows(DomainException.class, () -> VehicleService.validateSpecs("CAR", "DIESEL", 50.0, 4, 8.0, 1900));
    }

    // ── Creation ───────────────────────────────────────────────────────

    @Test
    @DisplayName("Creating a vehicle without type is refused (VHC_021)")
    void create_missingType() {
        StepVerifier.create(service.createVehicle(fleet, request(null, "LT 1", "Diesel", 60.0, null), manager, "t"))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_021")).verify();
    }

    @Test
    @DisplayName("Creating a vehicle with an unknown type is refused")
    void create_unknownType() {
        StepVerifier.create(service.createVehicle(fleet, request(UUID.randomUUID(), "LT 1", "Diesel", 60.0, null), manager, "t"))
                .expectError(DomainException.class).verify();
    }

    @Test
    @DisplayName("A plate already used (ignoring separators and case) is refused")
    void create_plateConflict() {
        VehicleLocalEntity existing = new VehicleLocalEntity();
        existing.setId(UUID.randomUUID());
        existing.setLicensePlate("lt-123-ab");
        when(vehicleRepository.findAll()).thenReturn(Flux.just(existing));
        StepVerifier.create(service.createVehicle(fleet, request(typeId, " lt 123  ab ", "Diesel", 60.0, null), manager, "t"))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_001")).verify();
    }

    @Test
    @DisplayName("A blank plate or an unknown fuel is refused")
    void create_invalidPlateOrFuel() {
        StepVerifier.create(service.createVehicle(fleet, request(typeId, " ", "Diesel", 60.0, null), manager, "t"))
                .expectError(DomainException.class).verify();
        StepVerifier.create(service.createVehicle(fleet, request(typeId, "LT 9", "Kerosene", 60.0, null), manager, "t"))
                .expectError(DomainException.class).verify();
    }

    @Test
    @DisplayName("Creating a vehicle stores normalised values, the odometer line and the geofence id")
    void create_success() {
        Vehicle remote = new Vehicle(vehicleId, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, "photo", null, null, List.of(), null, null, null, null, null);
        when(external.createRemoteVehicle(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(Mono.just(remote));
        when(fleetRepository.findById(fleet)).thenReturn(Mono.just(new Fleet(fleet, manager, "North", null, null, null, 0, UUID.randomUUID())));
        when(geofencePort.registerRemoteVehicle(any())).thenReturn(Mono.just("geo-9"));
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("MAINTENANCE", null)));

        StepVerifier.create(service.createVehicle(null, request(typeId, " lt 9 xy ", "Gasoil", 60.0, "in_maintenance"), manager, "t"))
                .expectNextCount(1).verifyComplete();

        verify(local, atLeastOnce()).saveLocalData(argThat(v -> "LT 9 XY".equals(v.licensePlate()) && "DIESEL".equals(v.fuelType())
                && "AUTOMATIC".equals(v.transmissionType()) && "MAINTENANCE".equals(v.status())
                && "SN-1".equals(v.vehicleSerialNumber()) && vehicleId.equals(v.kernelResourceId())));
        verify(local).saveLocalData(argThat(v -> "geo-9".equals(v.geofenceRemoteId())));
        assertEquals(new BigDecimal("1200.0"), db.last("INSERT INTO fleet.operational_parameters").bindings().get("km"));
    }

    @Test
    @DisplayName("Independent creation uses the fleet manager as owner and fails for an unknown fleet")
    void createIndependent() {
        StepVerifier.create(service.createIndependentVehicle(request(typeId, "LT 1", "Diesel", 60.0, null), manager, "t"))
                .expectError(RuntimeException.class).verify();
        VehicleRequest noFleet = new VehicleRequest(null, null, null, null, null, null, null, null, null, null, null,
                "LT 1", null, null, null, null, null, null, null, null, null, "B", "M", "Diesel", null, null, null);
        StepVerifier.create(service.createIndependentVehicle(noFleet, manager, "t"))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_021")).verify();
        verify(planLimitGuard).assertCanCreateVehicle(manager);
    }

    // ── Reading ────────────────────────────────────────────────────────

    @Test
    @DisplayName("Details prefer the remote data merged into the local cache, then the local copy")
    void details() {
        Vehicle remote = new Vehicle(vehicleId, null, null, null, null, "NEW PLATE", null, "Nissan", null, null, null,
                null, null, null, null, null, null, null, null, null, List.of(), null, null, null, null, null);
        when(external.getExternalVehicleInfo(vehicleId, "t")).thenReturn(Mono.just(remote));
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("AVAILABLE", null)));
        StepVerifier.create(service.getVehicleDetails(vehicleId, "t"))
                .assertNext(v -> {
                    assertEquals("NEW PLATE", v.licensePlate());
                    assertEquals("Nissan", v.brand());
                    assertEquals("Hilux", v.model());
                })
                .verifyComplete();
        when(external.getExternalVehicleInfo(vehicleId, "t")).thenReturn(Mono.empty());
        StepVerifier.create(service.getVehicleDetails(vehicleId, "t")).expectNextCount(1).verifyComplete();
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.empty());
        StepVerifier.create(service.getVehicleDetails(vehicleId, "t")).expectError(DomainException.class).verify();
    }

    @Test
    @DisplayName("Vehicle listing is scoped by admin or manager and filtered by fleet")
    void listing() {
        Vehicle v = vehicle("AVAILABLE", null);
        Vehicle other = new Vehicle(UUID.randomUUID(), UUID.randomUUID(), manager, null, null, "X", null, null, null,
                null, null, null, null, null, null, null, "AVAILABLE", null, null, null, List.of(), null, null, null, null, null);
        when(local.getVehiclesByManager(manager)).thenReturn(Flux.just(v, other));
        when(local.getVehiclesByOrganizationAdminId(manager)).thenReturn(Flux.just(v));
        when(external.getExternalVehicleInfo(any(), any())).thenReturn(Mono.error(new RuntimeException("down")));
        StepVerifier.create(service.getVehicles(manager, false, "t")).expectNextCount(2).verifyComplete();
        StepVerifier.create(service.getVehicles(manager, false, "t", fleet)).expectNext(v).verifyComplete();
        StepVerifier.create(service.getVehicles(manager, true, "t")).expectNext(v).verifyComplete();
    }

    // ── Fleet assignment ───────────────────────────────────────────────

    @Test
    @DisplayName("Assigning a vehicle to a fleet saves it and adds it to every zone of the fleet")
    void assignToFleet() {
        when(fleetRepository.existsByIdAndManagerId(fleet, manager)).thenReturn(Mono.just(true));
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("AVAILABLE", null)));
        UUID zone1 = UUID.randomUUID();
        UUID zone2 = UUID.randomUUID();
        when(geofencePersistence.findByFleetId(fleet)).thenReturn(Flux.just(zone(zone1), zone(zone2)));
        when(geofencePort.addVehicleToZone(eq("geo-1"), eq(zone1), any())).thenReturn(Mono.error(new RuntimeException("x")));
        StepVerifier.create(service.assignVehicleToFleet(fleet, vehicleId, manager)).verifyComplete();
        verify(geofencePort).addVehicleToZone("geo-1", zone2, "CIRCLE");
    }

    @Test
    @DisplayName("Assigning an unknown vehicle to a fleet fails")
    void assignToFleet_unknown() {
        when(fleetRepository.existsByIdAndManagerId(fleet, manager)).thenReturn(Mono.just(false));
        when(accessScope.assertFleetAccess(manager, fleet)).thenReturn(Mono.empty());
        StepVerifier.create(service.assignVehicleToFleet(fleet, vehicleId, manager)).expectError(DomainException.class).verify();
    }

    private GeofenceZone zone(UUID id) {
        return new GeofenceZone(id, fleet, manager, "Z", null, "CIRCLE", 3.8, 11.5, 100.0, false, null, null, null,
                false, null, null, null, true, null, null, null);
    }

    // ── Patch ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("A retired vehicle cannot be modified")
    void patch_retired() {
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("RETIRED", null)));
        StepVerifier.create(service.patchVehicleInfo(vehicleId, Map.of("color", "red"), "t"))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_015")).verify();
    }

    @Test
    @DisplayName("Manual status rules: ON_TRIP is managed by trips, unknown statuses and missing reasons are refused")
    void patch_statusRules() {
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("AVAILABLE", null)));
        StepVerifier.create(service.patchVehicleInfo(vehicleId, Map.of("status", "ON_TRIP"), "t"))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_010")).verify();
        StepVerifier.create(service.patchVehicleInfo(vehicleId, Map.of("status", "FLYING"), "t"))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_011")).verify();
        StepVerifier.create(service.patchVehicleInfo(vehicleId, Map.of("status", "IMMOBILIZED"), "t"))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_014")).verify();
        when(tripRepository.existsInProgressTripForVehicle(eq(vehicleId), any())).thenReturn(Mono.just(true));
        StepVerifier.create(service.patchVehicleInfo(vehicleId, Map.of("status", "MAINTENANCE"), "t"))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_010")).verify();
    }

    @Test
    @DisplayName("A vehicle held by an open serious incident cannot be made available")
    void patch_heldByIncident() {
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("MAINTENANCE", null)));
        Incident incident = new Incident(UUID.randomUUID(), Incident.Type.ACCIDENT, "d", Incident.Severity.CRITICAL,
                null, new Coordinates(1, 1), null, null, vehicleId, null, null, null);
        incident.setVehicleImmobilized(true);
        when(incidents.findByVehicleId(vehicleId)).thenReturn(Flux.just(incident));
        StepVerifier.create(service.patchVehicleInfo(vehicleId, Map.of("status", "available"), "t"))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_012")).verify();
    }

    @Test
    @DisplayName("Moving a vehicle with open commitments to another fleet is refused")
    void patch_fleetChangeWithCommitments() {
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("AVAILABLE", null)));
        when(availability.vehicleHasOpenCommitments(vehicleId)).thenReturn(Mono.just(true));
        StepVerifier.create(service.patchVehicleInfo(vehicleId, Map.of("fleetId", UUID.randomUUID().toString()), "t"))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_009")).verify();
    }

    @Test
    @DisplayName("Patching specs validates them; an invalid number is refused")
    void patch_specs() {
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("AVAILABLE", null)));
        StepVerifier.create(service.patchVehicleInfo(vehicleId, Map.of("tankCapacity", "abc"), "t"))
                .expectError(DomainException.class).verify();
        StepVerifier.create(service.patchVehicleInfo(vehicleId, Map.of("totalSeatNumber", 500), "t"))
                .expectError(DomainException.class).verify();
    }

    @Test
    @DisplayName("A successful patch saves the changes, moves fleet, unlinks the regular driver and sets the status")
    void patch_success() {
        UUID driver = UUID.randomUUID();
        UUID newFleet = UUID.randomUUID();
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("AVAILABLE", driver)));
        when(local.updateLifecycle(any(), any(), any(), any(), any(), any(), any())).thenReturn(Mono.just(vehicle("MAINTENANCE", null)));
        DriverEntity d = new DriverEntity();
        d.setUserId(driver);
        d.setAssignedVehicleId(vehicleId);
        when(driverRepository.findById(driver)).thenReturn(Mono.just(d));
        when(driverRepository.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        VehicleLocalEntity ve = new VehicleLocalEntity();
        ve.setId(vehicleId);
        ve.setCurrentDriverId(driver);
        when(vehicleRepository.findById(vehicleId)).thenReturn(Mono.just(ve));
        when(vehicleRepository.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(external.patchRemoteVehicle(any(), any(), any())).thenReturn(Mono.error(new RuntimeException("kernel down")));

        Map<String, Object> updates = new HashMap<>();
        updates.put("fleetId", newFleet);
        updates.put("status", "MAINTENANCE");
        updates.put("statusReason", "Brakes");
        updates.put("licensePlate", "lt 777 zz");
        updates.put("fuelType", "essence");
        updates.put("tankCapacity", "55,5");
        updates.put("manufacturingYear", "2019");
        updates.put("color", " ");
        updates.put("brand", " Nissan ");
        updates.put("photoUrl", "p.png");
        StepVerifier.create(service.patchVehicleInfo(vehicleId, updates, "t")).expectNextCount(1).verifyComplete();

        verify(local).saveLocalData(argThat(v -> newFleet.equals(v.fleetId()) && v.currentDriverId() == null
                && "LT 777 ZZ".equals(v.licensePlate()) && "GASOLINE".equals(v.fuelType()) && v.tankCapacity() == 55.5
                && v.color() == null && "Nissan".equals(v.brand()) && v.manufacturingYear() == 2019));
        verify(local).updateLifecycle(vehicleId, "MAINTENANCE", "Brakes", null, null, null, null);
        verify(events).vehicleStatusChanged(vehicleId, "AVAILABLE", "MAINTENANCE", "Brakes");
        assertNull(d.getAssignedVehicleId());
        assertNull(ve.getCurrentDriverId());
    }

    // ── Retirement and removal ─────────────────────────────────────────

    @Test
    @DisplayName("Retirement input rules: known type, past date, reason for OTHER, sale price only for a sale")
    void retire_validation() {
        StepVerifier.create(service.retireVehicle(vehicleId, new VehicleRetireRequest(null, "LOST", null, null)))
                .expectError(DomainException.class).verify();
        StepVerifier.create(service.retireVehicle(vehicleId, new VehicleRetireRequest(LocalDate.now().plusDays(1), "SOLD", null, null)))
                .expectError(DomainException.class).verify();
        StepVerifier.create(service.retireVehicle(vehicleId, new VehicleRetireRequest(null, "other", " ", null)))
                .expectError(DomainException.class).verify();
        StepVerifier.create(service.retireVehicle(vehicleId, new VehicleRetireRequest(null, "SCRAPPED", null, BigDecimal.TEN)))
                .expectError(DomainException.class).verify();
    }

    @Test
    @DisplayName("A vehicle on a trip or already retired cannot be retired")
    void retire_guards() {
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("RETIRED", null)));
        StepVerifier.create(service.retireVehicle(vehicleId, new VehicleRetireRequest(null, "SOLD", null, null)))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_015")).verify();
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("AVAILABLE", null)));
        when(availability.vehicleHasOpenCommitments(vehicleId)).thenReturn(Mono.just(true));
        StepVerifier.create(service.retireVehicle(vehicleId, new VehicleRetireRequest(null, "SOLD", null, null)))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_009")).verify();
        when(tripRepository.existsInProgressTripForVehicle(eq(vehicleId), any())).thenReturn(Mono.just(true));
        StepVerifier.create(service.retireVehicle(vehicleId, new VehicleRetireRequest(null, "SOLD", null, null)))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_010")).verify();
    }

    @Test
    @DisplayName("Selling a vehicle records the sale price and unlinks its regular driver")
    void retire_sold() {
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("AVAILABLE", null)));
        DriverEntity d = new DriverEntity();
        d.setUserId(UUID.randomUUID());
        d.setAssignedVehicleId(vehicleId);
        when(driverRepository.findByAssignedVehicleId(vehicleId)).thenReturn(Mono.just(d));
        when(driverRepository.findById(d.getUserId())).thenReturn(Mono.just(d));
        when(driverRepository.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(local.updateLifecycle(any(), any(), any(), any(), any(), any(), any())).thenReturn(Mono.just(vehicle("RETIRED", null)));
        StepVerifier.create(service.retireVehicle(vehicleId, new VehicleRetireRequest(null, "sold", " buyer ", new BigDecimal("5000000"))))
                .expectNextCount(1).verifyComplete();
        verify(local).updateLifecycle(eq(vehicleId), eq("RETIRED"), isNull(), eq(LocalDate.now()), eq("SOLD"), eq("buyer"),
                eq(new BigDecimal("5000000")));
        assertNull(d.getAssignedVehicleId());
    }

    @Test
    @DisplayName("Removal is refused on trip, with open commitments or history, allowed for a mistaken record")
    void remove() {
        db.on("AS used", row("used", true));
        StepVerifier.create(service.removeVehicle(vehicleId, "t")).expectErrorSatisfies(e -> assertCode(e, "VHC_017")).verify();
        db.on("AS used", row("used", false));
        when(external.deleteRemoteVehicle(any(), any())).thenReturn(Mono.error(new RuntimeException("x")));
        StepVerifier.create(service.removeVehicle(vehicleId, "t")).verifyComplete();
        verify(local, atLeastOnce()).deleteLocalData(vehicleId);
        when(availability.vehicleHasOpenCommitments(vehicleId)).thenReturn(Mono.just(true));
        StepVerifier.create(service.removeVehicle(vehicleId, "t")).expectErrorSatisfies(e -> assertCode(e, "VHC_009")).verify();
        when(tripRepository.existsInProgressTripForVehicle(eq(vehicleId), any())).thenReturn(Mono.just(true));
        StepVerifier.create(service.removeVehicle(vehicleId, "t")).expectErrorSatisfies(e -> assertCode(e, "VHC_005")).verify();
    }

    // ── Operational data ───────────────────────────────────────────────

    @Test
    @DisplayName("Fuel level is a percentage and the odometer never goes backwards")
    void operational() {
        OperationalParameterEntity op = new OperationalParameterEntity();
        op.setOdometerReading(new BigDecimal("1000"));
        when(operationalRepo.findByVehicleId(vehicleId)).thenReturn(Mono.just(op));
        when(operationalRepo.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        StepVerifier.create(service.updateOperationalData(vehicleId, Map.of("fuelLevel", "x"))).expectError(DomainException.class).verify();
        StepVerifier.create(service.updateOperationalData(vehicleId, Map.of("fuelLevel", "120"))).expectError(DomainException.class).verify();
        StepVerifier.create(service.updateOperationalData(vehicleId, Map.of("odometerReading", "abc"))).expectError(DomainException.class).verify();
        StepVerifier.create(service.updateOperationalData(vehicleId, Map.of("odometerReading", "900")))
                .expectErrorSatisfies(e -> assertCode(e, "VHC_020")).verify();
        StepVerifier.create(service.updateOperationalData(vehicleId, Map.of("fuelLevel", "62,4%", "odometerReading", "1500")))
                .verifyComplete();
        assertEquals("62%", op.getFuelLevel());
        assertEquals(new BigDecimal("1500"), op.getMileage());
        StepVerifier.create(service.getOperationalData(vehicleId))
                .assertNext(o -> assertNotNull(o)).verifyComplete();
        when(operationalRepo.findByVehicleId(vehicleId)).thenReturn(Mono.empty());
        StepVerifier.create(service.updateOperationalData(vehicleId, Map.of())).expectError(DomainException.class).verify();
    }

    // ── Gallery, parameters and lookups ────────────────────────────────

    @Test
    @DisplayName("Gallery update replaces the images and skips blank URLs")
    void gallery() {
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("AVAILABLE", null)));
        when(galleryRepo.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        StepVerifier.create(service.updateVehicleGallery(vehicleId, "p.png", java.util.Arrays.asList("a", " ", "b"), "t"))
                .expectNextCount(1).verifyComplete();
        verify(local).updateVehiclePhotos(vehicleId, "p.png", null, null);
        verify(galleryRepo, times(2)).save(any());
    }

    @Test
    @DisplayName("Gallery update skips null URLs")
    void gallery_nullEntryIsSkipped() {
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("AVAILABLE", null)));
        when(galleryRepo.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        StepVerifier.create(service.updateVehicleGallery(vehicleId, null, java.util.Arrays.asList("a", null), "t"))
                .expectNextCount(1).verifyComplete();
    }

    @Test
    @DisplayName("Financial and maintenance parameters are saved on the local copy")
    void parameters() {
        when(local.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle("AVAILABLE", null)));
        StepVerifier.create(service.updateFinancialParameters(vehicleId, null, "t")).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.updateMaintenanceParameters(vehicleId, null, "t")).expectNextCount(1).verifyComplete();
        verify(local, times(2)).saveLocalData(any());
    }

    @Test
    @DisplayName("Lookup data maps known resources and rejects unknown ones; the catalog lists every referential")
    void lookups() {
        StepVerifier.create(service.getLocalLookupData("Vehicle-Types"))
                .assertNext(m -> assertEquals("CAR", m.get("code"))).verifyComplete();
        for (String r : List.of("manufacturers", "brands", "models", "sizes", "usages", "fuel-types", "transmissions", "colors")) {
            StepVerifier.create(service.getLocalLookupData(r)).verifyComplete();
        }
        StepVerifier.create(service.getLocalLookupData("planets")).expectError(DomainException.class).verify();
        StepVerifier.create(service.getAllResourcesCatalog())
                .assertNext(c -> assertEquals(9, c.size())).verifyComplete();
    }
}
