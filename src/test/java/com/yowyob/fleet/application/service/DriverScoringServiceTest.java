package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.ScoringException;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.DriverScore;
import com.yowyob.fleet.domain.model.Fleet;
import com.yowyob.fleet.domain.ports.in.ComputeDriverScoreUseCase.FleetScoreSummaryDto;
import com.yowyob.fleet.domain.ports.out.*;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.AssignmentEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.DocumentEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.AssignmentR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DocumentR2dbcRepository;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DriverScoringServiceTest {

    private final DriverScorePersistencePort scorePort = Reactive.mock(DriverScorePersistencePort.class);
    private final DriverPersistencePort driverPort = Reactive.mock(DriverPersistencePort.class);
    private final FleetRepositoryPort fleetPort = Reactive.mock(FleetRepositoryPort.class);
    private final IncidentPersistencePort incidentPort = Reactive.mock(IncidentPersistencePort.class);
    private final MaintenancePersistencePort maintenancePort = Reactive.mock(MaintenancePersistencePort.class);
    private final AssignmentR2dbcRepository assignmentRepo = Reactive.mock(AssignmentR2dbcRepository.class);
    private final DocumentR2dbcRepository documentRepo = Reactive.mock(DocumentR2dbcRepository.class);

    private final DriverScoringService service = new DriverScoringService(scorePort, driverPort, fleetPort,
            incidentPort, maintenancePort, assignmentRepo, documentRepo);

    private final UUID driverId = UUID.randomUUID();
    private final UUID fleetId = UUID.randomUUID();
    private final UUID managerId = UUID.randomUUID();
    private final LocalDate monthStart = LocalDate.of(2026, 10, 1);

    @BeforeEach
    void setUp() {
        when(scorePort.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(fleetPort.findById(fleetId)).thenReturn(Mono.just(new Fleet(fleetId, managerId, "North", null, null, null, 0, null)));
    }

    private Driver driver(UUID fleet) {
        Driver d = mock(Driver.class);
        when(d.userId()).thenReturn(driverId);
        when(d.fleetId()).thenReturn(fleet);
        return d;
    }

    private static AssignmentEntity assignment(LocalDateTime start, String status) {
        AssignmentEntity a = mock(AssignmentEntity.class);
        when(a.getStartDatetime()).thenReturn(start);
        when(a.getStatus()).thenReturn(status);
        return a;
    }

    private static DocumentEntity document(boolean current, String status) {
        DocumentEntity d = mock(DocumentEntity.class);
        when(d.isCurrent()).thenReturn(current);
        when(d.effectiveStatus(any())).thenReturn(status);
        return d;
    }

    private static DriverScore score(String finalScore, DriverScore.ScoreBadge badge) {
        DriverScore s = mock(DriverScore.class);
        when(s.getFinalScore()).thenReturn(new BigDecimal(finalScore));
        when(s.getBadge()).thenReturn(badge);
        return s;
    }

    @Test
    @DisplayName("A monthly score counts only the period's shifts and the share of valid current documents")
    void calculateScore_usesPeriodShiftsAndDocumentCompliance() {
        Driver d = driver(fleetId);
        when(driverPort.findById(driverId)).thenReturn(Mono.just(d));
        when(incidentPort.countDriverResponsible(driverId)).thenReturn(Mono.just(1L));
        when(maintenancePort.countByDriverId(driverId)).thenReturn(Mono.just(2L));
        var shifts = java.util.List.of(
                assignment(LocalDateTime.of(2026, 10, 3, 8, 0), "COMPLETED"),
                assignment(LocalDateTime.of(2026, 10, 31, 22, 0), "COMPLETED"),
                assignment(LocalDateTime.of(2026, 10, 15, 8, 0), "NO_SHOW"),
                assignment(LocalDateTime.of(2026, 10, 20, 8, 0), "CANCELLED"),
                assignment(LocalDateTime.of(2026, 11, 1, 0, 0), "COMPLETED"),   // next month: ignored
                assignment(LocalDateTime.of(2026, 9, 30, 23, 0), "NO_SHOW"),    // previous month: ignored
                assignment(null, "COMPLETED"));
        when(assignmentRepo.findByDriverId(driverId)).thenReturn(Flux.fromIterable(shifts));
        var docs = java.util.List.of(
                document(true, "VALID"), document(true, "VALID"), document(true, "EXPIRED"),
                document(false, "EXPIRED"));                                     // superseded: ignored
        when(documentRepo.findActive("DRIVER", driverId)).thenReturn(Flux.fromIterable(docs));

        StepVerifier.create(service.calculateScore(driverId, DriverScore.PeriodType.MONTHLY, monthStart))
                .assertNext(s -> {
                    assertEquals(driverId, s.getDriverId());
                    assertEquals(fleetId, s.getFleetId());
                    assertEquals(managerId, s.getManagerId());
                    assertEquals(LocalDate.of(2026, 10, 31), s.getPeriodEnd());
                    assertEquals(2, s.getCompletedAssignments());
                    assertEquals(1, s.getNoShowAssignments());
                    assertEquals(3, s.getTotalTrips());
                    assertEquals(1, s.getIncidentCount());
                    assertEquals(0, new BigDecimal("66.7").compareTo(s.getDocComplianceRate()));
                    assertEquals(DriverScore.resolveBadge(s.getFinalScore()), s.getBadge());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("A weekly score of a driver with no documents and no activity is fully compliant")
    void calculateScore_weeklyWithoutDataDefaultsToCompliant() {
        Driver d = driver(fleetId);
        when(driverPort.findById(driverId)).thenReturn(Mono.just(d));
        LocalDate monday = LocalDate.of(2026, 11, 2);
        StepVerifier.create(service.calculateScore(driverId, DriverScore.PeriodType.WEEKLY, monday))
                .assertNext(s -> {
                    assertEquals(monday.plusDays(6), s.getPeriodEnd());
                    assertEquals(0, s.getTotalTrips());
                    assertEquals(0, BigDecimal.valueOf(100).compareTo(s.getDocComplianceRate()));
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("Unknown driver, driver without fleet and missing fleet are refused")
    void calculateScore_refusals() {
        StepVerifier.create(service.calculateScore(driverId, DriverScore.PeriodType.MONTHLY, monthStart))
                .expectError(ScoringException.class).verify();

        Driver noFleet = driver(null);
        when(driverPort.findById(driverId)).thenReturn(Mono.just(noFleet));
        StepVerifier.create(service.calculateScore(driverId, DriverScore.PeriodType.MONTHLY, monthStart))
                .expectError(ScoringException.class).verify();

        Driver orphan = driver(UUID.randomUUID());
        when(driverPort.findById(driverId)).thenReturn(Mono.just(orphan));
        StepVerifier.create(service.calculateScore(driverId, DriverScore.PeriodType.MONTHLY, monthStart))
                .expectError(ScoringException.class).verify();
        verify(scorePort, never()).save(any());
    }

    @Test
    @DisplayName("Fleet scoring skips drivers whose computation fails")
    void calculateFleetScores_skipsFailures() {
        Driver ok = driver(fleetId);
        Driver broken = mock(Driver.class);
        UUID brokenId = UUID.randomUUID();
        when(broken.userId()).thenReturn(brokenId);
        when(driverPort.findAllByFleetId(fleetId)).thenReturn(Flux.just(ok, broken));
        when(driverPort.findById(driverId)).thenReturn(Mono.just(ok));
        when(driverPort.findById(brokenId)).thenReturn(Mono.empty());
        StepVerifier.create(service.calculateFleetScores(fleetId, DriverScore.PeriodType.MONTHLY, monthStart))
                .expectNextCount(1).verifyComplete();
    }

    @Test
    @DisplayName("The latest score is read when stored, otherwise computed for the current period")
    void getLatestScore_readsOrComputes() {
        DriverScore stored = score("80", DriverScore.ScoreBadge.GOOD);
        when(scorePort.findLatest(driverId, DriverScore.PeriodType.WEEKLY)).thenReturn(Mono.just(stored));
        StepVerifier.create(service.getLatestScore(driverId, DriverScore.PeriodType.WEEKLY)).expectNext(stored).verifyComplete();

        Driver d = driver(fleetId);
        when(driverPort.findById(driverId)).thenReturn(Mono.just(d));
        StepVerifier.create(service.getLatestScore(driverId, DriverScore.PeriodType.MONTHLY))
                .assertNext(s -> assertEquals(LocalDate.now().withDayOfMonth(1), s.getPeriodStart()))
                .verifyComplete();
    }

    @Test
    @DisplayName("Reads delegate to the store with the current period; top/bottom limits are bounded")
    void reads() {
        DriverScore s = score("70", DriverScore.ScoreBadge.SATISFACTORY);
        UUID scoreId = UUID.randomUUID();
        when(scorePort.findById(scoreId)).thenReturn(Mono.just(s));
        StepVerifier.create(service.getScoreById(scoreId)).expectNext(s).verifyComplete();
        StepVerifier.create(service.getScoreById(UUID.randomUUID())).expectError(ScoringException.class).verify();

        LocalDate from = LocalDate.of(2026, 1, 1);
        LocalDate to = LocalDate.of(2026, 6, 30);
        when(scorePort.findHistory(driverId, DriverScore.PeriodType.MONTHLY, from, to)).thenReturn(Flux.just(s));
        StepVerifier.create(service.getScoreHistory(driverId, DriverScore.PeriodType.MONTHLY, from, to)).expectNext(s).verifyComplete();

        LocalDate monday = LocalDate.now().with(DayOfWeek.MONDAY);
        when(scorePort.findByFleetAndPeriod(fleetId, DriverScore.PeriodType.WEEKLY, monday)).thenReturn(Flux.just(s));
        StepVerifier.create(service.getFleetScores(fleetId, DriverScore.PeriodType.WEEKLY)).expectNext(s).verifyComplete();

        when(scorePort.findTopByFleet(eq(fleetId), any(), any(), eq(5))).thenReturn(Flux.just(s));
        when(scorePort.findBottomByFleet(eq(fleetId), any(), any(), eq(5))).thenReturn(Flux.just(s));
        StepVerifier.create(service.getTopDrivers(fleetId, DriverScore.PeriodType.MONTHLY, 5)).expectNext(s).verifyComplete();
        StepVerifier.create(service.getBottomDrivers(fleetId, DriverScore.PeriodType.MONTHLY, 5)).expectNext(s).verifyComplete();
        for (int bad : new int[]{0, 101}) {
            StepVerifier.create(service.getTopDrivers(fleetId, DriverScore.PeriodType.MONTHLY, bad)).expectError(ScoringException.class).verify();
            StepVerifier.create(service.getBottomDrivers(fleetId, DriverScore.PeriodType.MONTHLY, bad)).expectError(ScoringException.class).verify();
        }
    }

    @Test
    @DisplayName("The fleet summary gives average, extremes and the badge distribution")
    void fleetSummary() {
        LocalDate first = LocalDate.now().withDayOfMonth(1);
        var scores = java.util.List.of(
                score("95", DriverScore.ScoreBadge.EXCELLENCE),
                score("80", DriverScore.ScoreBadge.GOOD),
                score("62", DriverScore.ScoreBadge.SATISFACTORY),
                score("35", DriverScore.ScoreBadge.INSUFFICIENT));
        when(scorePort.findByFleetAndPeriod(fleetId, DriverScore.PeriodType.MONTHLY, first)).thenReturn(Flux.fromIterable(scores));
        StepVerifier.create(service.getFleetScoreSummary(fleetId, DriverScore.PeriodType.MONTHLY))
                .assertNext(sum -> {
                    assertEquals(4, sum.totalDrivers());
                    assertEquals(0, new BigDecimal("68.0").compareTo(sum.avgScore()));
                    assertEquals(0, new BigDecimal("35").compareTo(sum.minScore()));
                    assertEquals(0, new BigDecimal("95").compareTo(sum.maxScore()));
                    assertEquals(1, sum.excellenceCount());
                    assertEquals(1, sum.goodCount());
                    assertEquals(1, sum.satisfactoryCount());
                    assertEquals(0, sum.warningCount());
                    assertEquals(1, sum.insufficientCount());
                })
                .verifyComplete();

        StepVerifier.create(service.getFleetScoreSummary(UUID.randomUUID(), DriverScore.PeriodType.WEEKLY))
                .assertNext(sum -> assertEquals(new FleetScoreSummaryDto(sum.fleetId(), DriverScore.PeriodType.WEEKLY, 0,
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0L, 0L, 0L, 0L, 0L), sum))
                .verifyComplete();
    }
}
