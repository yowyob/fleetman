package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.OperationFleetLookup;
import com.yowyob.fleet.application.service.OperationLookup;
import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.domain.model.Maintenance;
import com.yowyob.fleet.domain.ports.in.ManageMaintenanceUseCase;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import com.yowyob.fleet.infrastructure.support.Tracked;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MaintenanceControllerTest {

    private final ManageMaintenanceUseCase maintenances = mock(ManageMaintenanceUseCase.class);
    private final OperationFleetLookup fleetLookup = mock(OperationFleetLookup.class);
    private final ResourceAccessService access = mock(ResourceAccessService.class);
    private final OperationLookup lookup = mock(OperationLookup.class);
    private final UUID me = UUID.randomUUID();
    private final UUID vehicle = UUID.randomUUID();
    private final UUID id = UUID.randomUUID();

    private WebTestClient client(Authentication auth) {
        return ControllerClient.bind(new MaintenanceController(maintenances, fleetLookup, access, lookup), auth);
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void lookups() {
        when(fleetLookup.attach(any(Flux.class), anyString(), any(), any())).thenAnswer(i -> i.getArgument(0));
        when(lookup.autoExpenses(any())).thenReturn(Mono.just(Map.of()));
    }

    private Maintenance maintenance() {
        return new Maintenance(id, "Brakes", BigDecimal.TEN, LocalDateTime.now(), null, null, "Garage", vehicle, "LT-1", null, null);
    }

    private String body(String extra) {
        return "{\"subject\":\"Brakes\",\"vehicleId\":\"" + vehicle + "\"" + extra + "}";
    }

    private ManageMaintenanceUseCase.CreateMaintenanceCommand created() {
        ArgumentCaptor<ManageMaintenanceUseCase.CreateMaintenanceCommand> c =
                ArgumentCaptor.forClass(ManageMaintenanceUseCase.CreateMaintenanceCommand.class);
        verify(maintenances).createMaintenance(c.capture());
        return c.getValue();
    }

    @Test
    void driverRequest_isAlwaysRequestedAndAttributedToTheDriver() {
        UUID local = UUID.randomUUID();
        when(access.assertDriverOperatesVehicle(me, vehicle)).thenReturn(Mono.empty());
        when(lookup.localUser(me)).thenReturn(Mono.just(local));
        when(maintenances.createMaintenance(any())).thenReturn(Mono.just(maintenance()));
        client(TestAuth.driver(me)).post().uri("/api/v1/operations/maintenances").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body(",\"status\":\"COMPLETED\",\"urgent\":true,\"maintenanceType\":\" corrective \""))
                .exchange().expectStatus().isCreated();
        var cmd = created();
        assertEquals(Maintenance.Status.REQUESTED, cmd.status());
        assertEquals(local, cmd.driverId());
        assertEquals("CORRECTIVE", cmd.maintenanceType());
        assertTrue(cmd.urgent());
    }

    @Test
    void managerCreate_parsesStatusOrRejectsUnknownOne() {
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(maintenances.createMaintenance(any())).thenReturn(Mono.just(maintenance()));
        WebTestClient c = client(TestAuth.manager(me));
        c.post().uri("/api/v1/operations/maintenances").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body(",\"status\":\"planned\",\"plannedAt\":\"2026-12-01T08:00:00\"")).exchange().expectStatus().isCreated();
        assertEquals(Maintenance.Status.PLANNED, created().status());

        c.post().uri("/api/v1/operations/maintenances").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body(",\"status\":\"DONE\"")).exchange().expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.code").isEqualTo("OPS_MNT_101");
        c.post().uri("/api/v1/operations/maintenances").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"subject\":\"\",\"cost\":-1}").exchange().expectStatus().isBadRequest();
    }

    @Test
    void managerCreate_withoutStatusLeavesItNull() {
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(maintenances.createMaintenance(any())).thenReturn(Mono.just(maintenance()));
        client(TestAuth.manager(me)).post().uri("/api/v1/operations/maintenances").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body("")).exchange().expectStatus().isCreated();
        assertNull(created().status());
    }

    @Test
    void transition_driverIsRefused_managerNeedsVehicleScope() {
        client(TestAuth.driver(me)).post().uri("/api/v1/operations/maintenances/{id}/transition", id)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"action\":\"START\"}").exchange().expectStatus().isForbidden()
                .expectBody().jsonPath("$.code").isEqualTo("OPS_MNT_105");
        verifyNoInteractions(maintenances);

        Tracked<Maintenance> moved = Tracked.of(maintenance());
        when(maintenances.getById(id)).thenReturn(Mono.just(maintenance()));
        when(maintenances.transition(any())).thenReturn(moved.mono());
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.error(new AccessDeniedException("no")));
        client(TestAuth.manager(me)).post().uri("/api/v1/operations/maintenances/{id}/transition", id)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"action\":\"START\"}").exchange().expectStatus().isForbidden();
        assertFalse(moved.wasSubscribed());

        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        client(TestAuth.manager(me)).post().uri("/api/v1/operations/maintenances/{id}/transition", id)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"action\":\"CANCEL\",\"reason\":\"dup\"}").exchange().expectStatus().isOk();
        assertTrue(moved.wasSubscribed());
        client(TestAuth.manager(me)).post().uri("/api/v1/operations/maintenances/{id}/transition", id)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"action\":\"\"}").exchange().expectStatus().isBadRequest();
    }

    @Test
    void readsUpdatesAndDelete() {
        UUID driver = UUID.randomUUID();
        when(maintenances.getForDriver(me)).thenReturn(Flux.just(maintenance()));
        when(maintenances.getAllByManager(me)).thenReturn(Flux.just(maintenance()));
        when(access.assertMaintenanceAccess(me, id)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.empty());
        when(maintenances.getById(id)).thenReturn(Mono.just(maintenance()));
        when(maintenances.getByVehicleId(vehicle)).thenReturn(Flux.just(maintenance()));
        when(maintenances.getByDriverId(driver)).thenReturn(Flux.empty());
        when(maintenances.getByDateRange(any(), any(), any())).thenReturn(Flux.empty());
        when(maintenances.update(any())).thenReturn(Mono.just(maintenance()));
        when(maintenances.delete(id)).thenReturn(Mono.empty());

        client(TestAuth.driver(me)).get().uri("/api/v1/operations/maintenances/mine").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$[0].id").isEqualTo(id.toString());
        WebTestClient c = client(TestAuth.manager(me));
        c.get().uri("/api/v1/operations/maintenances").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/maintenances/{id}", id).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/maintenances/vehicle/{v}", vehicle).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/maintenances/driver/{d}", driver).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/maintenances/range?start=2026-01-01T00:00:00&end=2026-02-01T00:00:00").exchange().expectStatus().isOk();
        c.put().uri("/api/v1/operations/maintenances/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body(",\"cost\":20")).exchange().expectStatus().isOk();
        c.delete().uri("/api/v1/operations/maintenances/{id}", id).exchange().expectStatus().isNoContent();
        ArgumentCaptor<ManageMaintenanceUseCase.UpdateMaintenanceCommand> u =
                ArgumentCaptor.forClass(ManageMaintenanceUseCase.UpdateMaintenanceCommand.class);
        verify(maintenances).update(u.capture());
        assertEquals(new BigDecimal("20"), u.getValue().cost());
        verify(maintenances, never()).createMaintenance(any());
    }
}
