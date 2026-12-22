package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.exception.TripRepeatException;
import com.yowyob.fleet.domain.model.Trip;
import com.yowyob.fleet.domain.model.TripBlueprint;
import com.yowyob.fleet.domain.model.TripRecurrence;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase.CreateTripCommand;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Dupliquer, répéter, séries et modèles de trajet. */
class TripRepeatServiceTest {

    static final ZoneId ZONE = ZoneId.of("Africa/Douala");
    /** « Maintenant » : 26/11/2026 10:00. */
    static final Clock CLOCK = Clock.fixed(LocalDateTime.of(2026, 11, 26, 10, 0).atZone(ZONE).toInstant(), ZONE);

    ManageTripUseCase trips = Reactive.mock(ManageTripUseCase.class);
    TripRepeatStore store = Reactive.mock(TripRepeatStore.class);
    AccessScopeService access = Reactive.mock(AccessScopeService.class);
    TripAvailabilityService availability = Reactive.mock(TripAvailabilityService.class);
    TripRepeatService service;

    UUID actor = UUID.randomUUID();
    Trip source = com.yowyob.fleet.domain.model.TripRepeatModelTest.completedTrip();

    @BeforeEach
    void setUp() {
        service = new TripRepeatService(trips, store, access, availability, CLOCK);
        when(trips.getTripById(source.getId(), actor)).thenReturn(Mono.just(source));
        when(access.resolveLocalUserId(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(access.assertTripFleetAccess(any(), any())).thenReturn(Mono.empty());
    }

    private Trip created(String code) {
        Trip t = com.yowyob.fleet.domain.model.TripRepeatModelTest.completedTrip();
        t.setId(UUID.randomUUID());
        t.setTripCode(code);
        return t;
    }

    @Test
    @DisplayName("Répéter : l'équipage du trajet d'origine est recopié ; un équipier refusé ne défait pas le trajet")
    void repeatCopiesCrew() {
        TripCrewService crew = Reactive.mock(TripCrewService.class);
        service.setCrew(crew);
        UUID coDriver = UUID.randomUUID();
        var co = new com.yowyob.fleet.domain.model.TripCrewMember(UUID.randomUUID(), source.getId(), "CO_DRIVER",
                coDriver, "Paul Co", null, actor, null, null, null, null);
        var ext = new com.yowyob.fleet.domain.model.TripCrewMember(UUID.randomUUID(), source.getId(), "ASSISTANT",
                null, "Aide Externe", "+237 600000000", actor, null, null, null, null);
        when(crew.activeMembers(source.getId())).thenReturn(Flux.just(co, ext));
        Trip first = created("TRJ-1");
        when(trips.createTrip(any())).thenReturn(Mono.just(first));
        when(crew.add(eq(first.getId()), eq(actor), any()))
                .thenReturn(Mono.empty())
                .thenReturn(Mono.error(new IllegalStateException("occupé")));

        var cmd = new TripRepeatService.RepeatCommand(List.of(LocalDate.of(2026, 12, 1)), null, null, null, null, null, true);
        StepVerifier.create(service.repeat(source.getId(), actor, cmd))
                .assertNext(report -> {
                    assertThat(report.created()).isEqualTo(1);
                    assertThat(report.occurrences().get(0).outcome()).isEqualTo("CREATED");
                    assertThat(report.occurrences().get(0).reason()).contains("Aide Externe").contains("occupé");
                })
                .verifyComplete();

        ArgumentCaptor<TripCrewService.AddCommand> added = ArgumentCaptor.forClass(TripCrewService.AddCommand.class);
        verify(crew, times(2)).add(eq(first.getId()), eq(actor), added.capture());
        assertThat(added.getAllValues().get(0).driverId()).isEqualTo(coDriver);
        assertThat(added.getAllValues().get(0).role()).isEqualTo("CO_DRIVER");
        assertThat(added.getAllValues().get(1).driverId()).isNull();
        assertThat(added.getAllValues().get(1).phone()).isEqualTo("+237 600000000");
    }

    @Test
    @DisplayName("Répéter : un seul récapitulatif au chauffeur et à chaque équipier, contexte silencieux pendant la création")
    void repeatSendsOneSummary() {
        TripNotifier notifier = Reactive.mock(TripNotifier.class);
        TripCrewService crew = Reactive.mock(TripCrewService.class);
        service.setNotifier(notifier);
        service.setCrew(crew);
        UUID coDriver = UUID.randomUUID();
        var co = new com.yowyob.fleet.domain.model.TripCrewMember(UUID.randomUUID(), source.getId(), "CO_DRIVER",
                coDriver, "Paul Co", null, actor, null, null, null, null);
        when(crew.activeMembers(source.getId())).thenReturn(Flux.just(co));
        java.util.List<Boolean> silentSeen = new java.util.ArrayList<>();
        Trip t1 = created("TRJ-1");
        Trip t2 = created("TRJ-2");
        when(trips.createTrip(any())).thenReturn(
                Mono.deferContextual(ctx -> {
                    silentSeen.add(ctx.getOrDefault(TripNotifier.SILENT_PER_TRIP, false));
                    return Mono.just(t1);
                }),
                Mono.just(t2));
        when(crew.add(any(), eq(actor), any())).thenAnswer(inv -> Mono.just(new com.yowyob.fleet.domain.model.TripCrewMember(
                UUID.randomUUID(), inv.getArgument(0), "CO_DRIVER", coDriver, "Paul Co", null, actor, null, null, null, null)));
        when(notifier.seriesAssigned(any(), any(), any(), anyList(), anyList(), any())).thenReturn(Mono.empty());

        var cmd = new TripRepeatService.RepeatCommand(List.of(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 2)),
                null, null, null, null, null, true);
        StepVerifier.create(service.repeat(source.getId(), actor, cmd))
                .assertNext(report -> assertThat(report.created()).isEqualTo(2))
                .verifyComplete();

        assertThat(silentSeen).containsExactly(true);
        verify(notifier).seriesAssigned(eq(source.getDriverId()), eq(actor), isNull(), argThat(l -> l.size() == 2),
                eq(List.of("TRJ-1", "TRJ-2")), eq(t1.getId()));
        verify(notifier).seriesAssigned(eq(coDriver), eq(actor), eq(TripCrewNotifier.roleLabel("CO_DRIVER")),
                argThat(l -> l.size() == 2), eq(List.of("TRJ-1", "TRJ-2")), eq(t1.getId()));
        verifyNoMoreInteractions(notifier);
    }

    @Test
    @DisplayName("Répéter : chaque date est créée séparément ; un refus n'empêche pas les autres")
    void repeatReportsEachDate() {
        when(trips.createTrip(any()))
                .thenReturn(Mono.just(created("TRJ-1")))
                .thenReturn(Mono.error(TripException.vehicleOccupied()))
                .thenReturn(Mono.just(created("TRJ-3")));

        var cmd = new TripRepeatService.RepeatCommand(
                List.of(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 2), LocalDate.of(2026, 12, 3)),
                null, null, null, null, null, true);

        StepVerifier.create(service.repeat(source.getId(), actor, cmd))
                .assertNext(report -> {
                    assertThat(report.requested()).isEqualTo(3);
                    assertThat(report.created()).isEqualTo(2);
                    assertThat(report.refused()).isEqualTo(1);
                    assertThat(report.seriesId()).isNotNull();
                    assertThat(report.occurrences().get(1).code()).isEqualTo("TRP_003");
                    assertThat(report.occurrences().get(1).reason()).isNotBlank();
                    assertThat(report.occurrences().get(2).tripCode()).isEqualTo("TRJ-3");
                })
                .verifyComplete();

        ArgumentCaptor<CreateTripCommand> captor = ArgumentCaptor.forClass(CreateTripCommand.class);
        verify(trips, times(3)).createTrip(captor.capture());
        assertThat(captor.getAllValues()).allSatisfy(c -> {
            assertThat(c.vehicleId()).isEqualTo(source.getVehicleId());
            assertThat(c.driverId()).isEqualTo(source.getDriverId());
            assertThat(c.departureKmIndex()).isNull();
            assertThat(c.startTime()).isEqualTo(LocalTime.of(8, 0));
        });
        verify(store, times(1)).insertSeries(any(), eq(source.getFleetId()), eq(source.getId()), anyMap(), eq(actor));
        verify(store, times(2)).attachToSeries(any(), any());
    }

    @Test
    @DisplayName("Répéter : une date passée est refusée dans le rapport, sans appel à la création")
    void pastDateRefused() {
        var cmd = new TripRepeatService.RepeatCommand(List.of(LocalDate.of(2026, 11, 26)), null, null, null, null,
                LocalTime.of(9, 0), true);
        StepVerifier.create(service.repeat(source.getId(), actor, cmd))
                .assertNext(report -> {
                    assertThat(report.created()).isZero();
                    assertThat(report.seriesId()).isNull();
                    assertThat(report.occurrences().get(0).code()).isEqualTo("REC_811");
                })
                .verifyComplete();
        verify(trips, never()).createTrip(any());
        verify(store, never()).insertSeries(any(), any(), any(), anyMap(), any());
    }

    @Test
    @DisplayName("Répéter sans garder véhicule et chauffeur : refusé (la création les exige)")
    void keepResourcesRequired() {
        var cmd = new TripRepeatService.RepeatCommand(null, TripRecurrence.Rule.DAILY, null,
                LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 3), null, false);
        StepVerifier.create(service.repeat(source.getId(), actor, cmd))
                .expectErrorSatisfies(e -> assertThat(((TripRepeatException) e).getBusinessCode()).isEqualTo("REC_808"))
                .verify();
    }

    @Test
    @DisplayName("Annuler la série : seulement les trajets encore planifiés et à venir, motif obligatoire")
    void cancelUpcomingOnly() {
        UUID series = UUID.randomUUID();
        UUID future = UUID.randomUUID();
        UUID pastScheduled = UUID.randomUUID();
        UUID departed = UUID.randomUUID();
        when(store.findSeries(series)).thenReturn(Mono.just(new TripRepeatStore.SeriesInfo(series, source.getFleetId(),
                source.getId(), LocalDateTime.now())));
        when(store.seriesTrips(series)).thenReturn(Flux.just(
                new TripRepeatStore.SeriesTrip(pastScheduled, "A", "SCHEDULED", LocalDate.of(2026, 11, 26), LocalTime.of(8, 0)),
                new TripRepeatStore.SeriesTrip(departed, "B", "DEPARTED", LocalDate.of(2026, 11, 27), LocalTime.of(8, 0)),
                new TripRepeatStore.SeriesTrip(future, "C", "SCHEDULED", LocalDate.of(2026, 11, 28), LocalTime.of(8, 0))));
        when(trips.cancelTrip(eq(future), eq("Client fermé"), eq(actor))).thenReturn(Mono.just(source));

        StepVerifier.create(service.cancelUpcoming(series, actor, "  Client fermé "))
                .assertNext(r -> {
                    assertThat(r.cancelled()).isEqualTo(1);
                    assertThat(r.trips()).singleElement().extracting(TripRepeatService.CancelOutcome::tripId).isEqualTo(future);
                })
                .verifyComplete();
        verify(trips, times(1)).cancelTrip(any(), any(), any());

        StepVerifier.create(service.cancelUpcoming(series, actor, " "))
                .expectErrorSatisfies(e -> assertThat(((TripRepeatException) e).getBusinessCode()).isEqualTo("REC_809"))
                .verify();
    }

    @Test
    @DisplayName("Trame : véhicule indisponible sur le nouveau créneau signalé avec un motif")
    void templateFlagsUnavailableVehicle() {
        var driverOpt = new TripAvailabilityService.DriverOption(source.getDriverId(), "A", "B", null,
                source.getFleetId(), null, null);
        when(availability.find(eq(actor), any())).thenReturn(Mono.just(
                new TripAvailabilityService.Availability(List.of(), List.of(driverOpt), 1, 0)));

        StepVerifier.create(service.tripTemplate(source.getId(), actor, LocalDate.of(2026, 12, 1), null))
                .assertNext(v -> {
                    assertThat(v.content().stops()).hasSize(2);
                    assertThat(v.resourceCheck().vehicleAvailable()).isFalse();
                    assertThat(v.resourceCheck().vehicleIssue()).isNotBlank();
                    assertThat(v.resourceCheck().driverAvailable()).isTrue();
                    assertThat(v.resourceCheck().scheduledReturn()).isEqualTo(LocalDateTime.of(2026, 12, 1, 14, 30));
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("Modèles : l'admin qui ne gère pas la flotte lit mais ne crée pas")
    void adminCannotWriteTemplates() {
        when(store.managesFleet(actor, source.getFleetId())).thenReturn(Mono.just(false));
        StepVerifier.create(service.createFromTrip(actor, source.getId(), "Tournée du lundi"))
                .expectErrorSatisfies(e -> assertThat(((TripRepeatException) e).getBusinessCode()).isEqualTo("REC_804"))
                .verify();
        verify(store, never()).insertTemplate(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Modèles : nom obligatoire et unique dans la flotte")
    void templateNameRules() {
        when(store.managesFleet(actor, source.getFleetId())).thenReturn(Mono.just(true));
        when(store.countActive(source.getFleetId())).thenReturn(Mono.just(3L));
        when(store.nameTaken(source.getFleetId(), "Tournée du lundi", null)).thenReturn(Mono.just(true));

        StepVerifier.create(service.createFromTrip(actor, source.getId(), "   "))
                .expectErrorSatisfies(e -> assertThat(((TripRepeatException) e).getBusinessCode()).isEqualTo("REC_802"))
                .verify();
        StepVerifier.create(service.createFromTrip(actor, source.getId(), "Tournée   du lundi"))
                .expectErrorSatisfies(e -> assertThat(((TripRepeatException) e).getBusinessCode()).isEqualTo("REC_803"))
                .verify();
    }

    @Test
    @DisplayName("Modèles : création depuis un trajet, trame enregistrée")
    void createTemplateFromTrip() {
        when(store.managesFleet(actor, source.getFleetId())).thenReturn(Mono.just(true));
        when(store.countActive(source.getFleetId())).thenReturn(Mono.just(0L));
        when(store.nameTaken(any(), any(), any())).thenReturn(Mono.just(false));
        when(store.insertTemplate(any(), any(), any(), any(), any(), any())).thenReturn(Mono.empty());
        when(store.findTemplate(any())).thenAnswer(i -> Mono.just(new TripRepeatStore.Template(i.getArgument(0),
                source.getFleetId(), "Tournée du lundi", TripBlueprint.fromTrip(source), source.getId(), actor,
                LocalDateTime.now(), LocalDateTime.now(), "Flotte")));

        StepVerifier.create(service.createFromTrip(actor, source.getId(), "Tournée du lundi"))
                .assertNext(v -> {
                    assertThat(v.canEdit()).isTrue();
                    assertThat(v.content().stops()).hasSize(2);
                })
                .verifyComplete();
        ArgumentCaptor<TripBlueprint> bp = ArgumentCaptor.forClass(TripBlueprint.class);
        verify(store).insertTemplate(any(), eq(source.getFleetId()), eq("Tournée du lundi"), bp.capture(),
                eq(source.getId()), eq(actor));
        assertThat(bp.getValue().durationMinutes()).isEqualTo(390);
    }

    @Test
    @DisplayName("Trame JSON : relue à l'identique, champs inconnus tolérés et extensions conservées")
    void blueprintJsonRoundTrip() {
        TripBlueprint bp = TripBlueprint.fromTrip(source);
        TripBlueprint withCrew = new TripBlueprint(bp.version(), bp.departureLocation(), bp.departureLat(),
                bp.departureLng(), bp.missionObject(), bp.startTime(), bp.durationMinutes(), bp.vehicleId(),
                bp.driverId(), bp.stops(), bp.details(), Map.of("crew", List.of(Map.of("role", "ASSISTANT"))));
        String json = TripRepeatStore.json(withCrew);
        TripBlueprint back = TripRepeatStore.blueprint(json.replaceFirst("\\{", "{\"futureField\":1,"));
        assertThat(back).isEqualTo(withCrew);
        assertThat(back.extensions()).containsKey("crew");
    }
}
