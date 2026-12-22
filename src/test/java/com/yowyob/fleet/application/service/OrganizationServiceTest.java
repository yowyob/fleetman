package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.AdminException;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.OrganizationDtos;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.*;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.*;
import com.yowyob.fleet.infrastructure.mappers.FleetMapper;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Company (organisation) read models and profile maintenance. */
class OrganizationServiceTest {

    PlatformAdminR2dbcRepository platformAdminRepo = Reactive.mock(PlatformAdminR2dbcRepository.class);
    FleetManagerR2dbcRepository managerRepo = Reactive.mock(FleetManagerR2dbcRepository.class);
    CompanyR2dbcRepository companyRepo = Reactive.mock(CompanyR2dbcRepository.class);
    UserLocalR2dbcRepository userRepo = Reactive.mock(UserLocalR2dbcRepository.class);
    FleetR2dbcRepository fleetRepo = Reactive.mock(FleetR2dbcRepository.class);
    VehicleLocalR2dbcRepository vehicleRepo = Reactive.mock(VehicleLocalR2dbcRepository.class);
    VehicleTypeR2dbcRepository vehicleTypeRepo = Reactive.mock(VehicleTypeR2dbcRepository.class);
    OperationalParameterR2dbcRepository operationalRepo = Reactive.mock(OperationalParameterR2dbcRepository.class);
    DriverR2dbcRepository driverRepo = Reactive.mock(DriverR2dbcRepository.class);
    TripR2dbcRepository tripRepo = Reactive.mock(TripR2dbcRepository.class);
    FuelRechargeR2dbcRepository fuelRepo = Reactive.mock(FuelRechargeR2dbcRepository.class);
    MaintenanceR2dbcRepository maintenanceRepo = Reactive.mock(MaintenanceR2dbcRepository.class);
    IncidentR2dbcRepository incidentRepo = Reactive.mock(IncidentR2dbcRepository.class);
    GeofenceR2dbcRepository zoneRepo = Reactive.mock(GeofenceR2dbcRepository.class);
    FleetMapper fleetMapper = Mappers.getMapper(FleetMapper.class);
    LocalFileStorageService storage = Reactive.mock(LocalFileStorageService.class);
    CompanySiteR2dbcRepository siteRepo = Reactive.mock(CompanySiteR2dbcRepository.class);
    FakeDb db = new FakeDb();
    OrganizationService service;

    final UUID admin = UUID.randomUUID();
    final UUID manager = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final UUID vehicleId = UUID.randomUUID();
    final UUID driverId = UUID.randomUUID();
    final UUID typeId = UUID.randomUUID();
    final CompanyEntity company = new CompanyEntity();

    @BeforeEach
    void setUp() {
        service = new OrganizationService(platformAdminRepo, managerRepo, companyRepo, userRepo, fleetRepo, vehicleRepo,
                vehicleTypeRepo, operationalRepo, driverRepo, tripRepo, fuelRepo, maintenanceRepo, incidentRepo, zoneRepo,
                fleetMapper, storage, siteRepo, db.client);
        UserLocalEntity adminUser = user(admin, "Ada", "Admin");
        adminUser.setPhotoUrl("https://photo");
        when(userRepo.findById(admin)).thenReturn(Mono.just(adminUser));
        when(userRepo.findById(driverId)).thenReturn(Mono.just(user(driverId, "John", "Doe")));
        when(userRepo.findById(manager)).thenReturn(Mono.just(user(manager, "Mary", "Manager")));
        company.setId(admin);
        when(companyRepo.findById(admin)).thenReturn(Mono.just(company));
        when(companyRepo.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
    }

    private UserLocalEntity user(UUID id, String first, String last) {
        UserLocalEntity u = new UserLocalEntity();
        u.setId(id);
        u.setFirstName(first);
        u.setLastName(last);
        u.setPhone("699");
        return u;
    }

    private Authentication auth(UUID id, String... roles) {
        AuthPort.UserDetail detail = new AuthPort.UserDetail(id, "u", "u@x.cm", null, null, null, null, List.of(roles),
                List.of(), null, null, null, null, true, null);
        return new UsernamePasswordAuthenticationToken(detail, null,
                java.util.Arrays.stream(roles).map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList());
    }

    private static void assertCode(Throwable e, DomainException expected) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(expected.getBusinessCode(), ((DomainException) e).getBusinessCode());
    }

    private void managerOf(UUID companyId) {
        FleetManagerEntity m = new FleetManagerEntity();
        m.setUserId(manager);
        m.setCreatedByAdminId(companyId);
        m.setCompanyName("ACME");
        when(managerRepo.findById(manager)).thenReturn(Mono.just(m));
        when(managerRepo.findByCreatedByAdminId(admin)).thenReturn(Flux.just(m));
    }

    // ── Scope resolution ───────────────────────────────────────────────

    @Test
    @DisplayName("An admin resolves to his own company; a manager to the company that created him")
    void resolveOrganization() {
        when(platformAdminRepo.existsById(admin)).thenReturn(Mono.just(true));
        StepVerifier.create(service.resolveOrganizationAdminId(auth(admin, "FLEET_ADMIN"), null)).expectNext(admin).verifyComplete();
        managerOf(admin);
        StepVerifier.create(service.resolveOrganizationAdminId(auth(manager, "FLEET_MANAGER"), null)).expectNext(admin).verifyComplete();
        StepVerifier.create(service.resolveOrganizationAdminId(auth(manager, "FLEET_MANAGER"), admin)).expectNext(admin).verifyComplete();
        UUID other = UUID.randomUUID();
        when(platformAdminRepo.existsById(other)).thenReturn(Mono.just(true));
        StepVerifier.create(service.resolveOrganizationAdminId(auth(manager, "FLEET_MANAGER"), other))
                .expectErrorSatisfies(e -> assertCode(e, AdminException.organizationAccessDenied())).verify();
        StepVerifier.create(service.resolveOrganizationAdminId(auth(UUID.randomUUID(), "FLEET_SUPER_ADMIN"), other))
                .expectNext(other).verifyComplete();
        when(platformAdminRepo.existsById(manager)).thenReturn(Mono.just(false));
        StepVerifier.create(service.resolveOrganizationAdminId(auth(admin, "FLEET_ADMIN"), manager))
                .expectErrorSatisfies(e -> assertCode(e, AdminException.createdByMustBeAdmin())).verify();
        StepVerifier.create(service.resolveOrganizationAdminId(auth(UUID.randomUUID(), "FLEET_MANAGER"), null))
                .expectErrorSatisfies(e -> assertCode(e, AdminException.organizationAccessDenied())).verify();
    }

    @Test
    @DisplayName("Managers are always scoped to themselves; admins keep the optional filter")
    void scopedManager() {
        StepVerifier.create(service.scopedManagerId(auth(admin, "FLEET_ADMIN"), manager)).expectNext(manager).verifyComplete();
        StepVerifier.create(service.scopedManagerId(auth(manager, "FLEET_MANAGER"), UUID.randomUUID())).expectNext(manager).verifyComplete();
        StepVerifier.create(service.scopedManagerId(auth(driverId, "FLEET_DRIVER"), null)).verifyComplete();
    }

    // ── Summary, profile, KPIs ─────────────────────────────────────────

    @Test
    @DisplayName("Summary counts the company resources or a manager's perimeter")
    void summary() {
        when(managerRepo.countByCreatedByAdminId(admin)).thenReturn(Mono.just(2L));
        when(vehicleRepo.countByOrganizationAdminId(admin)).thenReturn(Mono.just(7L));
        StepVerifier.create(service.summary(admin))
                .assertNext(s -> {
                    assertEquals(2L, s.managerCount());
                    assertEquals(7L, s.vehicleCount());
                    assertEquals(0L, s.zoneCount());
                })
                .verifyComplete();
        when(vehicleRepo.countByManagerId(manager)).thenReturn(Mono.just(3L));
        StepVerifier.create(service.summary(admin, manager))
                .assertNext(s -> {
                    assertEquals(1L, s.managerCount());
                    assertEquals(3L, s.vehicleCount());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("Profile falls back to the admin's name and photo and lists missing legal fields")
    void profile() {
        StepVerifier.create(service.profile(admin))
                .assertNext(p -> {
                    assertEquals("Ada Admin", p.organizationName());
                    assertEquals("https://photo", p.logoUrl());
                    assertFalse(p.missingFields().isEmpty());
                    assertTrue(p.completeness() < 100);
                })
                .verifyComplete();
        StepVerifier.create(service.profile(UUID.randomUUID()))
                .expectErrorSatisfies(e -> assertCode(e, AdminException.createdByMustBeAdmin())).verify();
    }

    @Test
    @DisplayName("Updating the legal profile normalises it and propagates the name to managers")
    void updateLegalProfile() {
        StepVerifier.create(service.updateLegalProfile(admin, new OrganizationDtos.UpdateProfileRequest(" ACME Transport ",
                        "ACME SARL", "SARL", "RC/DLA/2020/B/1", "M012345678901A", "LOGISTICS", "Rue 1", "Douala", "CM",
                        "+237699000000", "contact@acme.cm", "https://acme.cm")))
                .assertNext(p -> assertEquals("ACME Transport", p.organizationName()))
                .verifyComplete();
        assertEquals("ACME Transport", company.getName());
        assertEquals("ACME Transport", db.last("UPDATE fleet.fleet_managers SET company_name").bindings().get("name"));
    }

    @Test
    @DisplayName("Name and logo updates; the logo must be an image under 2 MB")
    void logo() {
        StepVerifier.create(service.updateProfile(admin, " New name ", "/api/v1/files/logo.png"))
                .assertNext(p -> assertEquals("/api/v1/files/logo.png", p.logoUrl())).verifyComplete();
        assertEquals("New name", company.getName());
        StepVerifier.create(service.updateLogo(admin, new byte[10], "a.pdf", "application/pdf")).expectError(DomainException.class).verify();
        StepVerifier.create(service.updateLogo(admin, new byte[3 * 1024 * 1024], "a.png", "image/png")).expectError(DomainException.class).verify();
        when(storage.storeBytes(any(), eq("logo.jpg"), eq("image/jpeg"), eq("org-logo")))
                .thenReturn(Mono.just(new LocalFileStorageService.StoredFile("s", "/files/s.jpg", "logo.jpg", "image/jpeg", 10)));
        StepVerifier.create(service.updateLogo(admin, new byte[10], null, "image/jpeg"))
                .assertNext(p -> assertEquals("/files/s.jpg", p.logoUrl())).verifyComplete();
    }

    @Test
    @DisplayName("Organisation chart lists sites, fleets (filtered by manager) and managers")
    void structure() {
        CompanySiteEntity site = new CompanySiteEntity();
        site.setId(UUID.randomUUID());
        site.setName("HQ");
        site.setSiteType("HEAD_OFFICE");
        when(siteRepo.findByCompany(admin)).thenReturn(Flux.just(site));
        when(siteRepo.countFleets(site.getId())).thenReturn(Mono.just(2L));
        db.on("AS drivers", row("id", fleet, "name", "North", "site_id", site.getId(),
                        "manager_id", manager, "manager_name", " ", "account_status", "ACTIVE", "vehicles", 3L, "drivers", 2L),
                row("id", UUID.randomUUID(), "name", "South", "site_id", null, "manager_id", UUID.randomUUID(),
                        "manager_name", "Bob", "account_status", "ACTIVE", "vehicles", 0L, "drivers", 0L));
        db.on("fm.created_by_admin_id = :company", row("user_id", manager, "full_name", "Mary Manager",
                "email", "m@x.cm", "phone", "6", "account_status", "ACTIVE", "fleets", 1L));
        StepVerifier.create(service.structure(admin, null))
                .assertNext(s -> {
                    assertEquals(1, s.sites().size());
                    assertEquals(2, s.fleets().size());
                    assertNull(s.fleets().get(0).managerName());
                    assertEquals(1, s.managers().size());
                })
                .verifyComplete();
        StepVerifier.create(service.structure(admin, manager))
                .assertNext(s -> {
                    assertEquals(1, s.fleets().size());
                    assertTrue(s.managers().isEmpty());
                })
                .verifyComplete();
    }

    private TripEntity trip(String status) {
        TripEntity t = new TripEntity();
        t.setId(UUID.randomUUID());
        t.setStatus(status);
        t.setTripCode("TRJ-" + status);
        t.setVehicleId(vehicleId);
        t.setDriverId(driverId);
        t.setStartDate(LocalDate.of(2026, 11, 1));
        t.setComputedDistanceKm(new BigDecimal("120"));
        return t;
    }

    private IncidentEntity incident(String status) {
        IncidentEntity i = new IncidentEntity();
        i.setId(UUID.randomUUID());
        i.setStatus(status);
        i.setType("ACCIDENT");
        i.setIncidentDateTime(LocalDateTime.of(2026, 11, 3, 10, 0));
        return i;
    }

    @Test
    @DisplayName("KPIs aggregate trips, open incidents, fuel, maintenance and vehicle statuses")
    void kpis() {
        TripEntity done = trip("COMPLETED");
        TripEntity other = trip("SCHEDULED");
        other.setComputedDistanceKm(null);
        other.setDistanceKm(30.0);
        when(tripRepo.findHistoryByOrganizationAdminIdAndManagerId(admin, manager)).thenReturn(Flux.just(done, other));
        when(tripRepo.findAllByFleetManagerId(manager)).thenReturn(Flux.just(done, other));
        when(incidentRepo.findAllByManagerId(manager)).thenReturn(Flux.just(incident("REPORTED"), incident("CLOSED")));
        FuelRechargeEntity fr = new FuelRechargeEntity();
        fr.setPrice(new BigDecimal("30000"));
        fr.setQuantity(new BigDecimal("40"));
        when(fuelRepo.findAllByManagerId(manager)).thenReturn(Flux.just(fr, new FuelRechargeEntity()));
        MaintenanceEntity m = new MaintenanceEntity();
        m.setCost(new BigDecimal("50000"));
        when(maintenanceRepo.findAllByManagerId(manager)).thenReturn(Flux.just(m));
        when(vehicleRepo.countByManagerIdAndStatus(manager, "ON_TRIP")).thenReturn(Mono.just(2L));
        StepVerifier.create(service.kpis(admin, manager))
                .assertNext(k -> {
                    assertEquals(1L, k.completedTrips());
                    assertEquals(1L, k.openIncidents());
                    assertEquals(new BigDecimal("30000"), k.totalFuelCost());
                    assertEquals(2L, k.fuelRechargeCount());
                    assertEquals(new BigDecimal("150.0"), k.totalDistanceKm());
                    assertEquals(2L, k.onTripVehicles());
                })
                .verifyComplete();
        when(tripRepo.findHistoryByOrganizationAdminId(admin)).thenReturn(Flux.just(done));
        when(fuelRepo.sumCostByOrganizationAdminId(admin)).thenReturn(Mono.just(new BigDecimal("9")));
        StepVerifier.create(service.kpis(admin))
                .assertNext(k -> {
                    assertEquals(1L, k.completedTrips());
                    assertEquals(new BigDecimal("9"), k.totalFuelCost());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("Lists map entities of the company or of a manager")
    void lists() {
        FleetEntity f = new FleetEntity();
        f.setId(fleet);
        f.setName("North");
        FleetEntity deleted = new FleetEntity();
        deleted.setId(UUID.randomUUID());
        deleted.setDeletedAt(java.time.Instant.now());
        when(fleetRepo.findAllByOrganizationAdminId(admin)).thenReturn(Flux.just(f));
        when(fleetRepo.findAllByManagerId(manager)).thenReturn(Flux.just(f, deleted));
        StepVerifier.create(service.fleets(admin)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.fleets(admin, manager)).expectNextCount(1).verifyComplete();

        VehicleTypeEntity type = new VehicleTypeEntity();
        type.setId(typeId);
        type.setCode("CAR");
        when(vehicleTypeRepo.findAll()).thenReturn(Flux.just(type));
        VehicleLocalEntity v = new VehicleLocalEntity();
        v.setId(vehicleId);
        v.setVehicleTypeId(typeId);
        v.setLicensePlate("LT 1");
        when(vehicleRepo.findAllByOrganizationAdminId(admin)).thenReturn(Flux.just(v));
        when(vehicleRepo.findAllInAssignedFleets(manager)).thenReturn(Flux.just(v));
        when(vehicleRepo.findRecentByOrganizationAdminId(admin, 50)).thenReturn(Flux.just(v));
        OperationalParameterEntity op = new OperationalParameterEntity();
        op.setFuelLevel("60%");
        when(operationalRepo.findByVehicleId(vehicleId)).thenReturn(Mono.just(op));
        StepVerifier.create(service.vehicles(admin))
                .assertNext(x -> {
                    assertEquals("CAR", x.vehicleTypeLabel());
                    assertEquals("60%", x.fuelLevel());
                })
                .verifyComplete();
        StepVerifier.create(service.vehicles(admin, manager)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.recentVehicles(admin, 500)).expectNextCount(1).verifyComplete();

        DriverEntity d = new DriverEntity();
        d.setUserId(driverId);
        DriverEntity unknown = new DriverEntity();
        unknown.setUserId(UUID.randomUUID());
        when(driverRepo.findAllByOrganizationAdminId(admin)).thenReturn(Flux.just(d, unknown));
        when(driverRepo.findAllByManagerId(manager)).thenReturn(Flux.just(d));
        managerOf(admin);
        StepVerifier.create(service.drivers(admin)).expectNextCount(2).verifyComplete();
        StepVerifier.create(service.people(admin))
                .assertNext(p -> {
                    assertEquals(1, p.managers().size());
                    assertEquals(2, p.drivers().size());
                })
                .verifyComplete();
        StepVerifier.create(service.people(admin, manager)).assertNext(p -> assertEquals(1, p.drivers().size())).verifyComplete();

        when(vehicleRepo.findById(vehicleId)).thenReturn(Mono.just(v));
        TripEntity t = trip("COMPLETED");
        when(tripRepo.findAllByOrganizationAdminId(admin)).thenReturn(Flux.just(t));
        when(tripRepo.findAllByOrganizationAdminIdAndManagerId(admin, manager)).thenReturn(Flux.just(t));
        StepVerifier.create(service.trips(admin, null))
                .assertNext(x -> {
                    assertEquals("LT 1", x.vehicleRegistration());
                    assertEquals("John Doe", x.driverFullName());
                })
                .verifyComplete();
        StepVerifier.create(service.trips(admin, manager)).expectNextCount(1).verifyComplete();

        when(fuelRepo.findAllByOrganizationAdminId(admin)).thenReturn(Flux.just(new FuelRechargeEntity()));
        when(maintenanceRepo.findAllByOrganizationAdminId(admin)).thenReturn(Flux.just(new MaintenanceEntity()));
        when(incidentRepo.findAllByOrganizationAdminId(admin)).thenReturn(Flux.just(incident("REPORTED")));
        GeofenceZoneEntity z = new GeofenceZoneEntity();
        z.setZoneType("c");
        when(zoneRepo.findAllByOrganizationAdminId(admin)).thenReturn(Flux.just(z));
        StepVerifier.create(service.fuelRecharges(admin)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.fuelRecharges(admin, manager)).verifyComplete();
        StepVerifier.create(service.maintenances(admin)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.maintenances(admin, manager)).verifyComplete();
        StepVerifier.create(service.incidents(admin)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.incidents(admin, manager)).verifyComplete();
        StepVerifier.create(service.zones(admin, null)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.zones(admin, manager)).verifyComplete();
    }

    @Test
    @DisplayName("History merges trips and incidents, most recent first")
    void history() {
        TripEntity t = trip("COMPLETED");
        TripEntity cancelled = trip("CANCELLED");
        cancelled.setStartDate(null);
        when(tripRepo.findHistoryByOrganizationAdminId(admin)).thenReturn(Flux.just(t, cancelled));
        when(incidentRepo.findAllByOrganizationAdminId(admin)).thenReturn(Flux.just(incident("REPORTED")));
        StepVerifier.create(service.history(admin).collectList())
                .assertNext(list -> {
                    assertEquals(3, list.size());
                    assertEquals("INCIDENT", list.get(0).kind());
                    assertNull(list.get(2).occurredAt());
                })
                .verifyComplete();
        StepVerifier.create(service.history(admin, manager)).verifyComplete();
    }
}
