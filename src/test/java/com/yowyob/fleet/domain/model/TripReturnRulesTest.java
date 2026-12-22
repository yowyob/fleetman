package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.model.TripReturnRules.Signal;
import com.yowyob.fleet.domain.model.TripTracking.PositionPoint;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TripReturnRulesTest {

    private static List<String> codes(List<Signal> signals) {
        return signals.stream().map(Signal::code).toList();
    }

    @Test
    @DisplayName("The declared return time is bounded between the departure and now")
    void boundReturnedAt() {
        LocalDateTime dep = LocalDateTime.of(2026, 11, 26, 8, 0);
        LocalDateTime now = LocalDateTime.of(2026, 11, 26, 18, 0);
        assertEquals(now, TripReturnRules.boundReturnedAt(null, dep, now));
        assertEquals(now, TripReturnRules.boundReturnedAt(now.plusHours(1), dep, now));
        assertEquals(dep, TripReturnRules.boundReturnedAt(dep.minusHours(1), dep, now));
        assertEquals(dep.plusHours(3), TripReturnRules.boundReturnedAt(dep.plusHours(3), dep, now));
        assertThrows(DomainException.class, () -> TripReturnRules.checkCorrectedReturnedAt(dep.minusMinutes(1), dep, now));
        assertThrows(DomainException.class, () -> TripReturnRules.checkCorrectedReturnedAt(now.plusHours(1), dep, now));
        assertDoesNotThrow(() -> TripReturnRules.checkCorrectedReturnedAt(dep.plusHours(1), dep, now));
    }

    @Test
    @DisplayName("Return km must reach the departure index and the odometer; fuel stays within the tank")
    void readings() {
        assertThrows(DomainException.class, () -> TripReturnRules.checkKm(new BigDecimal("99"), new BigDecimal("100"), null));
        assertThrows(DomainException.class, () -> TripReturnRules.checkKm(new BigDecimal("150"), new BigDecimal("100"), new BigDecimal("160")));
        assertDoesNotThrow(() -> TripReturnRules.checkKm(new BigDecimal("160"), new BigDecimal("100"), new BigDecimal("160")));
        assertThrows(DomainException.class, () -> TripReturnRules.checkFuelTank(new BigDecimal("81"), new BigDecimal("80")));
        assertDoesNotThrow(() -> TripReturnRules.checkFuelTank(new BigDecimal("81"), null));
    }

    @Test
    @DisplayName("GPS distance sums the track; mismatches beyond 10 km and 30 % are flagged")
    void gps() {
        Instant now = Instant.now();
        assertNull(TripReturnRules.gpsDistanceKm(List.of(new PositionPoint(3, 11, null, now))));
        double km = TripReturnRules.gpsDistanceKm(List.of(new PositionPoint(3, 11, null, now), new PositionPoint(4, 11, null, now)));
        assertEquals(111.2, km, 0.5);
        assertEquals(List.of("DISTANCE_BELOW_GPS"), codes(TripReturnRules.signals(new BigDecimal("60"), 100.0, false, null, null)));
        assertEquals(List.of("DISTANCE_ABOVE_GPS"), codes(TripReturnRules.signals(new BigDecimal("150"), 100.0, false, null, null)));
        assertEquals(List.of(), codes(TripReturnRules.signals(new BigDecimal("150"), 100.0, true, null, null)),
                "a truncated track may underestimate the distance");
        assertEquals(List.of(), codes(TripReturnRules.signals(new BigDecimal("120"), 100.0, false, null, null)));
        assertEquals(List.of(), codes(TripReturnRules.signals(new BigDecimal("12"), 4.0, false, null, null)));
    }

    @Test
    @DisplayName("Consumption is compared to the vehicle average, or to a plausibility ceiling")
    void consumption() {
        assertEquals(List.of("CONSUMPTION_HIGH"), codes(TripReturnRules.signals(new BigDecimal("100"), null, false, new BigDecimal("16"), new BigDecimal("10"))));
        assertEquals(List.of("CONSUMPTION_LOW"), codes(TripReturnRules.signals(new BigDecimal("100"), null, false, new BigDecimal("4"), new BigDecimal("10"))));
        assertEquals(List.of(), codes(TripReturnRules.signals(new BigDecimal("100"), null, false, new BigDecimal("11"), new BigDecimal("10"))));
        assertEquals(List.of("CONSUMPTION_HIGH"), codes(TripReturnRules.signals(new BigDecimal("100"), null, false, new BigDecimal("45"), null)));
        assertEquals(List.of(), codes(TripReturnRules.signals(new BigDecimal("5"), null, false, new BigDecimal("4"), new BigDecimal("10"))),
                "too short to compute a rate");
        assertEquals(List.of("CONSUMPTION_WITHOUT_DISTANCE"), codes(TripReturnRules.signals(BigDecimal.ZERO, null, false, new BigDecimal("8"), null)));
        assertEquals(new BigDecimal("12.5"), TripReturnRules.ratePer100(new BigDecimal("80"), new BigDecimal("10")));
        assertNull(TripReturnRules.ratePer100(new BigDecimal("5"), new BigDecimal("10")));
    }
}
