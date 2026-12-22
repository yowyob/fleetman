package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.OperationException;
import com.yowyob.fleet.domain.model.Coordinates;
import com.yowyob.fleet.domain.model.Incident;
import com.yowyob.fleet.domain.model.Maintenance;
import com.yowyob.fleet.domain.ports.in.ManageExpenseUseCase;
import com.yowyob.fleet.domain.ports.in.ManageMaintenanceUseCase;
import com.yowyob.fleet.domain.ports.out.IncidentPersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.IncidentCaseEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.IncidentCaseR2dbcRepository;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class IncidentCaseServiceTest {

    IncidentPersistencePort incidents = Reactive.mock(IncidentPersistencePort.class);
    IncidentCaseR2dbcRepository cases = Reactive.mock(IncidentCaseR2dbcRepository.class);
    IncidentImpactService impact = Reactive.mock(IncidentImpactService.class);
    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    ManageExpenseUseCase expenses = Reactive.mock(ManageExpenseUseCase.class);
    ManageMaintenanceUseCase maintenances = Reactive.mock(ManageMaintenanceUseCase.class);
    IncidentNotifier notifier = Reactive.mock(IncidentNotifier.class);
    FakeDb db = new FakeDb();
    IncidentCaseService service;

    final Map<UUID, Incident> store = new HashMap<>();
    final Map<UUID, IncidentCaseEntity> caseStore = new HashMap<>();
    final UUID manager = UUID.randomUUID();
    final UUID driver = UUID.randomUUID();
    final UUID vehicle = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new IncidentCaseService(incidents, cases, impact, accessScope, expenses, maintenances, db.client, notifier);
        when(accessScope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(incidents.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(store.get(inv.<UUID>getArgument(0))));
        when(incidents.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(cases.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(caseStore.get(inv.<UUID>getArgument(0))));
        when(cases.save(any())).thenAnswer(inv -> {
            IncidentCaseEntity c = inv.getArgument(0);
            caseStore.put(c.getIncidentId(), c);
            return Mono.just(c);
        });
        db.on("AS vehicle_status", row("trip_code", "TRJ-1", "handler", "Mary", "reporter", "John", "vehicle_status", "MAINTENANCE"));
    }

    private Incident incident(Incident.Type type, Incident.Status status) {
        Incident i = new Incident(UUID.randomUUID(), type, "Front bumper", Incident.Severity.MEDIUM, LocalDateTime.now(),
                new Coordinates(11.5, 3.8), null, "driver", vehicle, "LT 1", driver, "John");
        if (status != Incident.Status.REPORTED) i.restoreStatus(status, null);
        store.put(i.getId(), i);
        return i;
    }

    private IncidentCaseEntity caseOf(Incident i) {
        IncidentCaseEntity c = new IncidentCaseEntity();
        c.setIncidentId(i.getId());
        caseStore.put(i.getId(), c);
        return c;
    }

    private static void assertCode(Throwable e, DomainException expected) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(expected.getBusinessCode(), ((DomainException) e).getBusinessCode());
    }

    private IncidentCaseService.CaseDetails details(UUID handler) {
        return new IncidentCaseService.CaseDetails("Bastos", new BigDecimal("100000"), true, 1, true, "Paul", "LT 9",
                "AXA", "699", "DECLARED", "Allianz", new BigDecimal("20000"), null, "Brakes", "Training", "DRIVER",
                "PV-1", "INS-1", handler);
    }

    @Test
    @DisplayName("Opening a case links the trip in progress, stores the details and traces the declaration")
    void open() {
        Incident i = incident(Incident.Type.ACCIDENT, Incident.Status.REPORTED);
        UUID trip = UUID.randomUUID();
        db.on("SELECT id FROM fleet.trips WHERE vehicle_id", row("id", trip));
        StepVerifier.create(service.open(i, driver, details(null)))
                .assertNext(c -> {
                    assertEquals(trip, c.getTripId());
                    assertEquals(driver, c.getReportedById());
                    assertEquals("Bastos", c.getLocationLabel());
                    assertTrue(c.isThirdPartyInvolved());
                })
                .verifyComplete();
        assertEquals("DECLARED", db.last("INSERT INTO fleet.incident_events").bindings().get("type"));
    }

    @Test
    @DisplayName("The case view gathers attachments, timeline, costs, labels and closure gaps")
    void view() {
        Incident i = incident(Incident.Type.BREAKDOWN, Incident.Status.UNDER_INVESTIGATION);
        IncidentCaseEntity c = caseOf(i);
        c.setRefundAmount(new BigDecimal("1000"));
        db.on("FROM fleet.incident_attachments a LEFT JOIN", row("id", UUID.randomUUID(), "kind", "PHOTO", "file_url", "/api/v1/files/p",
                "file_name", "p.jpg", "mime_type", "image/jpeg", "who", "John", "created_at", LocalDateTime.now()));
        db.on("FROM fleet.incident_events e LEFT JOIN", row("created_at", LocalDateTime.now(), "event_type", "INFO_REQUESTED",
                "from_status", null, "to_status", null, "who", "Mary", "note", "photos?", "by_driver", false));
        db.on("FROM fleet.expenses WHERE source_id", row("id", UUID.randomUUID(), "expense_type", "INCIDENT", "amount", new BigDecimal("5000"),
                        "description", "tow", "status", "APPROVED", "approval_level", "MANAGER", "receipt_url", "/r", "expense_date",
                        LocalDateTime.now(), "rejection_reason", null, "source_type", "MANUAL"),
                row("id", UUID.randomUUID(), "expense_type", "INCIDENT", "amount", new BigDecimal("3000"), "description", "parts",
                        "status", "PENDING", "approval_level", "MANAGER", "receipt_url", "/r", "expense_date", LocalDateTime.now(),
                        "rejection_reason", null, "source_type", "MANUAL"));
        StepVerifier.create(service.view(i.getId()))
                .assertNext(v -> {
                    assertEquals("TRJ-1", v.tripCode());
                    assertEquals("MAINTENANCE", v.vehicleStatus());
                    assertEquals(1, v.attachments().size());
                    assertEquals(new BigDecimal("5000"), v.approvedCosts());
                    assertEquals(new BigDecimal("3000"), v.pendingCosts());
                    assertEquals(new BigDecimal("4000"), v.netCost());
                    assertEquals("photos?", v.pendingInfoRequest());
                    assertTrue(v.closureGaps().contains("l'ordre de réparation"));
                    assertTrue(v.closureGaps().contains("la validation des coûts en attente"));
                })
                .verifyComplete();
        StepVerifier.create(service.view(UUID.randomUUID()))
                .expectErrorSatisfies(e -> assertCode(e, OperationException.incidentNotFound(i.getId()))).verify();
    }

    @Test
    @DisplayName("A driver message or driver photo answers a pending information request")
    void pendingInfoRequest() {
        LocalDateTime t = LocalDateTime.now();
        var request = new IncidentCaseService.TimelineEvent(t, "INFO_REQUESTED", null, null, "Mary", null, false);
        var staffPhoto = new IncidentCaseService.TimelineEvent(t, "ATTACHMENT_ADDED", null, null, "Mary", "p", false);
        var driverPhoto = new IncidentCaseService.TimelineEvent(t, "ATTACHMENT_ADDED", null, null, "John", "p", true);
        var reply = new IncidentCaseService.TimelineEvent(t, "INFO_PROVIDED", null, null, "John", "here", true);
        assertNull(IncidentCaseService.pendingInfoRequest(List.of()));
        assertEquals("", IncidentCaseService.pendingInfoRequest(List.of(request, staffPhoto)));
        assertNull(IncidentCaseService.pendingInfoRequest(List.of(request, driverPhoto)));
        assertNull(IncidentCaseService.pendingInfoRequest(List.of(request, reply)));
    }

    @Test
    @DisplayName("Summaries enrich lists, most recently declared first; an empty list needs no query")
    void enrich() {
        Incident older = incident(Incident.Type.OTHER, Incident.Status.REPORTED);
        Incident newer = incident(Incident.Type.OTHER, Incident.Status.REPORTED);
        db.on("WHERE i.id IN (:ids)",
                row("id", older.getId(), "location_label", "A", "trip_id", null, "trip_code", null, "trip_interrupted", false,
                        "reporter_name", "John", "handler_name", null, "photo_count", 2L, "attachment_count", 3L,
                        "declared_at", LocalDateTime.now().minusDays(2), "last_event_at", null, "last_event_type", null, "info_pending", true),
                row("id", newer.getId(), "location_label", "B", "trip_id", null, "trip_code", null, "trip_interrupted", null,
                        "reporter_name", null, "handler_name", null, "photo_count", null, "attachment_count", null,
                        "declared_at", LocalDateTime.now(), "last_event_at", null, "last_event_type", null, "info_pending", null));
        StepVerifier.create(service.enrich(Flux.just(older, newer)).collectList())
                .assertNext(list -> {
                    assertEquals(newer.getId(), list.get(0).incident().getId());
                    assertEquals(2, list.get(1).summary().photoCount());
                    assertTrue(list.get(1).summary().infoRequestPending());
                })
                .verifyComplete();
        StepVerifier.create(service.summaries(List.of())).expectNext(Map.of()).verifyComplete();
    }

    @Test
    @DisplayName("My incidents are those where I am the driver or the reporter")
    void mine() {
        Incident i = incident(Incident.Type.OTHER, Incident.Status.REPORTED);
        db.on("WHERE i.driver_id = :u OR c.reported_by_id", row("id", i.getId()));
        StepVerifier.create(service.mine(driver)).expectNext(i).verifyComplete();
    }

    @Test
    @DisplayName("Updating a case applies details, references and notifies a newly assigned handler")
    void update() {
        Incident i = incident(Incident.Type.ACCIDENT, Incident.Status.ACKNOWLEDGED);
        caseOf(i);
        UUID handler = UUID.randomUUID();
        StepVerifier.create(service.update(manager, i.getId(), details(handler))).expectNextCount(1).verifyComplete();
        assertEquals("PV-1", i.getPoliceReportNumber());
        assertEquals("INS-1", i.getInsuranceClaimNumber());
        assertEquals(handler, caseStore.get(i.getId()).getHandlerId());
        verify(notifier).assigned(i, handler, manager);
        Incident closed = incident(Incident.Type.OTHER, Incident.Status.CLOSED);
        StepVerifier.create(service.update(manager, closed.getId(), details(null)))
                .expectErrorSatisfies(e -> assertCode(e, OperationException.incidentAlreadyClosed(closed.getId()))).verify();
    }

    @Test
    @DisplayName("Transitions follow the case life cycle one step at a time")
    void transition_rules() {
        Incident i = incident(Incident.Type.OTHER, Incident.Status.REPORTED);
        StepVerifier.create(service.transition(manager, i.getId(), new IncidentCaseService.TransitionCommand(
                        Incident.Status.RESOLVED, null, null, null, null, null, null)))
                .expectErrorSatisfies(e -> assertCode(e, OperationException.incidentInvalidTransition("a", "b"))).verify();
        StepVerifier.create(service.transition(manager, i.getId(), new IncidentCaseService.TransitionCommand(
                        null, null, null, null, null, null, null)))
                .expectError(OperationException.class).verify();
        StepVerifier.create(service.transition(manager, i.getId(), new IncidentCaseService.TransitionCommand(
                        Incident.Status.CANCELLED, null, " ", null, null, null, null)))
                .expectErrorSatisfies(e -> assertCode(e, OperationException.incidentReasonRequired())).verify();
    }

    @Test
    @DisplayName("Acknowledging assigns the handler; investigating and resolving update the incident and notify")
    void transition_flow() {
        Incident i = incident(Incident.Type.OTHER, Incident.Status.REPORTED);
        StepVerifier.create(service.transition(manager, i.getId(), new IncidentCaseService.TransitionCommand(
                        Incident.Status.ACKNOWLEDGED, null, "on it", null, null, null, null)))
                .expectNextCount(1).verifyComplete();
        assertEquals(Incident.Status.ACKNOWLEDGED, i.getStatus());
        assertEquals(manager, caseStore.get(i.getId()).getHandlerId());
        assertNotNull(caseStore.get(i.getId()).getAcknowledgedAt());
        StepVerifier.create(service.transition(manager, i.getId(), new IncidentCaseService.TransitionCommand(
                Incident.Status.UNDER_INVESTIGATION, null, null, null, null, null, null))).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.transition(manager, i.getId(), new IncidentCaseService.TransitionCommand(
                        Incident.Status.RESOLVED, null, null, "replaced", "Wear", "Check", "COMPANY")))
                .expectNextCount(1).verifyComplete();
        assertEquals(Incident.Status.RESOLVED, i.getStatus());
        assertEquals("Wear", caseStore.get(i.getId()).getRootCause());
        verify(notifier).statusChanged(i, Incident.Status.UNDER_INVESTIGATION, Incident.Status.RESOLVED, manager, "replaced");
        verify(impact, times(3)).applyImpact(any(), eq(manager));
        assertEquals("RESOLVED", db.last("INSERT INTO fleet.incident_events").bindings().get("to"));
    }

    @Test
    @DisplayName("Closing an incomplete case is refused; a complete one closes")
    void transition_close() {
        Incident i = incident(Incident.Type.OTHER, Incident.Status.RESOLVED);
        caseOf(i);
        db.on("SELECT COUNT(*) AS n FROM fleet.incident_attachments", row("n", 0L));
        StepVerifier.create(service.transition(manager, i.getId(), new IncidentCaseService.TransitionCommand(
                        Incident.Status.CLOSED, null, null, null, null, null, null)))
                .expectErrorSatisfies(e -> assertCode(e, OperationException.incidentCaseIncomplete("x"))).verify();
        db.on("SELECT COUNT(*) AS n FROM fleet.incident_attachments", row("n", 2L));
        i.restoreStatus(Incident.Status.RESOLVED, null);
        StepVerifier.create(service.transition(manager, i.getId(), new IncidentCaseService.TransitionCommand(
                        Incident.Status.CLOSED, null, null, null, "Wear", "Check", "COMPANY")))
                .expectNextCount(1).verifyComplete();
        assertEquals(Incident.Status.CLOSED, i.getStatus());
        assertNotNull(caseStore.get(i.getId()).getClosedAt());
    }

    @Test
    @DisplayName("Cancelling records the trimmed reason")
    void transition_cancel() {
        Incident i = incident(Incident.Type.OTHER, Incident.Status.REPORTED);
        StepVerifier.create(service.transition(manager, i.getId(), new IncidentCaseService.TransitionCommand(
                        Incident.Status.CANCELLED, null, " duplicate ", null, null, null, null)))
                .expectNextCount(1).verifyComplete();
        assertEquals("duplicate", caseStore.get(i.getId()).getCancelReason());
        assertEquals(Incident.Status.CANCELLED, i.getStatus());
    }

    @Test
    @DisplayName("Immobilisation decisions need a reason and are traced and notified")
    void immobilization() {
        Incident i = incident(Incident.Type.OTHER, Incident.Status.ACKNOWLEDGED);
        StepVerifier.create(service.setImmobilization(manager, i.getId(), true, " ")).expectError(OperationException.class).verify();
        StepVerifier.create(service.setImmobilization(manager, i.getId(), true, " unsafe ")).expectNextCount(1).verifyComplete();
        assertTrue(i.immobilizesVehicle());
        assertEquals("IMMOBILIZED", db.last("INSERT INTO fleet.incident_events").bindings().get("type"));
        verify(notifier).immobilization(i, true, manager, "unsafe");
        StepVerifier.create(service.setImmobilization(manager, i.getId(), false, "fixed")).expectNextCount(1).verifyComplete();
        assertEquals("RELEASED", db.last("INSERT INTO fleet.incident_events").bindings().get("type"));
    }

    @Test
    @DisplayName("Attachments must be uploaded files; unknown kinds default to PHOTO")
    void attachments() {
        Incident i = incident(Incident.Type.OTHER, Incident.Status.REPORTED);
        StepVerifier.create(service.addAttachment(driver, i.getId(), new IncidentCaseService.AttachmentCommand("PHOTO", "http://x", null, null, null)))
                .expectErrorSatisfies(e -> assertCode(e, OperationException.incidentFileRequired())).verify();
        StepVerifier.create(service.addAttachment(driver, i.getId(), new IncidentCaseService.AttachmentCommand("VIDEO",
                "/api/v1/files/a.jpg", "a.jpg", "image/jpeg", 100L), true)).expectNextCount(1).verifyComplete();
        assertEquals("PHOTO", db.last("INSERT INTO fleet.incident_attachments").bindings().get("kind"));
        verify(notifier).attachmentAdded(i, driver, true, "a.jpg");
        StepVerifier.create(service.addAttachment(manager, i.getId(), new IncidentCaseService.AttachmentCommand("REPORT",
                "/api/v1/files/r.pdf", null, null, null))).expectNextCount(1).verifyComplete();
        assertTrue(db.last("INSERT INTO fleet.incident_attachments").bindings().containsKey("name"));
    }

    @Test
    @DisplayName("Messages: required text, request for information, driver answer and driver comment")
    void comments() {
        Incident i = incident(Incident.Type.OTHER, Incident.Status.ACKNOWLEDGED);
        StepVerifier.create(service.comment(manager, i.getId(), false, " ", false))
                .expectErrorSatisfies(e -> assertCode(e, OperationException.incidentMessageRequired())).verify();
        StepVerifier.create(service.comment(manager, i.getId(), false, "Send photos", true)).expectNextCount(1).verifyComplete();
        assertEquals("INFO_REQUESTED", db.last("INSERT INTO fleet.incident_events").bindings().get("type"));
        StepVerifier.create(service.comment(driver, i.getId(), true, "x".repeat(2500), false)).expectNextCount(1).verifyComplete();
        assertEquals("DRIVER_COMMENT", db.last("INSERT INTO fleet.incident_events").bindings().get("type"));
        assertEquals(2000, db.last("INSERT INTO fleet.incident_events").bindings().get("note").toString().length());
        db.on("FROM fleet.incident_events e LEFT JOIN", row("created_at", LocalDateTime.now(), "event_type", "INFO_REQUESTED",
                "from_status", null, "to_status", null, "who", "Mary", "note", "photos?", "by_driver", false));
        StepVerifier.create(service.comment(driver, i.getId(), true, "here", false)).expectNextCount(1).verifyComplete();
        assertEquals("INFO_PROVIDED", db.last("INSERT INTO fleet.incident_events").bindings().get("type"));
        verify(notifier).driverMessage(i, driver, true, "here");
        verify(notifier).staffMessage(i, manager, true, "Send photos");
    }

    @Test
    @DisplayName("A real cost becomes an incident expense and is traced")
    void addCost() {
        Incident i = incident(Incident.Type.OTHER, Incident.Status.ACKNOWLEDGED);
        StepVerifier.create(service.addCost(manager, i.getId(), new IncidentCaseService.CostCommand("TOWING",
                new BigDecimal("15000"), "tow", "/r", "r", "image/png"))).expectNextCount(1).verifyComplete();
        verify(expenses).createIncidentCost(argThat(c -> c.incidentId().equals(i.getId()) && c.vehicleId().equals(vehicle)
                && "TOWING".equals(c.nature()) && manager.equals(c.createdBy())));
        assertEquals("COST_ADDED", db.last("INSERT INTO fleet.incident_events").bindings().get("type"));
    }

    @Test
    @DisplayName("A repair order opens a maintenance once and attaches it to the case")
    void repairOrder() {
        Incident i = incident(Incident.Type.BREAKDOWN, Incident.Status.ACKNOWLEDGED);
        Maintenance m = new Maintenance(UUID.randomUUID(), "Repair", null, null, null, null, null, vehicle, null, null, null);
        when(maintenances.createMaintenance(any())).thenReturn(Mono.just(m));
        StepVerifier.create(service.createRepairOrder(manager, i.getId(), null)).expectNextCount(1).verifyComplete();
        assertEquals(m.getId(), caseStore.get(i.getId()).getMaintenanceId());
        verify(maintenances).createMaintenance(argThat(c -> c.subject().equals("Réparation : Panne")));
        verify(notifier).repairOrder(i, manager, m.getId(), "Réparation : Panne");
        StepVerifier.create(service.createRepairOrder(manager, i.getId(), "again")).expectNextCount(1).verifyComplete();
        verify(maintenances, times(1)).createMaintenance(any());
    }
}
