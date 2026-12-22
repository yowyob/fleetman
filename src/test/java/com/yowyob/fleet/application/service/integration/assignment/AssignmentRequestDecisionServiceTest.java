package com.yowyob.fleet.application.service.integration.assignment;

import com.yowyob.fleet.application.service.AccessScopeService;
import com.yowyob.fleet.application.service.TripAvailabilityService;
import com.yowyob.fleet.application.service.integration.MissionReferenceStore;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentDecisionDtos.AcceptCommand;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentDecisionDtos.RefuseCommand;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.FleetException;
import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.domain.model.Trip;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase.CreateTripCommand;
import com.yowyob.fleet.domain.ports.out.IntegrationEventPort;
import com.yowyob.fleet.domain.ports.out.IntegrationEventPort.AssignmentRequestDecided;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AssignmentRequestDecisionServiceTest {

    static final UUID ACTOR = UUID.randomUUID();
    static final UUID REQUEST = UUID.randomUUID();
    static final UUID CLIENT = UUID.randomUUID();
    static final UUID COMPANY = UUID.randomUUID();
    static final UUID FLEET = UUID.randomUUID();
    static final UUID PREF_VEHICLE = UUID.randomUUID();
    static final UUID PREF_DRIVER = UUID.randomUUID();
    static final UUID TRIP = UUID.randomUUID();
    static final UUID STOP1 = UUID.randomUUID();
    static final UUID STOP2 = UUID.randomUUID();
    /** 25/11/2026 07:00 heure du Cameroun. */
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-25T06:00:00Z"), AssignmentDecisionMission.ZONE);

    static final String MISSION = """
            {"object":"Livraison de 12 colis","departureLocation":"Dépôt de Douala","stops":[
              {"type":"PICKUP","location":"Entrepôt Bonabéri","latitude":4.07,"longitude":9.68,
               "plannedArrival":"2026-11-25T08:30:00Z","contactName":"Paul","contactPhone":"+237600000000",
               "references":[{"system":"shop","type":"pickup","id":"PK-1"}]},
              {"stopType":"delivery","location":"Client Akwa","instructions":"Sonner deux fois",
               "plannedArrival":"2026-11-25T11:00:00",
               "references":[{"system":"shop","type":"parcel","id":"PKG-1"},{"system":"shop","type":"parcel","id":"PKG-2"}]}
            ]}""";
    static final String MISSION_REFS = "[{\"system\":\"shop\",\"type\":\"order\",\"id\":\"ORD-184\"}]";

    FakeDb db;
    AccessScopeService scope;
    TripAvailabilityService availability;
    ManageTripUseCase trips;
    MissionReferenceStore refs;
    IntegrationEventPort events;
    TransactionalOperator tx;
    AssignmentRequestDecisionService service;
    final ObjectMapper json = JsonMapper.builder().build();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        db = new FakeDb();
        scope = Reactive.mock(AccessScopeService.class);
        availability = Reactive.mock(TripAvailabilityService.class);
        trips = Reactive.mock(ManageTripUseCase.class);
        refs = Reactive.mock(MissionReferenceStore.class);
        events = Reactive.mock(IntegrationEventPort.class);
        tx = Mockito.mock(TransactionalOperator.class);
        when(tx.transactional(Mockito.<Mono<Object>>any())).thenAnswer(inv -> inv.getArgument(0));
        when(scope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        service = new AssignmentRequestDecisionService(db.client, scope, availability, trips, refs, events, json, tx, CLOCK);
    }

    static Map<String, Object> request(String status, LocalDateTime expiresAt) {
        return FakeDb.row("id", REQUEST, "client_id", CLIENT, "client_name", "Boutique Akwa", "client_system", "shop",
                "external_ref", "ORD-184", "company_id", COMPANY, "fleet_id", FLEET, "fleet_name", "Flotte Douala",
                "slot_start", LocalDateTime.parse("2026-11-25T08:00:00"), "slot_end", LocalDateTime.parse("2026-11-25T12:00:00"),
                "preferred_vehicle_id", PREF_VEHICLE, "preferred_vehicle_plate", "LT-123-AA",
                "preferred_driver_id", PREF_DRIVER, "preferred_driver_name", "Jean Ekané",
                "mission_json", MISSION, "references_json", MISSION_REFS, "status", status, "expires_at", expiresAt,
                "trip_id", null, "trip_code", null, "vehicle_id", null, "vehicle_plate", null, "driver_id", null,
                "driver_name", null, "refusal_code", null, "refusal_reason", null, "decided_by", null, "decided_at", null,
                "cancel_reason", null, "cancelled_at", null, "correlation_id", "corr-1",
                "created_at", LocalDateTime.parse("2026-11-25T06:30:00"));
    }

    static Map<String, Object> pending() {
        return request("PENDING", LocalDateTime.parse("2026-11-25T07:30:00"));
    }

    void tripCreated() {
        Trip trip = Mockito.mock(Trip.class);
        when(trip.getId()).thenReturn(TRIP);
        when(trips.createTrip(any())).thenReturn(Mono.just(trip));
        db.on("FROM fleet.trip_stops", FakeDb.row("id", STOP1), FakeDb.row("id", STOP2));
    }

    static void assertCode(Throwable e, String code, int status) {
        assertThat(e).isInstanceOf(DomainException.class);
        assertThat(((DomainException) e).getBusinessCode()).isEqualTo(code);
        assertThat(((DomainException) e).getStatus().value()).isEqualTo(status);
    }

    // ── Acceptation ──────────────────────────────────────────────────────────

    @Test
    void accept_createsTheTripWithTheRequestedMission_attachesReferences_andPublishes() {
        db.on("WHERE r.id = :id", pending());
        db.onUpdate("SET status = 'ACCEPTED'", 1);
        tripCreated();

        StepVerifier.create(service.accept(ACTOR, REQUEST, null))
                .assertNext(v -> assertThat(v.id()).isEqualTo(REQUEST))
                .verifyComplete();

        ArgumentCaptor<CreateTripCommand> cmd = ArgumentCaptor.forClass(CreateTripCommand.class);
        verify(trips).createTrip(cmd.capture());
        CreateTripCommand c = cmd.getValue();
        assertThat(c.vehicleId()).isEqualTo(PREF_VEHICLE);
        assertThat(c.driverId()).isEqualTo(PREF_DRIVER);
        assertThat(c.fleetId()).isEqualTo(FLEET);
        assertThat(c.managerId()).isEqualTo(ACTOR);
        assertThat(c.startDate()).isEqualTo(LocalDate.parse("2026-11-25"));
        assertThat(c.startTime()).isEqualTo(LocalTime.parse("08:00"));
        assertThat(c.scheduledReturnDatetime()).isEqualTo(LocalDateTime.parse("2026-11-25T12:00:00"));
        assertThat(c.missionObject()).isEqualTo("Livraison de 12 colis");
        assertThat(c.departureLocation()).isEqualTo("Dépôt de Douala");
        assertThat(c.stops()).hasSize(2);
        assertThat(c.stops().get(0).stopType()).isEqualTo("PICKUP");
        assertThat(c.stops().get(0).latitude()).isEqualByComparingTo(new BigDecimal("4.07"));
        // 08:30 UTC = 09:30 au Cameroun.
        assertThat(c.stops().get(0).plannedArrival()).isEqualTo(LocalDateTime.parse("2026-11-25T09:30:00"));
        assertThat(c.stops().get(0).contactPhone()).isEqualTo("+237600000000");
        assertThat(c.stops().get(1).stopType()).isEqualTo("DELIVERY");
        assertThat(c.stops().get(1).instructions()).isEqualTo("Sonner deux fois");

        FakeDb.Executed claim = db.last("SET status = 'ACCEPTED'");
        assertThat(claim.sql()).contains("status = 'PENDING'").contains("expires_at > :now");
        assertThat(claim.bindings()).containsEntry("vehicle", PREF_VEHICLE).containsEntry("driver", PREF_DRIVER)
                .containsEntry("by", ACTOR).containsEntry("now", LocalDateTime.parse("2026-11-25T07:00:00"));
        assertThat(db.last("SET trip_id = :trip").bindings()).containsEntry("trip", TRIP).containsEntry("id", REQUEST);

        verify(refs).add(TRIP, null, CLIENT, List.of(new ExternalReference("shop", "order", "ORD-184")));
        verify(refs).add(TRIP, STOP1, CLIENT, List.of(new ExternalReference("shop", "pickup", "PK-1")));
        verify(refs).add(TRIP, STOP2, CLIENT, List.of(new ExternalReference("shop", "parcel", "PKG-1"),
                new ExternalReference("shop", "parcel", "PKG-2")));

        ArgumentCaptor<AssignmentRequestDecided> event = ArgumentCaptor.forClass(AssignmentRequestDecided.class);
        verify(events).assignmentRequestDecided(event.capture());
        assertThat(event.getValue()).isEqualTo(new AssignmentRequestDecided(REQUEST, "ORD-184", "ACCEPTED", TRIP,
                PREF_VEHICLE, PREF_DRIVER, null, null, COMPANY, "corr-1"));
        verify(tx).transactional(Mockito.<Mono<Object>>any());
    }

    @Test
    void accept_usesTheCrewChosenByTheManager() {
        db.on("WHERE r.id = :id", pending());
        db.onUpdate("SET status = 'ACCEPTED'", 1);
        tripCreated();
        UUID vehicle = UUID.randomUUID();
        UUID driver = UUID.randomUUID();

        StepVerifier.create(service.accept(ACTOR, REQUEST, new AcceptCommand(vehicle, driver))).expectNextCount(1).verifyComplete();

        ArgumentCaptor<CreateTripCommand> cmd = ArgumentCaptor.forClass(CreateTripCommand.class);
        verify(trips).createTrip(cmd.capture());
        assertThat(cmd.getValue().vehicleId()).isEqualTo(vehicle);
        assertThat(cmd.getValue().driverId()).isEqualTo(driver);
    }

    @Test
    void accept_refusedByATripRule_returnsTheRuleError_andPublishesNothing() {
        db.on("WHERE r.id = :id", pending());
        db.onUpdate("SET status = 'ACCEPTED'", 1);
        when(trips.createTrip(any())).thenReturn(Mono.error(TripException.vehicleOccupied()));

        StepVerifier.create(service.accept(ACTOR, REQUEST, null))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_003", 409))
                .verify();

        // La réservation et la création sont dans la même transaction : l'erreur l'annule (demande toujours PENDING).
        verify(tx).transactional(Mockito.<Mono<Object>>any());
        assertThat(db.ran("SET trip_id")).isFalse();
        verify(refs, never()).add(any(), any(), any(), any());
        verify(events, never()).assignmentRequestDecided(any());
    }

    @Test
    void accept_withoutTripCreated_neverLeavesAnAcceptedRequest() {
        db.on("WHERE r.id = :id", pending());
        db.onUpdate("SET status = 'ACCEPTED'", 1);
        when(trips.createTrip(any())).thenReturn(Mono.empty());

        StepVerifier.create(service.accept(ACTOR, REQUEST, null)).expectError(IllegalStateException.class).verify();
        verify(events, never()).assignmentRequestDecided(any());
    }

    @Test
    void accept_alreadyDecided_isAConflict() {
        db.on("WHERE r.id = :id", request("REFUSED", LocalDateTime.parse("2026-11-25T07:30:00")));

        StepVerifier.create(service.accept(ACTOR, REQUEST, null))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_203", 409))
                .verify();
        verify(trips, never()).createTrip(any());
    }

    @Test
    void accept_expired_isAConflict() {
        db.on("WHERE r.id = :id", request("PENDING", LocalDateTime.parse("2026-11-25T06:59:00")));

        StepVerifier.create(service.accept(ACTOR, REQUEST, null))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_204", 409))
                .verify();
        verify(trips, never()).createTrip(any());
    }

    @Test
    void accept_lostToASimultaneousDecision_isAConflict_withoutCreatingATrip() {
        db.on("WHERE r.id = :id", pending());
        db.onUpdate("SET status = 'ACCEPTED'", 0);
        db.on("SELECT status, expires_at", FakeDb.row("status", "ACCEPTED", "expires_at", LocalDateTime.parse("2026-11-25T07:30:00")));

        StepVerifier.create(service.accept(ACTOR, REQUEST, null))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_203", 409))
                .verify();
        verify(trips, never()).createTrip(any());
        verify(events, never()).assignmentRequestDecided(any());
    }

    @Test
    void accept_withoutVehicleOrDriver_isRejected() {
        Map<String, Object> row = pending();
        row.put("preferred_driver_id", null);
        db.on("WHERE r.id = :id", row);

        StepVerifier.create(service.accept(ACTOR, REQUEST, new AcceptCommand(UUID.randomUUID(), null)))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_205", 400))
                .verify();
        assertThat(db.ran("SET status = 'ACCEPTED'")).isFalse();
    }

    @Test
    void accept_unreadableMission_isRejectedBeforeAnyChange() {
        Map<String, Object> row = pending();
        row.put("mission_json", "{not json");
        db.on("WHERE r.id = :id", row);

        StepVerifier.create(service.accept(ACTOR, REQUEST, null))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_208", 422))
                .verify();
        assertThat(db.ran("SET status = 'ACCEPTED'")).isFalse();
    }

    @Test
    void requestOfAFleetOutsideTheScope_isForbidden() {
        db.on("WHERE r.id = :id", pending());
        when(scope.assertFleetAccess(ACTOR, FLEET)).thenReturn(Mono.error(FleetException.accessDenied()));

        StepVerifier.create(service.accept(ACTOR, REQUEST, null))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_202", 403))
                .verify();
        StepVerifier.create(service.get(ACTOR, REQUEST))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_202", 403))
                .verify();
        verify(trips, never()).createTrip(any());
    }

    @Test
    void unknownRequest_isNotFound() {
        StepVerifier.create(service.get(ACTOR, REQUEST))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_201", 404))
                .verify();
    }

    // ── Refus ────────────────────────────────────────────────────────────────

    @Test
    void refuse_recordsTheDecision_andPublishesIt() {
        db.on("WHERE r.id = :id", pending());
        db.onUpdate("SET status = 'REFUSED'", 1);

        StepVerifier.create(service.refuse(ACTOR, REQUEST, new RefuseCommand(null, "  Aucun véhicule frigorifique  ")))
                .expectNextCount(1).verifyComplete();

        FakeDb.Executed update = db.last("SET status = 'REFUSED'");
        assertThat(update.sql()).contains("status = 'PENDING'");
        assertThat(update.bindings()).containsEntry("code", "MANAGER_REFUSED")
                .containsEntry("reason", "Aucun véhicule frigorifique").containsEntry("by", ACTOR);
        verify(events).assignmentRequestDecided(new AssignmentRequestDecided(REQUEST, "ORD-184", "REFUSED", null, null,
                null, "MANAGER_REFUSED", "Aucun véhicule frigorifique", COMPANY, "corr-1"));
        verify(trips, never()).createTrip(any());
    }

    @Test
    void refuse_keepsAValidCustomCode() {
        db.on("WHERE r.id = :id", pending());
        db.onUpdate("SET status = 'REFUSED'", 1);

        StepVerifier.create(service.refuse(ACTOR, REQUEST, new RefuseCommand("no_capacity", "Plus de place")))
                .expectNextCount(1).verifyComplete();
        assertThat(db.last("SET status = 'REFUSED'").bindings()).containsEntry("code", "NO_CAPACITY");
    }

    @Test
    void refuse_needsAReason_andAValidCode() {
        StepVerifier.create(service.refuse(ACTOR, REQUEST, new RefuseCommand(null, " ")))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_206", 400)).verify();
        StepVerifier.create(service.refuse(ACTOR, REQUEST, null))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_206", 400)).verify();
        StepVerifier.create(service.refuse(ACTOR, REQUEST, new RefuseCommand(null, "x".repeat(501))))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_206", 400)).verify();
        StepVerifier.create(service.refuse(ACTOR, REQUEST, new RefuseCommand("bad code!", "Motif")))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_207", 400)).verify();
        assertThat(db.executed()).isEmpty();
    }

    @Test
    void refuse_onADecidedRequest_isAConflict() {
        db.on("WHERE r.id = :id", request("CANCELLED", LocalDateTime.parse("2026-11-25T07:30:00")));

        StepVerifier.create(service.refuse(ACTOR, REQUEST, new RefuseCommand(null, "Motif")))
                .expectErrorSatisfies(e -> {
                    assertCode(e, "ASG_203", 409);
                    assertThat(e.getMessage()).doesNotContain("—");
                })
                .verify();
        verify(events, never()).assignmentRequestDecided(any());
    }

    @Test
    void refuse_raceWithExpiry_isAConflict() {
        db.on("WHERE r.id = :id", pending());
        db.onUpdate("SET status = 'REFUSED'", 0);
        db.on("SELECT status, expires_at", FakeDb.row("status", "EXPIRED", "expires_at", LocalDateTime.parse("2026-11-25T07:30:00")));

        StepVerifier.create(service.refuse(ACTOR, REQUEST, new RefuseCommand(null, "Motif")))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_203", 409))
                .verify();
        verify(events, never()).assignmentRequestDecided(any());
    }

    // ── Lecture ──────────────────────────────────────────────────────────────

    @Test
    void list_isScopedToManagedFleets_andMapsTheMission() {
        db.on("ORDER BY r.created_at DESC", pending());

        StepVerifier.create(service.list(ACTOR, "pending", null, null))
                .assertNext(v -> {
                    assertThat(v.clientName()).isEqualTo("Boutique Akwa");
                    assertThat(v.externalRef()).isEqualTo("ORD-184");
                    assertThat(v.fleetName()).isEqualTo("Flotte Douala");
                    assertThat(v.object()).isEqualTo("Livraison de 12 colis");
                    assertThat(v.stops()).hasSize(2);
                    assertThat(v.stops().get(1).rank()).isEqualTo(2);
                    assertThat(v.stops().get(1).references()).hasSize(2);
                    assertThat(v.references()).containsExactly(new ExternalReference("shop", "order", "ORD-184"));
                    assertThat(v.preferredVehiclePlate()).isEqualTo("LT-123-AA");
                    assertThat(v.preferredDriverName()).isEqualTo("Jean Ekané");
                    assertThat(v.expired()).isFalse();
                })
                .verifyComplete();
        FakeDb.Executed q = db.last("ORDER BY r.created_at DESC");
        assertThat(q.sql()).contains("f.manager_id = :actor OR f.company_id = :actor").contains("r.status = :status");
        assertThat(q.bindings()).containsEntry("status", "PENDING").containsEntry("limit", 100);
    }

    @Test
    void list_rejectsAnUnknownStatus_andAFleetOutsideTheScope() {
        StepVerifier.create(service.list(ACTOR, "DONE", null, null))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_209", 400)).verify();
        when(scope.assertFleetAccess(ACTOR, FLEET)).thenReturn(Mono.error(FleetException.accessDenied()));
        StepVerifier.create(service.list(ACTOR, null, FLEET, null))
                .expectErrorSatisfies(e -> assertCode(e, "ASG_202", 403)).verify();
    }

    @Test
    void availability_usesTheRequestSlot_andFlagsThePreferences() {
        db.on("WHERE r.id = :id", pending());
        var vehicle = new TripAvailabilityService.VehicleOption(PREF_VEHICLE, "LT-123-AA", null, null, FLEET, "Flotte Douala",
                "AVAILABLE", null, null, null);
        when(availability.find(eq(ACTOR), any())).thenReturn(Mono.just(
                new TripAvailabilityService.Availability(List.of(vehicle), List.of(), 2, 3)));

        StepVerifier.create(service.availability(ACTOR, REQUEST, null, null))
                .assertNext(a -> {
                    assertThat(a.preferredVehicleFree()).isTrue();
                    assertThat(a.preferredDriverFree()).isFalse();
                    assertThat(a.unavailableDrivers()).isEqualTo(3);
                })
                .verifyComplete();
        ArgumentCaptor<TripAvailabilityService.Query> q = ArgumentCaptor.forClass(TripAvailabilityService.Query.class);
        verify(availability).find(eq(ACTOR), q.capture());
        assertThat(q.getValue()).isEqualTo(new TripAvailabilityService.Query(LocalDateTime.parse("2026-11-25T08:00:00"),
                LocalDateTime.parse("2026-11-25T12:00:00"), FLEET, null, null, null));
    }

    @Test
    void missionWithoutReferences_parses() {
        var parsed = AssignmentDecisionMission.parse(json,
                "{\"object\":\"o\",\"departureLocation\":\"d\",\"stops\":[{\"type\":\"DELIVERY\",\"location\":\"l\"}]}", null);
        assertThat(parsed.references()).isEmpty();
        assertThat(parsed.stops().get(0).references()).isEmpty();
        assertThat(parsed.stops().get(0).input().plannedArrival()).isNull();
        verify(refs, never()).add(any(), isNull(), any(), any());
    }
}
