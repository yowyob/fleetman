package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.FleetException;
import com.yowyob.fleet.domain.exception.VehicleException;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.Fleet;
import com.yowyob.fleet.domain.model.GeofenceZone;
import com.yowyob.fleet.domain.model.Vehicle;
import com.yowyob.fleet.domain.ports.in.ManageBudgetUseCase;
import com.yowyob.fleet.domain.ports.in.ManageDriverUseCase;
import com.yowyob.fleet.domain.ports.out.*;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.FleetEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DriverR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FleetR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.config.KernelTokenHolder;
import com.yowyob.fleet.infrastructure.mappers.FleetMapper;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FleetServiceTest {

    FleetR2dbcRepository repository = Reactive.mock(FleetR2dbcRepository.class);
    FleetMapper mapper = Mappers.getMapper(FleetMapper.class);
    VehiclePersistencePort vehicles = Reactive.mock(VehiclePersistencePort.class);
    DriverPersistencePort drivers = Reactive.mock(DriverPersistencePort.class);
    GeofencePersistencePort geofencePersistence = Reactive.mock(GeofencePersistencePort.class);
    ExternalGeofencePort geofenceApi = Reactive.mock(ExternalGeofencePort.class);
    ManageDriverUseCase driverUseCase = Reactive.mock(ManageDriverUseCase.class);
    VehicleLocalR2dbcRepository vehicleRepo = Reactive.mock(VehicleLocalR2dbcRepository.class);
    DriverR2dbcRepository driverRepo = Reactive.mock(DriverR2dbcRepository.class);
    TripR2dbcRepository tripRepo = Reactive.mock(TripR2dbcRepository.class);
    PlanLimitGuard planLimitGuard = Reactive.mock(PlanLimitGuard.class);
    ExternalOrganizationPort orgPort = Reactive.mock(ExternalOrganizationPort.class);
    KernelTokenHolder tokenHolder = Reactive.mock(KernelTokenHolder.class);
    ExpensePersistencePort expenses = Reactive.mock(ExpensePersistencePort.class);
    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    ResourceAvailabilityService availability = Reactive.mock(ResourceAvailabilityService.class);
    ResourceAccessService resourceAccess = Reactive.mock(ResourceAccessService.class);
    CompanyScopeService companyScope = Reactive.mock(CompanyScopeService.class);
    ManageBudgetUseCase budgets = Reactive.mock(ManageBudgetUseCase.class);
    FakeDb db = new FakeDb();
    FleetAgencyProvisioner provisioner;
    FleetService service;

    final Map<UUID, FleetEntity> store = new HashMap<>();
    final UUID manager = UUID.randomUUID();
    final UUID admin = UUID.randomUUID();
    final UUID company = UUID.randomUUID();
    final UUID vehicleId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        provisioner = new FleetAgencyProvisioner(orgPort, tokenHolder, db.client);
        service = new FleetService(repository, mapper, vehicles, drivers, geofencePersistence, geofenceApi, driverUseCase,
                vehicleRepo, driverRepo, tripRepo, planLimitGuard, orgPort, tokenHolder, expenses, accessScope, availability,
                resourceAccess, companyScope, budgets, db.client, provisioner);
        when(repository.save(any())).thenAnswer(inv -> {
            FleetEntity f = inv.getArgument(0);
            store.put(f.getId(), f);
            return Mono.just(f);
        });
        when(repository.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(store.get(inv.<UUID>getArgument(0))));
        when(repository.findAllByOrganizationAdminId(any())).thenAnswer(inv -> Flux.fromIterable(store.values()));
        when(companyScope.requireOwnCompany(admin)).thenReturn(Mono.just(company));
        when(vehicleRepo.countByFleetId(any())).thenReturn(Mono.just(0L));
        when(driverRepo.countByFleetId(any())).thenReturn(Mono.just(0L));
        when(availability.vehicleHasOpenCommitments(any())).thenReturn(Mono.just(false));
        when(vehicles.saveLocalData(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        managerRow("ACTIVE", true);
    }

    private void managerRow(String status, boolean active) {
        db.on("fm.created_by_admin_id AS company_id", row("company_id", company, "account_status", status, "is_active", active));
    }

    private FleetEntity fleet(String name, UUID managerId) {
        FleetEntity f = new FleetEntity();
        f.setId(UUID.randomUUID());
        f.setName(name);
        f.setManagerId(managerId);
        f.setCompanyId(company);
        f.setMonthlyBudget(new BigDecimal("500000"));
        store.put(f.getId(), f);
        return f;
    }

    private Vehicle vehicle(UUID fleetId) {
        return new Vehicle(vehicleId, fleetId, manager, null, null, "LT 1", null, null, null, null, null, null, null,
                null, null, null, "AVAILABLE", null, null, null, List.of(), null, null, null, "geo-1", null);
    }

    private static void assertCode(Throwable e, DomainException expected) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(expected.getBusinessCode(), ((DomainException) e).getBusinessCode());
    }

    private Fleet domain(String name) {
        return new Fleet(null, null, name, "699", new BigDecimal("500000"), null, null, null);
    }

    @Test
    @DisplayName("A manager's fleet is saved locally when Kernel organisation sync is off")
    void createFleet_local() {
        StepVerifier.create(service.createFleet(domain("North"), manager))
                .assertNext(f -> {
                    assertEquals("North", f.name());
                    assertEquals(manager, f.managerId());
                    assertNull(f.kernelOrganizationId());
                })
                .verifyComplete();
        verify(planLimitGuard).assertCanCreateFleet(manager);
    }

    @Test
    @DisplayName("With Kernel sync the fleet becomes an agency of the company's organisation (owner token without a caller)")
    void createFleet_kernelAgency() {
        UUID org = UUID.randomUUID();
        UUID agency = UUID.randomUUID();
        when(companyScope.resolveCompanyId(manager)).thenReturn(Mono.just(company));
        db.on("SELECT kernel_organization_id FROM fleet.companies", row("kernel_organization_id", org));
        when(orgPort.isEnabled()).thenReturn(true);
        when(tokenHolder.getValidAccessToken()).thenReturn(Mono.just("owner"));
        when(orgPort.createAgency(eq(org), any(), eq("owner"))).thenReturn(Mono.just(
                new ExternalOrganizationPort.AgencyInfo(agency, org, "FM-NORTH", "North", "ACTIVE")));
        StepVerifier.create(service.createFleet(domain("North & South fleet!!"), manager))
                .assertNext(f -> {
                    assertEquals(org, f.kernelOrganizationId());
                    assertEquals(agency, f.kernelAgencyId());
                })
                .verifyComplete();
        verify(orgPort).createAgency(eq(org), argThat(c -> c.code().startsWith("FM-NORTH-SOUTH-FLE") && "North & South fleet!!".equals(c.name())),
                eq("owner"));
        var link = db.last("SET kernel_agency_id = :a").bindings();
        assertEquals(agency, link.get("a"));
        assertEquals(org, link.get("o"));
        assertEquals(company, store.values().iterator().next().getCompanyId());
    }

    @Test
    @DisplayName("The caller's own token is preferred; the owner token is the fallback when the Kernel refuses it")
    void createFleet_callerTokenThenOwner() {
        UUID org = UUID.randomUUID();
        UUID agency = UUID.randomUUID();
        when(companyScope.resolveCompanyId(manager)).thenReturn(Mono.just(company));
        db.on("SELECT kernel_organization_id FROM fleet.companies", row("kernel_organization_id", org));
        when(orgPort.isEnabled()).thenReturn(true);
        when(tokenHolder.getValidAccessToken()).thenReturn(Mono.just("owner"));
        when(orgPort.createAgency(eq(org), any(), eq("admin-token"))).thenReturn(Mono.just(
                new ExternalOrganizationPort.AgencyInfo(agency, org, "FM-A", "A", "ACTIVE")));
        var auth = new UsernamePasswordAuthenticationToken("u", "admin-token", List.of());
        StepVerifier.create(service.createFleet(domain("A"), manager)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
                .assertNext(f -> assertEquals(agency, f.kernelAgencyId())).verifyComplete();
        verify(orgPort, never()).createAgency(any(), any(), eq("owner"));

        when(orgPort.createAgency(eq(org), any(), eq("admin-token"))).thenReturn(Mono.error(new IllegalStateException("403")));
        when(orgPort.createAgency(eq(org), any(), eq("owner"))).thenReturn(Mono.just(
                new ExternalOrganizationPort.AgencyInfo(agency, org, "FM-B", "B", "ACTIVE")));
        StepVerifier.create(service.createFleet(domain("B"), manager)
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
                .assertNext(f -> assertEquals(agency, f.kernelAgencyId())).verifyComplete();
        verify(orgPort).createAgency(any(), any(), eq("owner"));
    }

    @Test
    @DisplayName("A Kernel failure keeps the fleet locally, agency empty, reason stored for the retry")
    void createFleet_kernelFailureKeepsLocalFleet() {
        UUID org = UUID.randomUUID();
        when(companyScope.resolveCompanyId(manager)).thenReturn(Mono.just(company));
        db.on("SELECT kernel_organization_id FROM fleet.companies", row("kernel_organization_id", org));
        when(orgPort.isEnabled()).thenReturn(true);
        when(tokenHolder.getValidAccessToken()).thenReturn(Mono.just("owner"));
        when(orgPort.createAgency(any(), any(), any())).thenReturn(Mono.error(new IllegalStateException("Kernel down")));
        StepVerifier.create(service.createFleet(domain("North"), manager))
                .assertNext(f -> {
                    assertEquals("North", f.name());
                    assertNull(f.kernelAgencyId());
                })
                .verifyComplete();
        assertEquals("Kernel down", db.last("SET kernel_agency_sync_error").bindings().get("e"));
        assertFalse(db.ran("SET kernel_agency_id = :a"));
        assertEquals(1, store.size());
    }

    @Test
    @DisplayName("A company without One ID organisation: fleet saved, no Kernel call, reason stored")
    void createFleet_companyWithoutOrganisation() {
        when(companyScope.resolveCompanyId(manager)).thenReturn(Mono.just(company));
        db.on("SELECT kernel_organization_id FROM fleet.companies", row("kernel_organization_id", null));
        when(orgPort.isEnabled()).thenReturn(true);
        StepVerifier.create(service.createFleet(domain("North"), manager))
                .assertNext(f -> assertNull(f.kernelAgencyId())).verifyComplete();
        verify(orgPort, never()).createAgency(any(), any(), any());
        assertTrue(db.ran("SET kernel_agency_sync_error"));
    }

    @Test
    @DisplayName("Admin creation creates the agency last, so the entity writes do not erase it")
    void createAsAdmin_kernelAgency() {
        UUID org = UUID.randomUUID();
        UUID agency = UUID.randomUUID();
        db.on("SELECT kernel_organization_id FROM fleet.companies", row("kernel_organization_id", org));
        when(orgPort.isEnabled()).thenReturn(true);
        when(tokenHolder.getValidAccessToken()).thenReturn(Mono.just("owner"));
        when(orgPort.createAgency(eq(org), any(), eq("owner"))).thenReturn(Mono.just(
                new ExternalOrganizationPort.AgencyInfo(agency, org, "FM-S", "South", "ACTIVE")));
        StepVerifier.create(service.createFleetAsAdmin(domain("South"), manager, admin))
                .assertNext(f -> assertEquals(agency, f.kernelAgencyId())).verifyComplete();
        // L'entité sauvegardée après coup aurait remis kernel_agency_id à null : le lien SQL passe après.
        var inOrder = inOrder(budgets);
        inOrder.verify(budgets).ensureFleetEnvelope(any());
        assertTrue(db.ran("SET kernel_agency_id = :a"));
        assertTrue(store.values().stream().allMatch(e -> company.equals(e.getCompanyId())));
    }

    @Test
    @DisplayName("Admin creation needs an active manager of the company and a unique name; it sets the envelope")
    void createAsAdmin() {
        StepVerifier.create(service.createFleetAsAdmin(domain("A"), null, admin))
                .expectErrorSatisfies(e -> assertCode(e, FleetException.managerRequired())).verify();
        fleet("North", manager);
        StepVerifier.create(service.createFleetAsAdmin(domain(" north "), manager, admin))
                .expectErrorSatisfies(e -> assertCode(e, FleetException.nameTaken("x"))).verify();
        StepVerifier.create(service.createFleetAsAdmin(domain(" "), manager, admin))
                .expectError(FleetException.class).verify();
        StepVerifier.create(service.createFleetAsAdmin(domain("South"), manager, admin))
                .assertNext(f -> assertEquals("South", f.name())).verifyComplete();
        assertTrue(store.values().stream().allMatch(f -> company.equals(f.getCompanyId())));
        verify(budgets).ensureFleetEnvelope(any());
        managerRow("SUSPENDED", true);
        StepVerifier.create(service.createFleetAsAdmin(domain("East"), manager, admin))
                .expectErrorSatisfies(e -> assertCode(e, FleetException.managerNotActive())).verify();
        db.on("fm.created_by_admin_id AS company_id", row("company_id", UUID.randomUUID(), "account_status", "ACTIVE", "is_active", true));
        StepVerifier.create(service.createFleetAsAdmin(domain("East"), manager, admin))
                .expectErrorSatisfies(e -> assertCode(e, FleetException.managerNotInCompany())).verify();
    }

    @Test
    @DisplayName("Transferring fleets: same company, another manager, no open commitments")
    void assignFleetsToManager() {
        UUID target = UUID.randomUUID();
        FleetEntity f1 = fleet("A", manager);
        when(repository.findAllById(anyIterable())).thenAnswer(inv -> Flux.fromIterable(store.values()));
        db.on("AS busy", row("busy", false));
        StepVerifier.create(service.assignFleetsToManager(List.of(f1.getId()), target, admin)).verifyComplete();
        assertEquals(target, f1.getManagerId());
        verify(vehicleRepo).reassignManagerForFleet(f1.getId(), target);
        assertTrue(db.ran("UPDATE fleet.schedules SET manager_id"));
        StepVerifier.create(service.assignFleetsToManager(List.of(f1.getId()), target, admin))
                .expectErrorSatisfies(e -> assertCode(e, FleetException.sameManager())).verify();
        db.on("AS busy", row("busy", true));
        StepVerifier.create(service.assignFleetsToManager(List.of(f1.getId()), manager, admin))
                .expectErrorSatisfies(e -> assertCode(e, FleetException.openCommitments("A"))).verify();
        f1.setCompanyId(UUID.randomUUID());
        StepVerifier.create(service.assignFleetsToManager(List.of(f1.getId()), manager, admin))
                .expectErrorSatisfies(e -> assertCode(e, FleetException.accessDenied())).verify();
        StepVerifier.create(service.assignFleetsToManager(List.of(f1.getId(), UUID.randomUUID()), manager, admin))
                .expectErrorSatisfies(e -> assertCode(e, FleetException.notFound(null))).verify();
    }

    @Test
    @DisplayName("Reading a fleet checks access and existence and enriches from the Kernel when linked")
    void getFleet() {
        FleetEntity f = fleet("North", manager);
        f.setKernelOrganizationId(UUID.randomUUID());
        when(orgPort.isEnabled()).thenReturn(true);
        when(tokenHolder.getValidAccessToken()).thenReturn(Mono.just("tok"));
        when(orgPort.getOrganization(any(), any())).thenReturn(Mono.error(new RuntimeException("kernel down")));
        StepVerifier.create(service.getFleetById(f.getId(), manager, false))
                .assertNext(x -> assertEquals("North", x.name())).verifyComplete();
        f.setDeletedAt(Instant.now());
        StepVerifier.create(service.getFleetById(f.getId(), manager, false)).expectError(FleetException.class).verify();
        StepVerifier.create(service.getFleetById(UUID.randomUUID(), manager, false)).expectError(FleetException.class).verify();
    }

    @Test
    @DisplayName("Fleet lists hide deleted fleets and count vehicles")
    void getFleets() {
        FleetEntity f = fleet("North", manager);
        FleetEntity gone = fleet("Old", manager);
        gone.setDeletedAt(Instant.now());
        when(repository.findAllByManagerId(manager)).thenReturn(Flux.just(f, gone));
        when(vehicleRepo.countByFleetId(f.getId())).thenReturn(Mono.just(4L));
        StepVerifier.create(service.getFleets(manager, false))
                .assertNext(x -> assertEquals(4, x.vehicleCount())).verifyComplete();
        StepVerifier.create(service.getFleets(admin, true)).expectNextCount(1).verifyComplete();
    }

    @Test
    @DisplayName("Updating a fleet trims the name, keeps it unique and refreshes the envelope")
    void updateFleet() {
        FleetEntity f = fleet("North", manager);
        fleet("South", manager);
        StepVerifier.create(service.updateFleet(f.getId(), domain("SOUTH"), manager, false))
                .expectError(FleetException.class).verify();
        StepVerifier.create(service.updateFleet(f.getId(), new Fleet(null, null, " Centre ", "677", BigDecimal.TEN, null, null, null), manager, false))
                .assertNext(x -> assertEquals("Centre", x.name())).verifyComplete();
        assertEquals("677", f.getPhoneNumber());
        verify(budgets).ensureFleetEnvelope(f.getId());
        StepVerifier.create(service.updateFleet(UUID.randomUUID(), domain("x"), manager, false)).expectError(FleetException.class).verify();
    }

    @Test
    @DisplayName("Only an empty fleet can be deleted (soft delete)")
    void deleteFleet() {
        FleetEntity f = fleet("North", manager);
        when(vehicleRepo.countByFleetId(f.getId())).thenReturn(Mono.just(1L));
        StepVerifier.create(service.deleteFleet(f.getId(), manager, false))
                .expectErrorSatisfies(e -> assertCode(e, FleetException.cannotDeleteNotEmpty())).verify();
        when(vehicleRepo.countByFleetId(f.getId())).thenReturn(Mono.just(0L));
        StepVerifier.create(service.deleteFleet(f.getId(), manager, false)).verifyComplete();
        assertNotNull(f.getDeletedAt());
        StepVerifier.create(service.deleteFleet(f.getId(), manager, false)).expectError(FleetException.class).verify();
    }

    @Test
    @DisplayName("Statistics combine drivers, distance, vehicle statuses and the month's approved expenses")
    void statistics() {
        FleetEntity f = fleet("North", manager);
        when(driverRepo.countByFleetId(f.getId())).thenReturn(Mono.just(3L));
        when(tripRepo.getTotalDistanceByFleetId(f.getId())).thenReturn(Mono.just(1250.5));
        when(vehicleRepo.countByFleetIdAndStatus(eq(f.getId()), any())).thenReturn(Mono.just(1L));
        when(vehicleRepo.countByFleetId(f.getId())).thenReturn(Mono.just(3L));
        when(expenses.getTotalApprovedByFleetAndMonth(eq(f.getId()), any(), any())).thenReturn(Mono.just(new BigDecimal("75000")));
        StepVerifier.create(service.getFleetStatistics(f.getId(), manager, false))
                .assertNext(s -> {
                    assertEquals(3L, s.totalDrivers());
                    assertEquals(1250.5, s.totalKmTraveled());
                    assertEquals(1L, s.vehicleStatusDistribution().get("ON_TRIP"));
                    assertEquals(new BigDecimal("75000"), s.budgetConsumed());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("Fleet vehicle operations require the fleet manager; moving a vehicle syncs fleet zones")
    void vehicles() {
        FleetEntity f = fleet("North", manager);
        when(repository.existsByIdAndManagerId(f.getId(), manager)).thenReturn(Mono.just(true));
        when(repository.existsByIdAndManagerId(f.getId(), admin)).thenReturn(Mono.just(false));
        StepVerifier.create(service.getFleetVehicles(f.getId(), admin))
                .expectErrorSatisfies(e -> assertCode(e, FleetException.accessDenied())).verify();
        VehicleLocalEntity ve = new VehicleLocalEntity();
        ve.setId(vehicleId);
        when(vehicleRepo.findByFleetId(f.getId())).thenReturn(Flux.just(ve));
        when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle(UUID.randomUUID())));
        StepVerifier.create(service.getFleetVehicles(f.getId(), manager)).expectNextCount(1).verifyComplete();

        UUID zone = UUID.randomUUID();
        when(geofencePersistence.findByFleetId(f.getId())).thenReturn(Flux.just(new GeofenceZone(zone, f.getId(), manager,
                "Z", null, "POLYGON", null, null, null, false, null, null, null, false, null, null, null, true, null, null, null)));
        when(geofenceApi.addVehicleToZone(any(), any(), any())).thenReturn(Mono.error(new RuntimeException("x")));
        StepVerifier.create(service.assignVehicle(f.getId(), vehicleId, manager)).verifyComplete();
        verify(vehicles).saveLocalData(argThat(v -> f.getId().equals(v.fleetId()) && manager.equals(v.managerId())));
        verify(geofenceApi).addVehicleToZone("geo-1", zone, "POLYGON");

        when(availability.vehicleHasOpenCommitments(vehicleId)).thenReturn(Mono.just(true));
        StepVerifier.create(service.assignVehicle(f.getId(), vehicleId, manager))
                .expectErrorSatisfies(e -> assertCode(e, VehicleException.openCommitments())).verify();
        StepVerifier.create(service.detachVehicle(f.getId(), vehicleId, manager)).expectError(FleetException.class).verify();
        when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.just(vehicle(f.getId())));
        when(availability.vehicleHasOpenCommitments(vehicleId)).thenReturn(Mono.just(false));
        StepVerifier.create(service.detachVehicle(f.getId(), vehicleId, manager)).verifyComplete();
        verify(vehicles).saveLocalData(argThat(v -> v.fleetId() == null));
        when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.empty());
        StepVerifier.create(service.detachVehicle(f.getId(), vehicleId, manager)).expectError(FleetException.class).verify();
    }

    @Test
    @DisplayName("Driver operations delegate to the driver use case after the fleet ownership check")
    void drivers() {
        FleetEntity f = fleet("North", manager);
        when(repository.existsByIdAndManagerId(f.getId(), manager)).thenReturn(Mono.just(true));
        Driver d = new Driver(UUID.randomUUID(), f.getId(), "L", "ACTIVE", null, null, null);
        when(drivers.findAllByFleetId(f.getId())).thenReturn(Flux.just(d));
        StepVerifier.create(service.getFleetDrivers(f.getId(), manager)).expectNext(d).verifyComplete();
        StepVerifier.create(service.recruitDriver(f.getId(), "x@y", manager))
                .expectErrorSatisfies(e -> assertCode(e, FleetException.recruitmentFailed("x"))).verify();
        when(driverUseCase.searchDriver("x@y")).thenReturn(Mono.just(d));
        StepVerifier.create(service.recruitDriver(f.getId(), "x@y", manager)).verifyComplete();
        verify(driverUseCase).attachDriverToFleet(d.userId(), f.getId(), manager);
        StepVerifier.create(service.detachDriver(f.getId(), d.userId(), manager)).verifyComplete();
        verify(driverUseCase).removeDriverFromFleet(f.getId(), d.userId(), manager);
        service.registerDriverInFleet(f.getId(), null, manager);
        verify(driverUseCase).registerDriver(f.getId(), null, manager);
    }
}
