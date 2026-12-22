package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.DriverScore;
import com.yowyob.fleet.domain.model.KpiSnapshot;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.domain.ports.out.DriverScorePersistencePort;
import com.yowyob.fleet.domain.ports.out.KpiPersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.*;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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

class KpiServiceTest {

    private final KpiPersistencePort kpiPort = Reactive.mock(KpiPersistencePort.class);
    private final DriverPersistencePort driverPort = Reactive.mock(DriverPersistencePort.class);
    private final DriverScorePersistencePort scorePort = Reactive.mock(DriverScorePersistencePort.class);
    private final TripR2dbcRepository tripRepo = Reactive.mock(TripR2dbcRepository.class);
    private final VehicleLocalR2dbcRepository vehicleRepo = Reactive.mock(VehicleLocalR2dbcRepository.class);
    private final FuelRechargeR2dbcRepository fuelRepo = Reactive.mock(FuelRechargeR2dbcRepository.class);
    private final IncidentR2dbcRepository incidentRepo = Reactive.mock(IncidentR2dbcRepository.class);
    private final MaintenanceR2dbcRepository maintenanceRepo = Reactive.mock(MaintenanceR2dbcRepository.class);

    private final KpiService service = new KpiService(kpiPort, driverPort, scorePort, tripRepo, vehicleRepo,
            fuelRepo, incidentRepo, maintenanceRepo);

    private final UUID fleetId = UUID.randomUUID();
    private final UUID vehicleId = UUID.randomUUID();
    private final UUID driverId = UUID.randomUUID();
    private final LocalDate october = LocalDate.of(2026, 10, 1);

    @BeforeEach
    void setUp() {
        when(kpiPort.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
    }

    private static BigDecimal bd(String v) {
        return new BigDecimal(v);
    }

    private static void assertNum(String expected, BigDecimal actual) {
        assertNotNull(actual);
        assertEquals(0, bd(expected).compareTo(actual), () -> "expected " + expected + " but was " + actual);
    }

    private static KpiSnapshot snapshot(String km, String costPerKm, String fuel, String incidentRate, String availability) {
        return new KpiSnapshot(null, null, KpiSnapshot.EntityType.FLEET, null, KpiSnapshot.PeriodType.MONTHLY,
                null, null, bd(km), 1, null, bd(availability), bd(fuel), null, null, null, bd(costPerKm), null,
                0, bd(incidentRate), null, null, LocalDateTime.now());
    }

    @Test
    @DisplayName("Fleet KPIs add fuel, maintenance and incident costs and derive per-km rates and availability")
    void recalculateFleetKpi() {
        when(tripRepo.sumDistanceByFleetAndPeriod(fleetId, october, LocalDate.of(2026, 10, 31))).thenReturn(Mono.just(bd("2000")));
        when(tripRepo.countTripsByFleetAndPeriod(any(), any(), any())).thenReturn(Mono.just(12L));
        when(fuelRepo.sumCostByFleetAndPeriod(any(), any(), any())).thenReturn(Mono.just(bd("300000")));
        when(fuelRepo.sumQuantityByFleetAndPeriod(any(), any(), any())).thenReturn(Mono.just(bd("200")));
        when(maintenanceRepo.sumCostByFleetAndPeriod(any(), any(), any())).thenReturn(Mono.just(bd("150000")));
        when(incidentRepo.sumCostByFleetAndPeriod(any(), any(), any())).thenReturn(Mono.just(bd("50000")));
        when(incidentRepo.countByFleetAndPeriod(any(), any(), any())).thenReturn(Mono.just(4L));
        when(vehicleRepo.countByFleetId(fleetId)).thenReturn(Mono.just(8L));
        when(vehicleRepo.countByFleetIdAndStatus(fleetId, "AVAILABLE")).thenReturn(Mono.just(6L));

        StepVerifier.create(service.recalculateFleetKpi(fleetId, KpiSnapshot.PeriodType.MONTHLY, october))
                .assertNext(k -> {
                    assertEquals(KpiSnapshot.EntityType.FLEET, k.entityType());
                    assertEquals(LocalDate.of(2026, 10, 31), k.periodEnd());
                    assertEquals(12, k.totalTrips());
                    assertNum("250", k.costPerKm());            // 500,000 FCFA / 2,000 km
                    assertNum("2", k.incidentRate());           // 4 incidents per 1,000 km x 2
                    assertNum("75", k.availabilityRate());      // 6 of 8 vehicles available
                    assertEquals(4, k.totalIncidents());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("An empty fleet counts as fully available and a period without km has no cost per km")
    void recalculateFleetKpi_emptyFleet() {
        when(tripRepo.sumDistanceByFleetAndPeriod(any(), any(), any())).thenReturn(Mono.just(BigDecimal.ZERO));
        when(tripRepo.countTripsByFleetAndPeriod(any(), any(), any())).thenReturn(Mono.just(0L));
        when(fuelRepo.sumCostByFleetAndPeriod(any(), any(), any())).thenReturn(Mono.just(BigDecimal.ZERO));
        when(fuelRepo.sumQuantityByFleetAndPeriod(any(), any(), any())).thenReturn(Mono.just(BigDecimal.ZERO));
        when(maintenanceRepo.sumCostByFleetAndPeriod(any(), any(), any())).thenReturn(Mono.just(BigDecimal.ZERO));
        when(incidentRepo.sumCostByFleetAndPeriod(any(), any(), any())).thenReturn(Mono.just(BigDecimal.ZERO));
        when(incidentRepo.countByFleetAndPeriod(any(), any(), any())).thenReturn(Mono.just(0L));
        when(vehicleRepo.countByFleetId(fleetId)).thenReturn(Mono.just(0L));
        when(vehicleRepo.countByFleetIdAndStatus(fleetId, "AVAILABLE")).thenReturn(Mono.just(0L));

        LocalDate day = LocalDate.of(2026, 11, 3);
        StepVerifier.create(service.recalculateFleetKpi(fleetId, KpiSnapshot.PeriodType.DAILY, day))
                .assertNext(k -> {
                    assertEquals(day, k.periodEnd());
                    assertNull(k.costPerKm());
                    assertNum("0", k.incidentRate());
                    assertNum("100", k.availabilityRate());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("Vehicle KPIs are computed for its fleet; an unknown vehicle is refused")
    void recalculateVehicleKpi() {
        VehicleLocalEntity v = mock(VehicleLocalEntity.class);
        when(v.getFleetId()).thenReturn(fleetId);
        when(vehicleRepo.findById(vehicleId)).thenReturn(Mono.just(v));
        when(tripRepo.sumDistanceByVehicleAndPeriod(any(), any(), any())).thenReturn(Mono.just(bd("500")));
        when(tripRepo.countTripsByVehicleAndPeriod(any(), any(), any())).thenReturn(Mono.just(3L));
        when(fuelRepo.sumCostByVehicleAndPeriod(any(), any(), any())).thenReturn(Mono.just(bd("40000")));
        when(fuelRepo.sumQuantityByVehicleAndPeriod(any(), any(), any())).thenReturn(Mono.just(bd("50")));
        when(maintenanceRepo.sumCostByVehicleAndPeriod(any(), any(), any())).thenReturn(Mono.just(bd("10000")));
        when(incidentRepo.sumCostByVehicleAndPeriod(any(), any(), any())).thenReturn(Mono.just(BigDecimal.ZERO));
        when(incidentRepo.countByVehicleAndPeriod(any(), any(), any())).thenReturn(Mono.just(1L));

        LocalDate year = LocalDate.of(2026, 1, 1);
        StepVerifier.create(service.recalculateVehicleKpi(vehicleId, KpiSnapshot.PeriodType.YEARLY, year))
                .assertNext(k -> {
                    assertEquals(fleetId, k.fleetId());
                    assertEquals(vehicleId, k.entityId());
                    assertEquals(LocalDate.of(2026, 12, 31), k.periodEnd());
                    assertNum("100", k.costPerKm());            // 50,000 FCFA / 500 km
                })
                .verifyComplete();

        StepVerifier.create(service.recalculateVehicleKpi(UUID.randomUUID(), KpiSnapshot.PeriodType.YEARLY, year))
                .expectError(IllegalArgumentException.class).verify();
    }

    @Test
    @DisplayName("Driver KPIs carry the driver's score for the matching period; an unknown driver is refused")
    void recalculateDriverKpi() {
        Driver d = mock(Driver.class);
        when(d.fleetId()).thenReturn(fleetId);
        when(driverPort.findById(driverId)).thenReturn(Mono.just(d));
        when(tripRepo.sumDistanceByDriverAndPeriod(any(), any(), any())).thenReturn(Mono.just(bd("800")));
        when(tripRepo.countTripsByDriverAndPeriod(any(), any(), any())).thenReturn(Mono.just(5L));
        when(incidentRepo.sumCostByDriverAndPeriod(any(), any(), any())).thenReturn(Mono.just(bd("8000")));
        when(incidentRepo.countByDriverAndPeriod(any(), any(), any())).thenReturn(Mono.just(0L));
        DriverScore score = mock(DriverScore.class);
        when(score.getFinalScore()).thenReturn(bd("87.5"));
        LocalDate monday = LocalDate.of(2026, 11, 2);
        when(scorePort.findByDriverAndPeriod(driverId, DriverScore.PeriodType.WEEKLY, monday)).thenReturn(Mono.just(score));

        StepVerifier.create(service.recalculateDriverKpi(driverId, KpiSnapshot.PeriodType.WEEKLY, monday))
                .assertNext(k -> {
                    assertEquals(KpiSnapshot.EntityType.DRIVER, k.entityType());
                    assertEquals(monday.plusDays(6), k.periodEnd());
                    assertNum("87.5", k.avgDriverScore());
                    assertNum("10", k.costPerKm());             // 8,000 FCFA / 800 km
                })
                .verifyComplete();

        // No score stored for the month: zero.
        StepVerifier.create(service.recalculateDriverKpi(driverId, KpiSnapshot.PeriodType.MONTHLY, october))
                .assertNext(k -> assertNum("0", k.avgDriverScore()))
                .verifyComplete();

        StepVerifier.create(service.recalculateDriverKpi(UUID.randomUUID(), KpiSnapshot.PeriodType.WEEKLY, monday))
                .expectError(IllegalArgumentException.class).verify();
    }

    @Test
    @DisplayName("Latest KPIs are read when stored and otherwise computed for the current period")
    void latestKpis() {
        KpiSnapshot stored = snapshot("1", "1", "1", "0", "100");
        when(kpiPort.findLatest(fleetId, KpiSnapshot.EntityType.FLEET, KpiSnapshot.PeriodType.WEEKLY)).thenReturn(Mono.just(stored));
        when(kpiPort.findLatest(vehicleId, KpiSnapshot.EntityType.VEHICLE, KpiSnapshot.PeriodType.WEEKLY)).thenReturn(Mono.just(stored));
        when(kpiPort.findLatest(driverId, KpiSnapshot.EntityType.DRIVER, KpiSnapshot.PeriodType.WEEKLY)).thenReturn(Mono.just(stored));
        StepVerifier.create(service.getLatestFleetKpi(fleetId, KpiSnapshot.PeriodType.WEEKLY)).expectNext(stored).verifyComplete();
        StepVerifier.create(service.getLatestVehicleKpi(vehicleId, KpiSnapshot.PeriodType.WEEKLY)).expectNext(stored).verifyComplete();
        StepVerifier.create(service.getLatestDriverKpi(driverId, KpiSnapshot.PeriodType.WEEKLY)).expectNext(stored).verifyComplete();

        // Nothing stored and unknown vehicle / driver: the on-demand computation reports it.
        StepVerifier.create(service.getLatestVehicleKpi(vehicleId, KpiSnapshot.PeriodType.MONTHLY))
                .expectError(IllegalArgumentException.class).verify();
        StepVerifier.create(service.getLatestDriverKpi(driverId, KpiSnapshot.PeriodType.MONTHLY))
                .expectError(IllegalArgumentException.class).verify();
    }

    @Test
    @DisplayName("History and rankings use the store with the current period start")
    void historyAndRankings() {
        KpiSnapshot s = snapshot("1", "1", "1", "0", "100");
        LocalDate from = LocalDate.of(2026, 1, 1);
        LocalDate to = LocalDate.of(2026, 6, 30);
        when(kpiPort.findHistory(fleetId, KpiSnapshot.EntityType.FLEET, KpiSnapshot.PeriodType.MONTHLY, from, to)).thenReturn(Flux.just(s));
        when(kpiPort.findHistory(vehicleId, KpiSnapshot.EntityType.VEHICLE, KpiSnapshot.PeriodType.MONTHLY, from, to)).thenReturn(Flux.just(s));
        StepVerifier.create(service.getFleetKpiHistory(fleetId, KpiSnapshot.PeriodType.MONTHLY, from, to)).expectNext(s).verifyComplete();
        StepVerifier.create(service.getVehicleKpiHistory(vehicleId, KpiSnapshot.PeriodType.MONTHLY, from, to)).expectNext(s).verifyComplete();

        LocalDate monday = LocalDate.now().with(DayOfWeek.MONDAY);
        LocalDate janFirst = LocalDate.now().withDayOfYear(1);
        when(kpiPort.findTopByFleet(fleetId, KpiSnapshot.EntityType.VEHICLE, KpiSnapshot.PeriodType.WEEKLY, monday, 3)).thenReturn(Flux.just(s));
        when(kpiPort.findTopByFleet(fleetId, KpiSnapshot.EntityType.DRIVER, KpiSnapshot.PeriodType.YEARLY, janFirst, 3)).thenReturn(Flux.just(s));
        StepVerifier.create(service.getTopVehiclesByKm(fleetId, KpiSnapshot.PeriodType.WEEKLY, 3)).expectNext(s).verifyComplete();
        StepVerifier.create(service.getTopDriversByScore(fleetId, KpiSnapshot.PeriodType.YEARLY, 3)).expectNext(s).verifyComplete();
    }

    @Test
    @DisplayName("Comparing two periods gives deltas, a missing period counting as zero")
    void compareFleetKpi() {
        LocalDate p1 = LocalDate.of(2026, 9, 1);
        LocalDate p2 = LocalDate.of(2026, 10, 1);
        when(kpiPort.findByEntityAndPeriod(fleetId, KpiSnapshot.EntityType.FLEET, KpiSnapshot.PeriodType.MONTHLY, p1))
                .thenReturn(Mono.just(snapshot("1000", "200", "100000", "2", "80")));
        when(kpiPort.findByEntityAndPeriod(fleetId, KpiSnapshot.EntityType.FLEET, KpiSnapshot.PeriodType.MONTHLY, p2))
                .thenReturn(Mono.just(snapshot("1500", "150", "120000", "1", "90")));
        StepVerifier.create(service.compareFleetKpi(fleetId, KpiSnapshot.PeriodType.MONTHLY, p1, p2))
                .assertNext(c -> {
                    assertNum("500", c.kmDelta().absoluteDelta());
                    assertNum("-50", c.costPerKmDelta().absoluteDelta());
                    assertNum("20000", c.fuelCostDelta().absoluteDelta());
                    assertNum("-1", c.incidentRateDelta().absoluteDelta());
                    assertNum("10", c.availabilityRateDelta().absoluteDelta());
                })
                .verifyComplete();

        LocalDate p3 = LocalDate.of(2026, 8, 1);
        StepVerifier.create(service.compareFleetKpi(fleetId, KpiSnapshot.PeriodType.MONTHLY, p3, p2))
                .assertNext(c -> {
                    assertEquals(p3, c.period1().periodStart());
                    assertNum("0", c.period1().totalKm());
                    assertNum("1500", c.kmDelta().absoluteDelta());
                })
                .verifyComplete();
    }
}
