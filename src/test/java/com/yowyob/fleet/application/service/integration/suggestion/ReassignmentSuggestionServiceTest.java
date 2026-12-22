package com.yowyob.fleet.application.service.integration.suggestion;

import com.yowyob.fleet.application.service.AccessScopeService;
import com.yowyob.fleet.application.service.AppNotifier;
import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionService.Caller;
import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionService.ClientView;
import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionService.SuggestionInput;
import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionStore.Detailed;
import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionStore.Owner;
import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionStore.Suggestion;
import com.yowyob.fleet.application.service.integration.suggestion.SuggestionRules.Check;
import com.yowyob.fleet.application.service.integration.suggestion.SuggestionRules.Mission;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.FleetException;
import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.model.Trip;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.ReactiveTransaction;
import org.springframework.transaction.ReactiveTransactionManager;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Statuts d'une suggestion, périmètre de l'application cliente et décision du gestionnaire. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ReassignmentSuggestionServiceTest {

    @Mock ReassignmentSuggestionStore store;
    @Mock SuggestionRules rules;
    @Mock AccessScopeService accessScope;
    @Mock AppNotifier notifier;
    @Mock ManageTripUseCase trips;
    @Mock ReactiveTransactionManager transactionManager;

    private ReassignmentSuggestionService service;
    /** 30/11/2026 10:00 heure de Douala. */
    private final LocalDateTime now = LocalDateTime.of(2026, 11, 30, 10, 0);
    private final UUID clientId = UUID.randomUUID();
    private final UUID company = UUID.randomUUID();
    private final UUID fleet = UUID.randomUUID();
    private final UUID trip = UUID.randomUUID();
    private final UUID vehicle = UUID.randomUUID();
    private final UUID driver = UUID.randomUUID();
    private final UUID newVehicle = UUID.randomUUID();
    private final UUID newDriver = UUID.randomUUID();
    private final UUID manager = UUID.randomUUID();
    private final UUID reviewer = UUID.randomUUID();
    private final Caller caller = new Caller(clientId, "Optimiseur", Set.of(company));
    private final List<Check> okChecks = List.of(Check.ok("MISSION_OPEN"), Check.ok("VEHICLE_FREE"));

    @BeforeEach
    void setUp() {
        when(transactionManager.getReactiveTransaction(any())).thenReturn(Mono.just(mock(ReactiveTransaction.class)));
        when(transactionManager.commit(any())).thenReturn(Mono.empty());
        when(transactionManager.rollback(any())).thenReturn(Mono.empty());
        service = new ReassignmentSuggestionService(store, rules, accessScope, notifier, trips, transactionManager);
        service.setClock(Clock.fixed(now.atZone(ReassignmentSuggestionService.ZONE).toInstant(), ReassignmentSuggestionService.ZONE));
        when(store.mission(trip)).thenReturn(Mono.just(mission("SCHEDULED")));
        when(store.vehicleOwner(any())).thenReturn(Mono.just(new Owner(fleet, company)));
        when(store.driverOwner(any())).thenReturn(Mono.just(new Owner(fleet, company)));
        when(store.vehicleOwner(newVehicle)).thenReturn(Mono.just(new Owner(fleet, company)));
        when(store.driverOwner(newDriver)).thenReturn(Mono.just(new Owner(fleet, company)));
        when(store.insert(any())).thenReturn(Mono.empty());
        when(store.labels(any(), any())).thenReturn(Mono.just(new String[]{"LT-123-AA", "Jean Mbarga"}));
        when(store.reviewer(fleet)).thenReturn(Mono.just(reviewer));
        when(store.expireDue(any(), any())).thenReturn(Mono.just(0L));
        when(store.decide(any(), any(), any(), any(), any())).thenReturn(Mono.just(1L));
        when(rules.evaluate(any(), any(), any())).thenReturn(Mono.just(okChecks));
        when(notifier.toUser(any(), any(), any(), any(), any(), any(), any())).thenReturn(Mono.empty());
        when(accessScope.assertFleetAccess(manager, fleet)).thenReturn(Mono.empty());
        when(trips.updateTripVehicle(any(), any(), any())).thenReturn(Mono.just(mock(Trip.class)));
        when(trips.updateTripDriver(any(), any(), any())).thenReturn(Mono.just(mock(Trip.class)));
        when(trips.updateTrip(any(), any())).thenReturn(Mono.just(mock(Trip.class)));
    }

    private Mission mission(String status) {
        return new Mission(trip, "TRP-1", fleet, company, vehicle, driver, status,
                LocalDate.of(2026, 12, 1), LocalTime.of(8, 0), LocalDateTime.of(2026, 12, 1, 12, 0));
    }

    private SuggestionInput input(UUID v, UUID d) {
        return new SuggestionInput(trip, v, d, "Retard probable de 45 min", new BigDecimal("0.8"), null);
    }

    private Suggestion pending(UUID v, UUID d, String status, LocalDateTime expiresAt) {
        return new Suggestion(UUID.randomUUID(), clientId, trip, fleet, company, v, d, "motif", null, status, okChecks,
                expiresAt, null, null, null, null, now.minusHours(1));
    }

    private void stored(Suggestion s) {
        when(store.lock(s.id())).thenReturn(Mono.just(s));
        when(store.find(s.id())).thenReturn(Mono.just(new Detailed(s, "TRP-1", "SCHEDULED", "Optimiseur", vehicle,
                "LT-1", driver, "Paul", null, null)));
    }

    private static void expectCode(Mono<?> mono, String code) {
        StepVerifier.create(mono)
                .expectErrorSatisfies(e -> assertThat(((DomainException) e).getBusinessCode()).isEqualTo(code))
                .verify();
    }

    // ── Soumission ───────────────────────────────────────────────────────────

    @Test
    void validSuggestion_isPendingDecision_storedAndNotifiedToTheFleetReviewer() {
        ClientView view = service.submit(caller, input(newVehicle, null), "corr-42").block();

        assertThat(view.status()).isEqualTo("PENDING_DECISION");
        assertThat(view.checks()).isEqualTo(okChecks);
        assertThat(view.missionId()).isEqualTo(trip);
        assertThat(view.confidence()).isEqualByComparingTo("0.800");
        ArgumentCaptor<Suggestion> saved = ArgumentCaptor.forClass(Suggestion.class);
        verify(store).insert(saved.capture());
        assertThat(saved.getValue().correlationId()).isEqualTo("corr-42");
        assertThat(saved.getValue().clientId()).isEqualTo(clientId);
        // Mission à venir : la suggestion expire au départ prévu.
        assertThat(saved.getValue().expiresAt()).isEqualTo(LocalDateTime.of(2026, 12, 1, 8, 0));
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(notifier).toUser(eq(reviewer), isNull(), anyString(), message.capture(), any(),
                eq("REASSIGNMENT_SUGGESTED"), any());
        assertThat(message.getValue()).contains("Optimiseur", "TRP-1", "LT-123-AA").doesNotContain("—");
    }

    @Test
    void failedRule_isRejectedByRules_withoutNotification() {
        when(rules.evaluate(any(), any(), any())).thenReturn(Mono.just(List.of(Check.ok("MISSION_OPEN"),
                Check.failed("VEHICLE_FREE", "TRP_013"))));
        ClientView view = service.submit(caller, input(newVehicle, null), null).block();
        assertThat(view.status()).isEqualTo("REJECTED_BY_RULES");
        assertThat(view.checks()).contains(Check.failed("VEHICLE_FREE", "TRP_013"));
        verify(store).insert(any());
        verify(notifier, never()).toUser(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void departedMission_defaultExpiryIsTwoHours() {
        when(store.mission(trip)).thenReturn(Mono.just(mission("DEPARTED")));
        service.submit(caller, input(null, newDriver), null).block();
        ArgumentCaptor<Suggestion> saved = ArgumentCaptor.forClass(Suggestion.class);
        verify(store).insert(saved.capture());
        assertThat(saved.getValue().expiresAt()).isEqualTo(now.plusHours(2));
    }

    @Test
    void explicitExpiry_isConvertedToDoualaTime() {
        OffsetDateTime at = OffsetDateTime.of(2026, 11, 30, 15, 0, 0, 0, ZoneOffset.UTC);
        service.submit(caller, new SuggestionInput(trip, newVehicle, null, "x", null, at), null).block();
        ArgumentCaptor<Suggestion> saved = ArgumentCaptor.forClass(Suggestion.class);
        verify(store).insert(saved.capture());
        assertThat(saved.getValue().expiresAt()).isEqualTo(LocalDateTime.of(2026, 11, 30, 16, 0));
    }

    @Test
    void invalidInputs_areRejectedBeforeAnyLookup() {
        expectCode(service.submit(caller, new SuggestionInput(null, newVehicle, null, "x", null, null), null), "INT_401");
        expectCode(service.submit(caller, input(null, null), null), "INT_402");
        expectCode(service.submit(caller, new SuggestionInput(trip, newVehicle, null, "  ", null, null), null), "INT_403");
        expectCode(service.submit(caller, new SuggestionInput(trip, newVehicle, null, "x".repeat(1001), null, null), null),
                "INT_403");
        expectCode(service.submit(caller, new SuggestionInput(trip, newVehicle, null, "x", new BigDecimal("1.2"), null), null),
                "INT_404");
        expectCode(service.submit(caller, new SuggestionInput(trip, newVehicle, null, "x", null,
                OffsetDateTime.of(2026, 11, 30, 8, 0, 0, 0, ZoneOffset.UTC)), null), "INT_405");
        verify(store, never()).mission(any());
    }

    @Test
    void suggestionIdenticalToThePlan_isRefused() {
        expectCode(service.submit(caller, input(vehicle, driver), null), "INT_406");
        verify(store, never()).insert(any());
    }

    @Test
    void missionNotVisible_answers404Or403() {
        when(store.mission(trip)).thenReturn(Mono.empty());
        expectCode(service.submit(caller, input(newVehicle, null), null), "INT_005");
        when(store.mission(trip)).thenReturn(Mono.just(new Mission(trip, "T", fleet, UUID.randomUUID(), vehicle, driver,
                "SCHEDULED", LocalDate.of(2026, 12, 1), null, null)));
        expectCode(service.submit(caller, input(newVehicle, null), null), "INT_004");
    }

    @Test
    void suggestedResourceOfAnotherCompany_answers403_andUnknownOne404() {
        when(store.vehicleOwner(newVehicle)).thenReturn(Mono.just(new Owner(UUID.randomUUID(), UUID.randomUUID())));
        expectCode(service.submit(caller, input(newVehicle, null), null), "INT_004");
        when(store.driverOwner(newDriver)).thenReturn(Mono.empty());
        expectCode(service.submit(caller, input(null, newDriver), null), "INT_005");
        verify(store, never()).insert(any());
    }

    @Test
    void clientOnlyReadsItsOwnSuggestions() {
        Suggestion s = pending(newVehicle, null, "PENDING_DECISION", now.plusHours(3));
        stored(s);
        assertThat(service.getForClient(caller, s.id()).block().id()).isEqualTo(s.id());
        expectCode(service.getForClient(new Caller(UUID.randomUUID(), "Autre", Set.of(company)), s.id()), "INT_407");
        verify(store, org.mockito.Mockito.atLeastOnce()).expireDue(s.id(), now);
    }

    // ── Décision du gestionnaire ─────────────────────────────────────────────

    @Test
    void apply_vehicleOnly_usesTheTripVehicleReassignment_thenMarksApplied() {
        Suggestion s = pending(newVehicle, null, "PENDING_DECISION", now.plusHours(3));
        stored(s);
        StepVerifier.create(service.apply(manager, s.id())).expectNextCount(1).verifyComplete();
        verify(trips).updateTripVehicle(trip, newVehicle, manager);
        verify(store).decide(s.id(), "APPLIED", manager, now, null);
    }

    @Test
    void apply_driverOnly_usesTheTripDriverReassignment() {
        Suggestion s = pending(null, newDriver, "PENDING_DECISION", now.plusHours(3));
        stored(s);
        service.apply(manager, s.id()).block();
        verify(trips).updateTripDriver(trip, newDriver, manager);
        verify(trips, never()).updateTripVehicle(any(), any(), any());
    }

    @Test
    void apply_vehicleAndDriver_areValidatedTogether() {
        Suggestion s = pending(newVehicle, newDriver, "PENDING_DECISION", now.plusHours(3));
        stored(s);
        service.apply(manager, s.id()).block();
        ArgumentCaptor<ManageTripUseCase.UpdateTripCommand> cmd = ArgumentCaptor.forClass(ManageTripUseCase.UpdateTripCommand.class);
        verify(trips).updateTrip(eq(trip), cmd.capture());
        assertThat(cmd.getValue().vehicleId()).isEqualTo(newVehicle);
        assertThat(cmd.getValue().driverId()).isEqualTo(newDriver);
        assertThat(cmd.getValue().managerId()).isEqualTo(manager);
        assertThat(cmd.getValue().startDate()).isNull();
        assertThat(cmd.getValue().scheduledReturnDatetime()).isNull();
    }

    @Test
    void apply_refusedByTripRules_returnsTheBusinessError_andLeavesTheSuggestionPending() {
        Suggestion s = pending(newVehicle, null, "PENDING_DECISION", now.plusHours(3));
        stored(s);
        when(trips.updateTripVehicle(any(), any(), any())).thenReturn(Mono.error(TripException.vehicleSlotConflict()));
        expectCode(service.apply(manager, s.id()), "TRP_013");
        verify(store, never()).decide(any(), any(), any(), any(), any());
        verify(transactionManager).rollback(any());
    }

    @Test
    void apply_onlyForPendingAndNotExpiredSuggestions() {
        Suggestion dismissed = pending(newVehicle, null, "DISMISSED", now.plusHours(3));
        stored(dismissed);
        expectCode(service.apply(manager, dismissed.id()), "SUG_403");
        Suggestion expired = pending(newVehicle, null, "EXPIRED", now.minusMinutes(1));
        stored(expired);
        expectCode(service.apply(manager, expired.id()), "SUG_404");
        Suggestion due = pending(newVehicle, null, "PENDING_DECISION", now.minusMinutes(1));
        stored(due);
        expectCode(service.apply(manager, due.id()), "SUG_404");
        verify(trips, never()).updateTripVehicle(any(), any(), any());
    }

    @Test
    void apply_outsideTheUsersFleets_isForbidden() {
        Suggestion s = pending(newVehicle, null, "PENDING_DECISION", now.plusHours(3));
        stored(s);
        UUID stranger = UUID.randomUUID();
        when(accessScope.assertFleetAccess(stranger, fleet)).thenReturn(Mono.error(FleetException.accessDenied()));
        expectCode(service.apply(stranger, s.id()), "SUG_402");
        verify(trips, never()).updateTripVehicle(any(), any(), any());
    }

    @Test
    void apply_unknownSuggestion_is404() {
        UUID id = UUID.randomUUID();
        when(store.lock(id)).thenReturn(Mono.empty());
        expectCode(service.apply(manager, id), "SUG_401");
    }

    @Test
    void dismiss_recordsTheNote() {
        Suggestion s = pending(newVehicle, null, "PENDING_DECISION", now.plusHours(3));
        stored(s);
        service.dismiss(manager, s.id(), "  Le chauffeur prévu connaît la route ").block();
        verify(store).decide(s.id(), "DISMISSED", manager, now, "Le chauffeur prévu connaît la route");
        verify(trips, never()).updateTripVehicle(any(), any(), any());
    }

    @Test
    void dismiss_noteTooLong_isRefused() {
        expectCode(service.dismiss(manager, UUID.randomUUID(), "x".repeat(501)), "SUG_406");
    }

    @Test
    void list_isLimitedToTheUsersFleets_afterExpiringDueSuggestions() {
        UUID otherFleet = UUID.randomUUID();
        when(store.fleets("PENDING_DECISION", null)).thenReturn(Flux.just(fleet, otherFleet));
        when(accessScope.assertFleetAccess(manager, otherFleet)).thenReturn(Mono.error(FleetException.accessDenied()));
        when(store.list(any(), any(), any(), any(Integer.class))).thenReturn(Flux.empty());
        service.list(manager, "pending_decision", null).collectList().block();
        verify(store).expireDue(null, now);
        verify(store).list(List.of(fleet), "PENDING_DECISION", null, ReassignmentSuggestionService.LIST_LIMIT);
    }

    @Test
    void list_unknownStatus_isRefused() {
        StepVerifier.create(service.list(manager, "LOST", null))
                .expectErrorSatisfies(e -> assertThat(((DomainException) e).getBusinessCode()).isEqualTo("SUG_405"))
                .verify();
    }

    @Test
    void correlationId_keepsOnlyPrintableValuesUpTo100Chars() {
        assertThat(ReassignmentSuggestionService.correlation("abc-1")).isEqualTo("abc-1");
        assertThat(ReassignmentSuggestionService.correlation("x".repeat(101))).isNull();
        assertThat(ReassignmentSuggestionService.correlation("a\nb")).isNull();
        assertThat(ReassignmentSuggestionService.correlation(null)).isNull();
    }

    @Test
    void clientView_exposesInstantsInUtc() {
        Suggestion s = pending(newVehicle, null, "PENDING_DECISION", LocalDateTime.of(2026, 12, 1, 8, 0));
        assertThat(ReassignmentSuggestionService.clientView(s).expiresAt()).isEqualTo(Instant.parse("2026-12-01T07:00:00Z"));
    }

    @Test
    void checksSurviveTheJsonRoundTrip() {
        List<Check> checks = List.of(Check.ok("MISSION_OPEN"), Check.failed("SAME_FLEET", "DRV_026"));
        String json = ReassignmentSuggestionStore.json(checks);
        assertThat(json).contains("\"rule\":\"SAME_FLEET\"", "\"passed\":false", "\"code\":\"DRV_026\"");
        assertThat(ReassignmentSuggestionStore.checks(json)).isEqualTo(checks);
    }
}
