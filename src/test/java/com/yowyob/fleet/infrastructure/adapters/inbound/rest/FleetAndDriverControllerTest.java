package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.DriverAbsenceService;
import com.yowyob.fleet.application.service.DriverAccountService;
import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.domain.model.Fleet;
import com.yowyob.fleet.domain.ports.in.ManageDriverUseCase;
import com.yowyob.fleet.domain.ports.in.ManageFleetUseCase;
import com.yowyob.fleet.infrastructure.mappers.FleetMapperImpl;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import com.yowyob.fleet.infrastructure.support.Tracked;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class FleetAndDriverControllerTest {

    private final UUID me = UUID.randomUUID();
    private final UUID fleetId = UUID.randomUUID();

    // ── FleetController ───────────────────────────────────────────────────

    private final ManageFleetUseCase fleets = mock(ManageFleetUseCase.class);

    private WebTestClient fleetClient(Authentication auth) {
        return ControllerClient.bind(new FleetController(fleets, new FleetMapperImpl()), auth);
    }

    @Test
    void fleets_listAndDetailsMapToResponseWithAdminFlag() {
        Fleet f = new Fleet(fleetId, me, "North", "+237", new BigDecimal("500000"),
                Instant.parse("2026-01-15T10:00:00Z"), 4, null);
        when(fleets.getFleets(me, true)).thenReturn(Flux.just(f));
        when(fleets.getFleets(me, false)).thenReturn(Flux.just(f));
        when(fleets.getFleetById(fleetId, me, false)).thenReturn(Mono.just(f));
        when(fleets.getFleetStatistics(fleetId, me, false)).thenReturn(Mono.empty());

        fleetClient(TestAuth.admin(me)).get().uri("/api/v1/fleets").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$[0].name").isEqualTo("North")
                .jsonPath("$[0].managerUserId").isEqualTo(me.toString())
                .jsonPath("$[0].creationDate").exists();
        org.junit.jupiter.api.Assertions.assertEquals(LocalDate.of(2026, 1, 15), new FleetMapperImpl().toResponse(f).creationDate());
        WebTestClient manager = fleetClient(TestAuth.manager(me));
        manager.get().uri("/api/v1/fleets").exchange().expectStatus().isOk();
        manager.get().uri("/api/v1/fleets/{id}", fleetId).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.id").isEqualTo(fleetId.toString());
        manager.get().uri("/api/v1/fleets/{id}/stats", fleetId).exchange().expectStatus().isOk();
        verify(fleets).getFleets(me, true);
        verify(fleets).getFleets(me, false);
    }

    @Test
    void fleets_resourceManagement() {
        UUID vehicle = UUID.randomUUID();
        UUID driver = UUID.randomUUID();
        when(fleets.getFleetVehicles(fleetId, me)).thenReturn(Flux.empty());
        when(fleets.getFleetDrivers(fleetId, me)).thenReturn(Flux.empty());
        when(fleets.assignVehicle(fleetId, vehicle, me)).thenReturn(Mono.empty());
        when(fleets.detachVehicle(fleetId, vehicle, me)).thenReturn(Mono.empty());
        when(fleets.recruitDriver(fleetId, "+237690000000", me)).thenReturn(Mono.empty());
        when(fleets.detachDriver(fleetId, driver, me)).thenReturn(Mono.empty());
        when(fleets.registerDriverInFleet(eq(fleetId), any(), eq(me))).thenReturn(Mono.empty());
        WebTestClient c = fleetClient(TestAuth.manager(me));

        c.get().uri("/api/v1/fleets/{id}/vehicles", fleetId).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/fleets/{id}/drivers", fleetId).exchange().expectStatus().isOk();
        c.post().uri("/api/v1/fleets/{id}/vehicles", fleetId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"vehicleId\":\"" + vehicle + "\"}").exchange().expectStatus().isNoContent();
        c.post().uri("/api/v1/fleets/{id}/vehicles", fleetId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}").exchange().expectStatus().isBadRequest();
        c.delete().uri("/api/v1/fleets/{id}/vehicles/{v}", fleetId, vehicle).exchange().expectStatus().isNoContent();
        c.post().uri("/api/v1/fleets/{id}/drivers", fleetId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"identifier\":\"+237690000000\"}").exchange().expectStatus().isNoContent();
        c.post().uri("/api/v1/fleets/{id}/drivers", fleetId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"identifier\":\"\"}").exchange().expectStatus().isBadRequest();
        c.delete().uri("/api/v1/fleets/{id}/drivers/{d}", fleetId, driver).exchange().expectStatus().isNoContent();
        verify(fleets).assignVehicle(fleetId, vehicle, me);
        verify(fleets).recruitDriver(fleetId, "+237690000000", me);
        verify(fleets).detachDriver(fleetId, driver, me);
    }

    // ── DriverController ──────────────────────────────────────────────────

    private final ManageDriverUseCase drivers = mock(ManageDriverUseCase.class);
    private final ResourceAccessService access = mock(ResourceAccessService.class);
    private final DriverAbsenceService absences = mock(DriverAbsenceService.class);
    private final DriverAccountService accounts = mock(DriverAccountService.class);
    private final UUID driverId = UUID.randomUUID();

    private WebTestClient driverClient(Authentication auth) {
        return ControllerClient.bind(new DriverController(drivers, access, absences, accounts), auth);
    }

    @Test
    void managerCannotEditDriverPersonalData() {
        driverClient(TestAuth.manager(me)).put().uri("/api/v1/drivers/{id}", driverId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"firstName\":\"Changed\"}").exchange().expectStatus().isForbidden()
                .expectBody().jsonPath("$.code").isEqualTo("DRV_025");
        verifyNoInteractions(drivers);
    }

    @Test
    void managerCanEditEmploymentFields() {
        when(drivers.updateDriverForManager(eq(driverId), any(), eq(me))).thenReturn(Mono.empty());
        driverClient(TestAuth.manager(me)).put().uri("/api/v1/drivers/{id}", driverId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"status\":\"ON_LEAVE\",\"fleetId\":\"" + fleetId + "\"}").exchange().expectStatus().isOk();
        verify(drivers).updateDriverForManager(eq(driverId), argThat(r -> "ON_LEAVE".equals(r.status()) && fleetId.equals(r.fleetId())), eq(me));
    }

    @Test
    void driverDetailsAndUnassign_requireDriverAccess() {
        Tracked<Void> unassigned = Tracked.of(null);
        when(access.assertDriverAccess(me, driverId)).thenReturn(Mono.error(new AccessDeniedException("x")));
        when(drivers.getDriverEnriched(driverId)).thenReturn(Mono.empty());
        when(drivers.unassignVehicle(driverId, me)).thenReturn(unassigned.mono());
        WebTestClient c = driverClient(TestAuth.manager(me));
        c.get().uri("/api/v1/drivers/{id}", driverId).exchange().expectStatus().isForbidden();
        c.post().uri("/api/v1/drivers/{id}/unassign-vehicle", driverId).exchange().expectStatus().isForbidden();
        assertFalse(unassigned.wasSubscribed());
    }

    @Test
    void driverLifecycleEndpoints_delegate() {
        UUID vehicle = UUID.randomUUID();
        UUID absence = UUID.randomUUID();
        when(drivers.createDriverForManager(any(), eq(me))).thenReturn(Mono.empty());
        when(drivers.deleteDriverForManager(driverId, me)).thenReturn(Mono.empty());
        when(drivers.getDriversEnriched(fleetId, true, me)).thenReturn(Flux.empty());
        when(drivers.searchDriver("joe")).thenReturn(Mono.empty());
        when(drivers.assignVehicle(driverId, vehicle, me, "abc")).thenReturn(Mono.empty());
        when(drivers.leaveCompany(driverId, LocalDate.of(2026, 11, 1), "moved", me)).thenReturn(Mono.empty());
        when(drivers.leaveCompany(driverId, null, null, me)).thenReturn(Mono.empty());
        when(drivers.reinstate(driverId, me)).thenReturn(Mono.empty());
        when(absences.list(driverId, me)).thenReturn(Flux.empty());
        when(absences.declare(eq(driverId), any(), eq(me))).thenReturn(Mono.empty());
        when(absences.end(driverId, absence, LocalDate.of(2026, 11, 5), me)).thenReturn(Mono.empty());
        when(absences.cancel(driverId, absence, me)).thenReturn(Mono.empty());
        when(accounts.state(me, driverId)).thenReturn(Mono.empty());
        when(accounts.block(me, driverId, "late")).thenReturn(Mono.empty());
        when(accounts.unblock(me, driverId)).thenReturn(Mono.empty());
        WebTestClient c = driverClient(TestAuth.manager(me));

        c.post().uri("/api/v1/drivers").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isCreated();
        c.delete().uri("/api/v1/drivers/{id}", driverId).exchange().expectStatus().isNoContent();
        c.get().uri("/api/v1/drivers?fleetId={f}&isAssigned=true", fleetId).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/drivers/search?identifier=joe").exchange().expectStatus().isOk();
        c.post().uri("/api/v1/drivers/{id}/assign-vehicle", driverId).header("Authorization", "Bearer abc")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"vehicleId\":\"" + vehicle + "\"}").exchange().expectStatus().isOk();
        c.post().uri("/api/v1/drivers/{id}/leave", driverId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"leftAt\":\"2026-11-01\",\"reason\":\"moved\"}").exchange().expectStatus().isOk();
        c.post().uri("/api/v1/drivers/{id}/leave", driverId).exchange().expectStatus().isOk();
        c.post().uri("/api/v1/drivers/{id}/reinstate", driverId).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/drivers/{id}/absences", driverId).exchange().expectStatus().isOk();
        c.post().uri("/api/v1/drivers/{id}/absences", driverId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"type\":\"SICK\",\"startDate\":\"2026-11-03\"}").exchange().expectStatus().isCreated();
        c.post().uri("/api/v1/drivers/{id}/absences/{a}/end", driverId, absence).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"endDate\":\"2026-11-05\"}").exchange().expectStatus().isOk();
        c.post().uri("/api/v1/drivers/{id}/absences/{a}/cancel", driverId, absence).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/drivers/{id}/account", driverId).exchange().expectStatus().isOk();
        c.post().uri("/api/v1/drivers/{id}/block", driverId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"reason\":\"late\"}").exchange().expectStatus().isOk();
        c.post().uri("/api/v1/drivers/{id}/unblock", driverId).exchange().expectStatus().isOk();

        verify(drivers).assignVehicle(driverId, vehicle, me, "abc");
        verify(drivers).leaveCompany(driverId, null, null, me);
        verify(absences).declare(driverId, new DriverAbsenceService.DeclareAbsenceCommand("SICK", LocalDate.of(2026, 11, 3), null, null), me);
        verify(accounts).block(me, driverId, "late");
    }

    @Test
    void registerDriverInFleet_withOrWithoutPhoto() {
        com.yowyob.fleet.domain.model.Driver created =
                new com.yowyob.fleet.domain.model.Driver(driverId, fleetId, "LIC", "ACTIVE", null, null, null);
        when(drivers.registerDriverWithPhoto(eq(fleetId), any(), eq(me), any())).thenReturn(Mono.just(created));
        MultipartBodyBuilder b = new MultipartBodyBuilder();
        b.part("user", "{\"firstName\":\"Joe\"}").contentType(MediaType.APPLICATION_JSON);
        b.part("file", new ByteArrayResource(new byte[]{1}) {
            @Override
            public String getFilename() {
                return "joe.jpg";
            }
        }).contentType(MediaType.IMAGE_JPEG);
        driverClient(TestAuth.admin(me)).post().uri("/api/v1/fleets/{f}/drivers/register", fleetId)
                .contentType(MediaType.MULTIPART_FORM_DATA).body(BodyInserters.fromMultipartData(b.build()))
                .exchange().expectStatus().isCreated();
        verify(drivers).registerDriverWithPhoto(eq(fleetId), any(), eq(me),
                argThat(p -> p != null && "joe.jpg".equals(p.filename()) && "image/jpeg".equals(p.contentType())));

        MultipartBodyBuilder noFile = new MultipartBodyBuilder();
        noFile.part("user", "{\"firstName\":\"Ann\"}").contentType(MediaType.APPLICATION_JSON);
        driverClient(TestAuth.admin(me)).post().uri("/api/v1/fleets/{f}/drivers/register", fleetId)
                .contentType(MediaType.MULTIPART_FORM_DATA).body(BodyInserters.fromMultipartData(noFile.build()))
                .exchange().expectStatus().isCreated();
        verify(drivers).registerDriverWithPhoto(eq(fleetId), any(), eq(me), isNull());
    }
}
