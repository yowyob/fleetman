package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.AccessScopeService;
import com.yowyob.fleet.application.service.IncidentCaseService;
import com.yowyob.fleet.application.service.OperationFleetLookup;
import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.domain.model.Incident;
import com.yowyob.fleet.domain.ports.in.ManageIncidentUseCase;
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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IncidentControllerTest {

    private final ManageIncidentUseCase incidents = mock(ManageIncidentUseCase.class);
    private final OperationFleetLookup fleetLookup = mock(OperationFleetLookup.class);
    private final AccessScopeService scope = mock(AccessScopeService.class);
    private final ResourceAccessService access = mock(ResourceAccessService.class);
    private final IncidentCaseService cases = mock(IncidentCaseService.class);
    private final UUID me = UUID.randomUUID();
    private final UUID vehicle = UUID.randomUUID();
    private final UUID incidentId = UUID.randomUUID();

    private WebTestClient client(Authentication auth) {
        return ControllerClient.bind(new IncidentController(incidents, fleetLookup, scope, access, cases), auth);
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void lookups() {
        when(fleetLookup.attach(any(Flux.class), anyString(), any(), any())).thenAnswer(i -> i.getArgument(0));
        when(cases.enrich(any())).thenAnswer(i -> ((Flux<Incident>) i.getArgument(0)).map(inc -> new IncidentCaseService.Enriched(inc, null)));
    }

    private Incident incident(UUID driverId, String reportedBy) {
        return new Incident(incidentId, Incident.Type.ACCIDENT, "crash", Incident.Severity.LOW, LocalDateTime.now(), null,
                BigDecimal.ZERO, reportedBy, vehicle, "LT-1", driverId, null);
    }

    private String body(UUID driverId) {
        return "{\"type\":\"ACCIDENT\",\"vehicleId\":\"" + vehicle + "\",\"description\":\"crash\""
                + (driverId != null ? ",\"driverId\":\"" + driverId + "\"" : "") + "}";
    }

    @Test
    void driverDeclaration_isAttributedToTheDriverAndChecksVehicleOperation() {
        UUID local = UUID.randomUUID();
        when(scope.resolveLocalUserId(me)).thenReturn(Mono.just(local));
        when(access.assertDriverOperatesVehicle(me, vehicle)).thenReturn(Mono.empty());
        when(incidents.createIncident(any())).thenReturn(Mono.just(incident(local, null)));
        client(TestAuth.driver(me)).post().uri("/api/v1/operations/incidents").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body(UUID.randomUUID())).exchange().expectStatus().isCreated();
        ArgumentCaptor<ManageIncidentUseCase.CreateIncidentCommand> c = ArgumentCaptor.forClass(ManageIncidentUseCase.CreateIncidentCommand.class);
        verify(incidents).createIncident(c.capture());
        assertEquals(local, c.getValue().driverId());
    }

    @Test
    void managerDeclaration_checksVehicleAndOptionalDriver() {
        UUID driver = UUID.randomUUID();
        Tracked<Incident> created = Tracked.of(incident(driver, null));
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.error(new AccessDeniedException("foreign driver")));
        when(incidents.createIncident(any())).thenReturn(created.mono());
        client(TestAuth.manager(me)).post().uri("/api/v1/operations/incidents").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body(driver)).exchange().expectStatus().isForbidden();
        assertFalse(created.wasSubscribed());

        client(TestAuth.manager(me)).post().uri("/api/v1/operations/incidents").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body(null)).exchange().expectStatus().isCreated();
        client(TestAuth.manager(me)).post().uri("/api/v1/operations/incidents").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}").exchange().expectStatus().isBadRequest();
    }

    @Test
    void driverReadsOnlyIncidentsTheyAreInvolvedIn() {
        WebTestClient c = client(TestAuth.driver(me));
        when(incidents.getById(incidentId)).thenReturn(Mono.just(incident(me, null)));
        c.get().uri("/api/v1/operations/incidents/{id}", incidentId).exchange().expectStatus().isOk();
        when(incidents.getById(incidentId)).thenReturn(Mono.just(incident(UUID.randomUUID(), me.toString())));
        c.get().uri("/api/v1/operations/incidents/{id}", incidentId).exchange().expectStatus().isOk();
        when(incidents.getById(incidentId)).thenReturn(Mono.just(incident(UUID.randomUUID(), "someone")));
        c.get().uri("/api/v1/operations/incidents/{id}", incidentId).exchange().expectStatus().isForbidden();
    }

    @Test
    void managerReadAndUpdate_requireVehicleScope() {
        when(incidents.getById(incidentId)).thenReturn(Mono.just(incident(null, null)));
        when(scope.assertVehicleAccess(me, vehicle)).thenReturn(Mono.error(new AccessDeniedException("no")));
        Tracked<Incident> updated = Tracked.of(incident(null, null));
        when(incidents.update(any())).thenReturn(updated.mono());
        WebTestClient c = client(TestAuth.manager(me));
        c.get().uri("/api/v1/operations/incidents/{id}", incidentId).exchange().expectStatus().isForbidden();
        c.put().uri("/api/v1/operations/incidents/{id}", incidentId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"report\":\"done\"}").exchange().expectStatus().isForbidden();
        assertFalse(updated.wasSubscribed());

        when(scope.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        c.put().uri("/api/v1/operations/incidents/{id}", incidentId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"report\":\"done\",\"severity\":\"HIGH\"}").exchange().expectStatus().isOk();
        ArgumentCaptor<ManageIncidentUseCase.UpdateIncidentCommand> u = ArgumentCaptor.forClass(ManageIncidentUseCase.UpdateIncidentCommand.class);
        verify(incidents, org.mockito.Mockito.times(2)).update(u.capture()); // invoked eagerly on the denied call too
        assertEquals("done", u.getValue().report());
    }

    @Test
    void listingsAndFilters() {
        UUID driver = UUID.randomUUID();
        Incident i = incident(null, null);
        when(incidents.getAllByManager(me)).thenReturn(Flux.just(i));
        when(incidents.getOpenIncidents(me)).thenReturn(Flux.just(i));
        when(incidents.getByType(Incident.Type.ACCIDENT, me)).thenReturn(Flux.just(i));
        when(incidents.getBySeverity(Incident.Severity.LOW, me)).thenReturn(Flux.just(i));
        when(incidents.getByStatus(Incident.Status.REPORTED, me)).thenReturn(Flux.just(i));
        when(incidents.getByDateRange(any(), any(), any())).thenReturn(Flux.empty());
        when(scope.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.empty());
        when(incidents.getByVehicleId(vehicle)).thenReturn(Flux.just(i));
        when(incidents.getByDriverId(driver)).thenReturn(Flux.empty());
        when(incidents.getTotalCostByVehicleId(vehicle)).thenReturn(Mono.just(new BigDecimal("1200")));
        WebTestClient c = client(TestAuth.manager(me));

        c.get().uri("/api/v1/operations/incidents").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$[0].id").isEqualTo(incidentId.toString());
        c.get().uri("/api/v1/operations/incidents/open").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/incidents/filter?type=ACCIDENT").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/incidents/filter?severity=LOW").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/incidents/filter?status=REPORTED").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/incidents/filter").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/incidents/range?start=2026-01-01T00:00:00&end=2026-02-01T00:00:00").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/incidents/vehicle/{v}", vehicle).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/incidents/driver/{d}", driver).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/incidents/vehicle/{v}/cost", vehicle).exchange().expectStatus().isOk()
                .expectBody(BigDecimal.class).isEqualTo(new BigDecimal("1200"));
        verify(incidents).getBySeverity(Incident.Severity.LOW, me);
        verify(incidents, never()).getByType(Incident.Type.BREAKDOWN, me);
    }
}
