package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DocumentException;
import com.yowyob.fleet.domain.exception.FleetException;
import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.model.DocumentCatalog.TargetType;
import com.yowyob.fleet.domain.model.DocumentRules;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.DocumentEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.FleetEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.FleetManagerEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.UserLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.*;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Tenant isolation: who may act on which fleet, vehicle, zone, company and document dossier. */
class AccessScopeServicesTest {

    UserLocalR2dbcRepository userRepo = Reactive.mock(UserLocalR2dbcRepository.class);
    PlatformAdminR2dbcRepository adminRepo = Reactive.mock(PlatformAdminR2dbcRepository.class);
    FleetManagerR2dbcRepository managerRepo = Reactive.mock(FleetManagerR2dbcRepository.class);
    FleetR2dbcRepository fleetRepo = Reactive.mock(FleetR2dbcRepository.class);
    VehicleLocalR2dbcRepository vehicleRepo = Reactive.mock(VehicleLocalR2dbcRepository.class);
    AccessScopeService scope = new AccessScopeService(userRepo, adminRepo, managerRepo, fleetRepo, vehicleRepo);
    FakeDb db = new FakeDb();

    final UUID admin = UUID.randomUUID();
    final UUID manager = UUID.randomUUID();
    final UUID otherManager = UUID.randomUUID();
    final UUID fleetId = UUID.randomUUID();
    final FleetEntity fleet = new FleetEntity();

    @BeforeEach
    void setUp() {
        fleet.setId(fleetId);
        fleet.setManagerId(otherManager);
        when(fleetRepo.findById(fleetId)).thenReturn(Mono.just(fleet));
        when(fleetRepo.existsByIdAndManagerId(any(), any())).thenReturn(Mono.just(false));
        when(fleetRepo.existsByIdAndManagerId(fleetId, otherManager)).thenReturn(Mono.just(true));
        when(adminRepo.existsById(any(UUID.class))).thenReturn(Mono.just(false));
        when(adminRepo.existsById(admin)).thenReturn(Mono.just(true));
        FleetManagerEntity m = new FleetManagerEntity();
        m.setUserId(otherManager);
        m.setCreatedByAdminId(admin);
        when(managerRepo.findById(otherManager)).thenReturn(Mono.just(m));
    }

    @Test
    @DisplayName("Kernel identifiers resolve to the local user; unknown ids are kept; null gives nothing")
    void resolveLocalUserId() {
        UUID kernel = UUID.randomUUID();
        UUID local = UUID.randomUUID();
        UserLocalEntity u = new UserLocalEntity();
        u.setId(local);
        when(userRepo.findByKernelId(kernel)).thenReturn(Mono.just(u));
        StepVerifier.create(scope.resolveLocalUserId(kernel)).expectNext(local).verifyComplete();
        UUID unknown = UUID.randomUUID();
        StepVerifier.create(scope.resolveLocalUserId(unknown)).expectNext(unknown).verifyComplete();
        StepVerifier.create(scope.resolveLocalUserId(null)).verifyComplete();
    }

    @Test
    @DisplayName("The fleet manager and the admin of its company have access; another manager does not")
    void fleetAccess() {
        StepVerifier.create(scope.assertFleetAccess(otherManager, fleetId)).verifyComplete();
        StepVerifier.create(scope.assertFleetAccess(admin, fleetId)).verifyComplete();
        StepVerifier.create(scope.assertFleetAccess(manager, fleetId)).expectError(FleetException.class).verify();
        StepVerifier.create(scope.assertFleetAccess(manager, null)).expectError(FleetException.class).verify();
        StepVerifier.create(scope.assertTripFleetAccess(manager, fleetId)).expectError(TripException.class).verify();
        StepVerifier.create(scope.assertVehicleFleetAccess(manager, fleetId)).expectError(AccessDeniedException.class).verify();
    }

    @Test
    @DisplayName("Company owner or creator of the fleet has access; a foreign admin does not; deleted fleets are not found")
    void fleetAccess_companyAndDeleted() {
        UUID foreignAdmin = UUID.randomUUID();
        when(adminRepo.existsById(foreignAdmin)).thenReturn(Mono.just(true));
        StepVerifier.create(scope.assertFleetAccess(foreignAdmin, fleetId)).expectError(FleetException.class).verify();
        fleet.setCompanyId(foreignAdmin);
        StepVerifier.create(scope.assertFleetAccess(foreignAdmin, fleetId)).verifyComplete();
        fleet.setManagerId(null);
        fleet.setCompanyId(null);
        StepVerifier.create(scope.assertFleetAccess(foreignAdmin, fleetId)).expectError(FleetException.class).verify();
        fleet.setDeletedAt(Instant.now());
        StepVerifier.create(scope.assertFleetAccess(admin, fleetId))
                .expectErrorSatisfies(e -> assertEquals(FleetException.notFound(fleetId).getBusinessCode(),
                        ((FleetException) e).getBusinessCode())).verify();
    }

    @Test
    @DisplayName("Vehicle access: through its fleet, admins only for fleetless vehicles, deleted vehicles refused")
    void vehicleAccess() {
        UUID vehicleId = UUID.randomUUID();
        VehicleLocalEntity v = new VehicleLocalEntity();
        v.setId(vehicleId);
        v.setFleetId(fleetId);
        when(vehicleRepo.findById(vehicleId)).thenReturn(Mono.just(v));
        StepVerifier.create(scope.assertVehicleAccess(otherManager, vehicleId)).verifyComplete();
        v.setFleetId(null);
        StepVerifier.create(scope.assertVehicleAccess(admin, vehicleId)).verifyComplete();
        StepVerifier.create(scope.assertVehicleAccess(manager, vehicleId)).expectError(AccessDeniedException.class).verify();
        v.setDeletedAt(Instant.now());
        StepVerifier.create(scope.assertVehicleAccess(admin, vehicleId)).expectError(AccessDeniedException.class).verify();
    }

    @Test
    @DisplayName("Zone access: owner, fleet scope or admin of the owner's company")
    void zoneAccess() {
        StepVerifier.create(scope.assertZoneAccess(manager, null, manager)).verifyComplete();
        StepVerifier.create(scope.assertZoneAccess(otherManager, fleetId, null)).verifyComplete();
        StepVerifier.create(scope.assertZoneAccess(admin, null, otherManager)).verifyComplete();
        StepVerifier.create(scope.assertZoneAccess(manager, null, otherManager)).expectError(FleetException.class).verify();
        StepVerifier.create(scope.assertZoneAccess(manager, null, null)).expectError(FleetException.class).verify();
        StepVerifier.create(scope.isOrganizationAdmin(admin)).expectNext(true).verifyComplete();
        StepVerifier.create(scope.isOrganizationAdmin(manager)).expectNext(false).verifyComplete();
    }

    @Nested
    @DisplayName("Company scope")
    class Company {

        CompanyScopeService companies = new CompanyScopeService(db.client, scope);

        @Test
        @DisplayName("Company of an actor, admin check and own company requirement")
        void companyScope() {
            UUID company = UUID.randomUUID();
            db.on("AS company_id", row("company_id", company));
            StepVerifier.create(companies.resolveCompanyId(manager)).expectNext(company).verifyComplete();
            db.on("FROM fleet.companies WHERE id = :u) AS ok", row("ok", true));
            StepVerifier.create(companies.isCompanyAdmin(admin)).expectNext(true).verifyComplete();
            StepVerifier.create(companies.requireOwnCompany(admin)).expectNext(admin).verifyComplete();
            db.on("FROM fleet.companies WHERE id = :u) AS ok", row("ok", false));
            StepVerifier.create(companies.requireOwnCompany(manager)).expectError(FleetException.class).verify();
        }
    }

    @Nested
    @DisplayName("Document access and compliance")
    class Documents {

        ResourceAccessService resourceAccess = Reactive.mock(ResourceAccessService.class);
        DocumentAccessService access = new DocumentAccessService(scope, resourceAccess, db.client);
        DocumentR2dbcRepository documents = Reactive.mock(DocumentR2dbcRepository.class);
        DocumentComplianceService compliance = new DocumentComplianceService(documents, db.client);
        final UUID vehicleId = UUID.randomUUID();
        final UUID driverId = UUID.randomUUID();

        @Test
        @DisplayName("Reviewing a vehicle dossier needs an existing vehicle in scope")
        void vehicleReview() {
            db.on("FROM fleet.vehicles WHERE id = :id", row("ok", false));
            StepVerifier.create(access.assertCanReview(manager, TargetType.VEHICLE, vehicleId)).expectError(DocumentException.class).verify();
            db.on("FROM fleet.vehicles WHERE id = :id", row("ok", true));
            StepVerifier.create(access.assertCanSubmit(manager, TargetType.VEHICLE, vehicleId)).verifyComplete();
            verify(resourceAccess, atLeastOnce()).assertVehicleAccess(manager, vehicleId);
            when(resourceAccess.assertVehicleAccess(driverId, vehicleId)).thenReturn(Mono.error(new AccessDeniedException("no")));
            StepVerifier.create(access.assertCanRead(driverId, TargetType.VEHICLE, vehicleId)).verifyComplete();
            verify(resourceAccess).assertDriverOperatesVehicle(driverId, vehicleId);
        }

        @Test
        @DisplayName("A driver reads his own dossier; his fleet manager reviews it; strangers cannot")
        void driverDossier() {
            StepVerifier.create(access.assertCanRead(driverId, TargetType.DRIVER, driverId)).verifyComplete();
            StepVerifier.create(access.assertCanReview(otherManager, TargetType.DRIVER, driverId)).expectError(AccessDeniedException.class).verify();
            db.on("SELECT fleet_id FROM fleet.drivers", row("fleet_id", fleetId));
            StepVerifier.create(access.assertCanSubmit(otherManager, TargetType.DRIVER, driverId)).verifyComplete();
            StepVerifier.create(access.assertCanReview(manager, TargetType.DRIVER, driverId)).expectError(FleetException.class).verify();
        }

        @Test
        @DisplayName("Only the admin of a manager's company reviews the manager's dossier")
        void managerDossier() {
            db.on("SELECT created_by_admin_id FROM fleet.fleet_managers", row("created_by_admin_id", admin));
            StepVerifier.create(access.assertCanReview(admin, TargetType.MANAGER, otherManager)).verifyComplete();
            StepVerifier.create(access.assertCanReview(manager, TargetType.MANAGER, otherManager)).expectError(AccessDeniedException.class).verify();
        }

        @Test
        @DisplayName("Required pieces = legal base + company policy; gaps list missing and expired pieces")
        void compliance() {
            UUID company = UUID.randomUUID();
            StepVerifier.create(compliance.requiredTypes(TargetType.VEHICLE, vehicleId))
                    .expectNext(Set.of("INSURANCE", "TECHNICAL_CONTROL", "REGISTRATION")).verifyComplete();
            db.on("SELECT f.company_id AS c FROM fleet.vehicles", row("c", company));
            db.on("FROM fleet.document_policies", row("doc_type", "TAX_STICKER"));
            StepVerifier.create(compliance.requiredTypes(TargetType.VEHICLE, vehicleId))
                    .assertNext(s -> assertTrue(s.contains("TAX_STICKER") && s.contains("INSURANCE"))).verifyComplete();
            db.on("SELECT f.company_id AS c FROM fleet.drivers", row("c", company));
            db.on("SELECT created_by_admin_id AS c", row("c", company));
            StepVerifier.create(compliance.companyOf(TargetType.DRIVER, driverId)).expectNext(company).verifyComplete();
            StepVerifier.create(compliance.companyOf(TargetType.MANAGER, manager)).expectNext(company).verifyComplete();

            DocumentEntity insurance = new DocumentEntity();
            insurance.setDocType("INSURANCE");
            insurance.setReviewStatus("APPROVED");
            insurance.setCurrent(true);
            insurance.setExpiryDate(LocalDate.now().minusDays(2));
            when(documents.findActive("VEHICLE", vehicleId)).thenReturn(Flux.just(insurance));
            StepVerifier.create(compliance.gaps(TargetType.VEHICLE, vehicleId, LocalDate.now()))
                    .assertNext(g -> {
                        assertEquals(4, g.size());
                        DocumentRules.Gap expired = g.stream().filter(x -> x.docType().equals("INSURANCE")).findFirst().orElseThrow();
                        assertFalse(expired.missing());
                        assertTrue(DocumentComplianceService.describe(TargetType.VEHICLE, expired).startsWith("assurance expirée le"));
                        DocumentRules.Gap missing = g.stream().filter(x -> x.docType().equals("REGISTRATION")).findFirst().orElseThrow();
                        assertEquals("carte grise absente ou non approuvée", DocumentComplianceService.describe(TargetType.VEHICLE, missing));
                    })
                    .verifyComplete();
            DocumentEntity pending = new DocumentEntity();
            pending.setReviewStatus("PENDING");
            DocumentEntity ok = new DocumentEntity();
            ok.setReviewStatus("APPROVED");
            when(documents.findCurrent("DRIVER", driverId, "DRIVING_LICENSE")).thenReturn(Flux.just(pending, ok));
            StepVerifier.create(compliance.licensesInForce(driverId)).expectNext(ok).verifyComplete();
        }
    }
}
