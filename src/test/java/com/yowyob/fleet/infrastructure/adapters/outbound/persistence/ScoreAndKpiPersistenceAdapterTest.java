package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.model.DriverScore;
import com.yowyob.fleet.domain.model.KpiSnapshot;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.DriverScoreEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.KpiSnapshotEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DriverScoreR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.KpiSnapshotR2dbcRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ScoreAndKpiPersistenceAdapterTest {

    private final UUID driver = UUID.randomUUID();
    private final UUID fleet = UUID.randomUUID();
    private final LocalDate start = LocalDate.of(2026, 10, 1);

    // ── Driver scores ─────────────────────────────────────────────────────

    private final DriverScoreR2dbcRepository scores = mock(DriverScoreR2dbcRepository.class);
    private final DriverScorePersistenceAdapter scoreAdapter = new DriverScorePersistenceAdapter(scores);

    private DriverScoreEntity scoreEntity(String period, String badge, String finalScore) {
        DriverScoreEntity e = new DriverScoreEntity();
        e.setId(UUID.randomUUID());
        e.setDriverId(driver);
        e.setFleetId(fleet);
        e.setManagerId(UUID.randomUUID());
        e.setPeriodType(period);
        e.setPeriodStart(start);
        e.setBadge(badge);
        e.setFinalScore(new BigDecimal(finalScore));
        e.setTotalTrips(12);
        return e;
    }

    @Test
    void saveScore_roundTripsAndMarksNew() {
        when(scores.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        DriverScore s = new DriverScore(null, driver, fleet, UUID.randomUUID(), DriverScore.PeriodType.WEEKLY, start,
                start.plusDays(6), 1, 10, BigDecimal.TEN, BigDecimal.TEN, new BigDecimal("100"), 0, 5, 0,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("92"),
                DriverScore.ScoreBadge.EXCELLENCE, null);
        StepVerifier.create(scoreAdapter.save(s))
                .assertNext(out -> {
                    assertNotNull(out.getId());
                    assertEquals(DriverScore.PeriodType.WEEKLY, out.getPeriodType());
                    assertEquals(DriverScore.ScoreBadge.EXCELLENCE, out.getBadge());
                    assertEquals(10, out.getTotalTrips());
                })
                .verifyComplete();
        ArgumentCaptor<DriverScoreEntity> c = ArgumentCaptor.forClass(DriverScoreEntity.class);
        verify(scores).save(c.capture());
        assertTrue(c.getValue().isNew());
        assertEquals("EXCELLENCE", c.getValue().getBadge());
    }

    @Test
    void unknownPeriodOrBadge_fallBackToMonthlyAndScoreBasedBadge() {
        UUID id = UUID.randomUUID();
        when(scores.findById(id)).thenReturn(Mono.just(scoreEntity("DAILY", "LEGEND", "95")));
        StepVerifier.create(scoreAdapter.findById(id))
                .assertNext(s -> {
                    assertEquals(DriverScore.PeriodType.MONTHLY, s.getPeriodType());
                    assertEquals(DriverScore.resolveBadge(new BigDecimal("95")), s.getBadge());
                })
                .verifyComplete();
    }

    @Test
    void scoreQueries_passEnumNames() {
        DriverScoreEntity e = scoreEntity("MONTHLY", "GOOD", "80");
        UUID id = e.getId();
        when(scores.findLatestByDriverAndPeriodType(driver, "MONTHLY")).thenReturn(Mono.just(e));
        when(scores.findByDriverAndPeriod(driver, "MONTHLY", start)).thenReturn(Mono.just(e));
        when(scores.findHistory(driver, "MONTHLY", start, start)).thenReturn(Flux.just(e));
        when(scores.findByFleetAndPeriod(fleet, "MONTHLY", start)).thenReturn(Flux.just(e));
        when(scores.findTopByFleet(fleet, "MONTHLY", start, 3)).thenReturn(Flux.just(e));
        when(scores.findBottomByFleet(fleet, "MONTHLY", start, 3)).thenReturn(Flux.just(e));
        when(scores.existsById(id)).thenReturn(Mono.just(true));
        when(scores.deleteById(id)).thenReturn(Mono.empty());
        DriverScore.PeriodType m = DriverScore.PeriodType.MONTHLY;
        StepVerifier.create(scoreAdapter.findLatest(driver, m)).assertNext(s -> assertEquals(DriverScore.ScoreBadge.GOOD, s.getBadge())).verifyComplete();
        StepVerifier.create(scoreAdapter.findByDriverAndPeriod(driver, m, start)).expectNextCount(1).verifyComplete();
        StepVerifier.create(scoreAdapter.findHistory(driver, m, start, start)).expectNextCount(1).verifyComplete();
        StepVerifier.create(scoreAdapter.findByFleetAndPeriod(fleet, m, start)).expectNextCount(1).verifyComplete();
        StepVerifier.create(scoreAdapter.findTopByFleet(fleet, m, start, 3)).expectNextCount(1).verifyComplete();
        StepVerifier.create(scoreAdapter.findBottomByFleet(fleet, m, start, 3)).expectNextCount(1).verifyComplete();
        StepVerifier.create(scoreAdapter.existsById(id)).expectNext(true).verifyComplete();
        StepVerifier.create(scoreAdapter.deleteById(id)).verifyComplete();
    }

    // ── KPI snapshots ─────────────────────────────────────────────────────

    private final KpiSnapshotR2dbcRepository kpis = mock(KpiSnapshotR2dbcRepository.class);
    private final KpiPersistenceAdapter kpiAdapter = new KpiPersistenceAdapter(kpis);

    private KpiSnapshotEntity kpiEntity(String type) {
        KpiSnapshotEntity e = new KpiSnapshotEntity();
        e.setId(UUID.randomUUID());
        e.setFleetId(fleet);
        e.setEntityType(type);
        e.setEntityId(UUID.randomUUID());
        e.setPeriodType("MONTHLY");
        e.setPeriodStart(start);
        e.setTotalKm(new BigDecimal("1500"));
        e.setFuelPer100km(new BigDecimal("9.1"));
        return e;
    }

    @Test
    void saveSnapshot_defaultsCalculationTime() {
        when(kpis.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        KpiSnapshot s = new KpiSnapshot(null, fleet, KpiSnapshot.EntityType.FLEET, fleet, KpiSnapshot.PeriodType.MONTHLY,
                start, start.plusMonths(1), new BigDecimal("1500"), 10, null, null, null, null, null, null, null,
                new BigDecimal("9.1"), 0, null, null, null, null);
        StepVerifier.create(kpiAdapter.save(s))
                .assertNext(out -> {
                    assertNotNull(out.id());
                    assertNotNull(out.calculatedAt());
                    assertEquals(new BigDecimal("9.1"), out.fuelPer100Km());
                })
                .verifyComplete();
    }

    @Test
    void topQueries_useScoreForDriversAndKmOtherwise() {
        when(kpis.findTopByScore(fleet, "DRIVER", "MONTHLY", start, 5)).thenReturn(Flux.just(kpiEntity("DRIVER")));
        when(kpis.findTopByKm(fleet, "VEHICLE", "MONTHLY", start, 5)).thenReturn(Flux.just(kpiEntity("VEHICLE")));
        KpiSnapshot.PeriodType m = KpiSnapshot.PeriodType.MONTHLY;
        StepVerifier.create(kpiAdapter.findTopByFleet(fleet, KpiSnapshot.EntityType.DRIVER, m, start, 5))
                .assertNext(s -> assertEquals(KpiSnapshot.EntityType.DRIVER, s.entityType())).verifyComplete();
        StepVerifier.create(kpiAdapter.findTopByFleet(fleet, KpiSnapshot.EntityType.VEHICLE, m, start, 5))
                .assertNext(s -> assertEquals(new BigDecimal("1500"), s.totalKm())).verifyComplete();
        verify(kpis, never()).findTopByKm(fleet, "DRIVER", "MONTHLY", start, 5);
    }

    @Test
    void snapshotLookups_delegate() {
        UUID entity = UUID.randomUUID();
        KpiSnapshotEntity e = kpiEntity("FLEET");
        when(kpis.findLatest(entity, "FLEET", "MONTHLY")).thenReturn(Mono.just(e));
        when(kpis.findHistory(entity, "FLEET", "MONTHLY", start, start)).thenReturn(Flux.just(e, e));
        when(kpis.findByEntityAndPeriod(entity, "FLEET", "MONTHLY", start)).thenReturn(Mono.just(e));
        when(kpis.findAllByFleetAndPeriod(fleet, "VEHICLE", "MONTHLY", start)).thenReturn(Flux.just(kpiEntity("VEHICLE")));
        when(kpis.findAllByFleetAndPeriod(fleet, "DRIVER", "MONTHLY", start)).thenReturn(Flux.just(kpiEntity("DRIVER")));
        KpiSnapshot.PeriodType m = KpiSnapshot.PeriodType.MONTHLY;
        KpiSnapshot.EntityType f = KpiSnapshot.EntityType.FLEET;
        StepVerifier.create(kpiAdapter.findLatest(entity, f, m)).expectNextCount(1).verifyComplete();
        StepVerifier.create(kpiAdapter.findHistory(entity, f, m, start, start)).expectNextCount(2).verifyComplete();
        StepVerifier.create(kpiAdapter.findByEntityAndPeriod(entity, f, m, start)).expectNextCount(1).verifyComplete();
        StepVerifier.create(kpiAdapter.findAllVehiclesByFleet(fleet, m, start))
                .assertNext(s -> assertEquals(KpiSnapshot.EntityType.VEHICLE, s.entityType())).verifyComplete();
        StepVerifier.create(kpiAdapter.findAllDriversByFleet(fleet, m, start)).expectNextCount(1).verifyComplete();
    }
}
