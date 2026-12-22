package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import tools.jackson.databind.ObjectMapper;
import com.yowyob.fleet.application.service.AccessScopeService;
import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.application.service.VehicleOperationalJournal;
import com.yowyob.fleet.domain.exception.VehicleException;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.Vehicle;
import com.yowyob.fleet.domain.ports.in.ManageVehicleUseCase;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import com.yowyob.fleet.infrastructure.support.Tracked;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VehicleControllerTest {

    private final ManageVehicleUseCase vehicles = mock(ManageVehicleUseCase.class);
    private final DriverPersistencePort drivers = mock(DriverPersistencePort.class);
    private final AccessScopeService scope = mock(AccessScopeService.class);
    private final ResourceAccessService access = mock(ResourceAccessService.class);
    private final VehicleOperationalJournal journal = mock(VehicleOperationalJournal.class);
    private final UUID me = UUID.randomUUID();
    private final UUID vehicleId = UUID.randomUUID();
    private final UUID fleetId = UUID.randomUUID();

    private WebTestClient client(Authentication auth) {
        return ControllerClient.bind(new VehicleController(vehicles, drivers, scope, access, new ObjectMapper(), journal), auth);
    }

    private Vehicle vehicle(UUID currentDriver) {
        return new Vehicle(vehicleId, fleetId, null, currentDriver, null, "LT-1", null, "Toyota", "Hilux", null, null,
                null, null, null, null, null, "AVAILABLE", null, null, null, List.of(), null, null, null, null, null, null);
    }

    @Test
    void create_passesCallerAndBearerToken() {
        when(vehicles.createIndependentVehicle(any(), eq(me), eq("Bearer token"))).thenReturn(Mono.just(vehicle(null)));
        client(TestAuth.manager(me)).post().uri("/api/v1/vehicles").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"licensePlate\":\"LT-1\"}").exchange().expectStatus().isCreated()
                .expectBody().jsonPath("$.licensePlate").isEqualTo("LT-1");
        client(TestAuth.manager(me)).post().uri("/api/v1/vehicles").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"licensePlate\":\" \"}").exchange().expectStatus().isBadRequest();
    }

    @Test
    void list_flagsAdminCallers() {
        when(vehicles.getVehicles(any(), eq(true), any(), any())).thenReturn(Flux.empty());
        when(vehicles.getVehicles(any(), eq(false), any(), any())).thenReturn(Flux.empty());
        client(TestAuth.admin(me)).get().uri("/api/v1/vehicles?fleetId={f}", fleetId).exchange().expectStatus().isOk();
        verify(vehicles).getVehicles(me, true, "Bearer token", fleetId);
        client(TestAuth.manager(me)).get().uri("/api/v1/vehicles").exchange().expectStatus().isOk();
        verify(vehicles).getVehicles(me, false, "Bearer token", null);
    }

    @Test
    void getVehicle_managerNeedsFleetAccess() {
        when(vehicles.getVehicleDetails(vehicleId, "Bearer token")).thenReturn(Mono.just(vehicle(null)));
        when(scope.assertVehicleFleetAccess(me, fleetId)).thenReturn(Mono.empty());
        client(TestAuth.manager(me)).get().uri("/api/v1/vehicles/{id}", vehicleId).exchange().expectStatus().isOk();

        when(scope.assertVehicleFleetAccess(me, fleetId)).thenReturn(Mono.error(new AccessDeniedException("x")));
        client(TestAuth.manager(me)).get().uri("/api/v1/vehicles/{id}", vehicleId).exchange().expectStatus().isForbidden();
    }

    @Test
    void getVehicle_driverOnlySeesCurrentOrAssignedVehicle() {
        WebTestClient c = client(TestAuth.driver(me));
        when(vehicles.getVehicleDetails(vehicleId, "Bearer token")).thenReturn(Mono.just(vehicle(me)));
        c.get().uri("/api/v1/vehicles/{id}", vehicleId).exchange().expectStatus().isOk();
        verify(drivers, never()).findById(any());

        when(vehicles.getVehicleDetails(vehicleId, "Bearer token")).thenReturn(Mono.just(vehicle(UUID.randomUUID())));
        when(drivers.findById(me)).thenReturn(Mono.just(new Driver(me, fleetId, "L", "ACTIVE", vehicleId, null, null)));
        c.get().uri("/api/v1/vehicles/{id}", vehicleId).exchange().expectStatus().isOk();

        when(drivers.findById(me)).thenReturn(Mono.just(new Driver(me, fleetId, "L", "ACTIVE", UUID.randomUUID(), null, null)));
        c.get().uri("/api/v1/vehicles/{id}", vehicleId).exchange().expectStatus().isForbidden();
        when(drivers.findById(me)).thenReturn(Mono.empty());
        c.get().uri("/api/v1/vehicles/{id}", vehicleId).exchange().expectStatus().isForbidden();
    }

    @Test
    @SuppressWarnings("unchecked")
    void put_sanitizesBodyAndChecksTargetFleet() {
        UUID target = UUID.randomUUID();
        when(access.assertVehicleAccess(me, vehicleId)).thenReturn(Mono.empty());
        when(scope.assertFleetAccess(me, target)).thenReturn(Mono.empty());
        when(vehicles.patchVehicleInfo(eq(vehicleId), anyMap(), any())).thenReturn(Mono.just(vehicle(null)));

        client(TestAuth.manager(me)).put().uri("/api/v1/vehicles/{id}", vehicleId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"id\":\"x\",\"color\":\"red\",\"brand\":null,\"galleryUrls\":[\"/a.png\"],"
                        + "\"financialParameters\":{},\"fleetId\":\"" + target + "\"}")
                .exchange().expectStatus().isOk();

        ArgumentCaptor<Map<String, Object>> c = ArgumentCaptor.forClass(Map.class);
        verify(vehicles).patchVehicleInfo(eq(vehicleId), c.capture(), eq("Bearer token"));
        Map<String, Object> updates = c.getValue();
        assertEquals("red", updates.get("color"));
        assertEquals(List.of("/a.png"), updates.get("illustrationImages"));
        assertFalse(updates.containsKey("id"));
        assertFalse(updates.containsKey("brand"));
        assertFalse(updates.containsKey("galleryUrls"));
        assertFalse(updates.containsKey("financialParameters"));
        verify(scope).assertFleetAccess(me, target);
    }

    @Test
    void put_withMalformedTargetFleet_isRejected400() {
        when(access.assertVehicleAccess(me, vehicleId)).thenReturn(Mono.empty());
        Tracked<Vehicle> patched = Tracked.of(vehicle(null));
        when(vehicles.patchVehicleInfo(eq(vehicleId), anyMap(), any())).thenReturn(patched.mono());
        client(TestAuth.manager(me)).put().uri("/api/v1/vehicles/{id}", vehicleId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"fleetId\":\"nope\"}").exchange().expectStatus().isBadRequest()
                .expectBody().jsonPath("$.detail").value(d -> assertTrue(d.toString().contains("fleetId invalide")));
        assertFalse(patched.wasSubscribed());
    }

    @Test
    void mutations_requireVehicleAccess() {
        Tracked<Void> removed = Tracked.of(null);
        when(access.assertVehicleAccess(me, vehicleId)).thenReturn(Mono.error(new AccessDeniedException("x")));
        when(vehicles.removeVehicle(vehicleId, "Bearer token")).thenReturn(removed.mono());
        client(TestAuth.manager(me)).delete().uri("/api/v1/vehicles/{id}", vehicleId).exchange().expectStatus().isForbidden();
        assertFalse(removed.wasSubscribed());
    }

    @Test
    void parameterAndGalleryEndpoints_delegate() {
        when(access.assertVehicleAccess(me, vehicleId)).thenReturn(Mono.empty());
        when(vehicles.updateVehicleGallery(eq(vehicleId), any(), any(), any())).thenReturn(Mono.just(vehicle(null)));
        when(vehicles.updateFinancialParameters(eq(vehicleId), any(), any())).thenReturn(Mono.just(vehicle(null)));
        when(vehicles.updateMaintenanceParameters(eq(vehicleId), any(), any())).thenReturn(Mono.just(vehicle(null)));
        when(vehicles.patchVehicleInfo(eq(vehicleId), anyMap(), any())).thenReturn(Mono.just(vehicle(null)));
        when(vehicles.retireVehicle(eq(vehicleId), any())).thenReturn(Mono.just(vehicle(null)));
        when(vehicles.removeVehicle(vehicleId, "Bearer token")).thenReturn(Mono.empty());
        WebTestClient c = client(TestAuth.manager(me));

        c.put().uri("/api/v1/vehicles/{id}/gallery", vehicleId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"photoUrl\":\"/p.png\",\"galleryUrls\":[\"/g.png\"]}").exchange().expectStatus().isOk();
        verify(vehicles).updateVehicleGallery(vehicleId, "/p.png", List.of("/g.png"), "Bearer token");
        c.put().uri("/api/v1/vehicles/{id}/financial-parameters", vehicleId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"insuranceNumber\":\"INS\"}").exchange().expectStatus().isOk();
        c.put().uri("/api/v1/vehicles/{id}/maintenance-parameters", vehicleId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"engineStatus\":\"OK\",\"batteryHealth\":80}").exchange().expectStatus().isOk();
        c.patch().uri("/api/v1/vehicles/{id}", vehicleId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"color\":\"blue\"}").exchange().expectStatus().isOk();
        c.post().uri("/api/v1/vehicles/{id}/retire", vehicleId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}").exchange().expectStatus().isOk();
        c.delete().uri("/api/v1/vehicles/{id}", vehicleId).exchange().expectStatus().isNoContent();
    }

    @Test
    void operationalData_driverReadsFreely_managerNeedsAccess() {
        when(vehicles.getOperationalData(vehicleId)).thenReturn(Mono.empty());
        client(TestAuth.driver(me)).get().uri("/api/v1/vehicles/{id}/operational", vehicleId).exchange().expectStatus().isOk();
        verify(access, never()).assertVehicleAccess(any(), any());
        when(access.assertVehicleAccess(me, vehicleId)).thenReturn(Mono.empty());
        client(TestAuth.manager(me)).get().uri("/api/v1/vehicles/{id}/operational", vehicleId).exchange().expectStatus().isOk();
        verify(access).assertVehicleAccess(me, vehicleId);
    }

    @Test
    void operationalUpdate_isJournaledAsAcceptedOrRejected() {
        VehicleOperationalJournal.Snapshot before = new VehicleOperationalJournal.Snapshot(new BigDecimal("1000"), "HALF");
        when(access.assertDriverOperatesVehicle(me, vehicleId)).thenReturn(Mono.empty());
        when(journal.snapshot(vehicleId)).thenReturn(Mono.just(before));
        when(journal.recordAccepted(vehicleId, me, before)).thenReturn(Mono.empty());
        when(journal.recordRejected(eq(vehicleId), eq(me), eq(before), anyMap())).thenReturn(Mono.empty());
        when(vehicles.updateOperationalData(eq(vehicleId), anyMap())).thenReturn(Mono.empty());
        WebTestClient c = client(TestAuth.driver(me));

        c.patch().uri("/api/v1/vehicles/{id}/operational", vehicleId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"odometerReading\":1200}").exchange().expectStatus().isOk();
        verify(journal).recordAccepted(vehicleId, me, before);

        when(vehicles.updateOperationalData(eq(vehicleId), anyMap())).thenReturn(Mono.error(VehicleException.notFound(vehicleId)));
        c.patch().uri("/api/v1/vehicles/{id}/operational", vehicleId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"odometerReading\":10}").exchange().expectStatus().is4xxClientError();
        verify(journal).recordRejected(eq(vehicleId), eq(me), eq(before), anyMap());
    }

    @Test
    void operationalHistory_andLookups() {
        when(access.assertDriverOperatesVehicle(me, vehicleId)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(me, vehicleId)).thenReturn(Mono.empty());
        when(journal.recent(vehicleId, 5)).thenReturn(Flux.empty());
        when(journal.recent(vehicleId, 10)).thenReturn(Flux.empty());
        when(vehicles.getLocalLookupData("brands")).thenReturn(Flux.just(Map.of("id", "1", "name", "Toyota")));
        when(vehicles.getAllResourcesCatalog()).thenReturn(Mono.just(Map.of("brands", List.of())));

        client(TestAuth.driver(me)).get().uri("/api/v1/vehicles/{id}/operational/updates?limit=5", vehicleId).exchange().expectStatus().isOk();
        verify(access).assertDriverOperatesVehicle(me, vehicleId);
        client(TestAuth.manager(me)).get().uri("/api/v1/vehicles/{id}/operational/updates", vehicleId).exchange().expectStatus().isOk();
        verify(access).assertVehicleAccess(me, vehicleId);
        client(TestAuth.manager(me)).get().uri("/api/v1/vehicles/lookup/brands").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$[0].name").isEqualTo("Toyota");
        client(TestAuth.manager(me)).get().uri("/api/v1/vehicles/resources/all").exchange().expectStatus().isOk();
    }
}
