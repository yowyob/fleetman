package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.ports.in.KpiUseCase.BigDecimalDelta;
import com.yowyob.fleet.domain.ports.in.ManageBudgetUseCase.BudgetStatusDto;
import com.yowyob.fleet.testsupport.Accessors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ScoringAndBudgetModelTest {

    private static final UUID DRIVER = UUID.randomUUID();
    private static final UUID FLEET = UUID.randomUUID();
    private static final UUID MANAGER = UUID.randomUUID();

    private static BigDecimal bd(String v) {
        return new BigDecimal(v);
    }

    @Nested
    @DisplayName("Driver score")
    class DriverScoreRules {

        @Test
        @DisplayName("Incident score loses 20 points per incident and never goes below zero")
        void incidentScore() {
            assertEquals(100, DriverScore.computeIncidentScore(0).intValue());
            assertEquals(60, DriverScore.computeIncidentScore(2).intValue());
            assertEquals(0, DriverScore.computeIncidentScore(9).intValue());
        }

        @Test
        @DisplayName("Fuel score is neutral without data, full under average, zero above 130% and interpolated between")
        void fuelScore() {
            assertEquals(75, DriverScore.computeFuelScore(null, bd("8")).intValue());
            assertEquals(75, DriverScore.computeFuelScore(bd("8"), BigDecimal.ZERO).intValue());
            assertEquals(100, DriverScore.computeFuelScore(bd("7"), bd("8")).intValue());
            assertEquals(0, DriverScore.computeFuelScore(bd("11"), bd("8")).intValue());
            assertEquals(0, bd("50.0").compareTo(DriverScore.computeFuelScore(bd("11.5"), bd("10"))));
        }

        @Test
        @DisplayName("Compliance score is clamped to 0..100 and defaults to 100")
        void complianceScore() {
            assertEquals(100, DriverScore.computeComplianceScore(null).intValue());
            assertEquals(0, bd("100.0").compareTo(DriverScore.computeComplianceScore(bd("130"))));
            assertEquals(0, bd("0.0").compareTo(DriverScore.computeComplianceScore(bd("-5"))));
            assertEquals(0, bd("82.5").compareTo(DriverScore.computeComplianceScore(bd("82.46"))));
        }

        @Test
        @DisplayName("Punctuality is the completed share of assignments, neutral when there are none")
        void punctuality() {
            assertEquals(100, DriverScore.computePunctualityScore(0, 0).intValue());
            assertEquals(0, bd("75.0").compareTo(DriverScore.computePunctualityScore(3, 1)));
        }

        @Test
        @DisplayName("Maintenance score loses 25 points per abnormal maintenance")
        void maintenance() {
            assertEquals(50, DriverScore.computeMaintenanceScore(2).intValue());
            assertEquals(0, DriverScore.computeMaintenanceScore(5).intValue());
        }

        @Test
        @DisplayName("Final score applies 30/25/20/15/10 weights and treats missing parts as zero")
        void finalScore() {
            BigDecimal hundred = bd("100");
            assertEquals(0, bd("100.0").compareTo(DriverScore.computeFinalScore(hundred, hundred, hundred, hundred, hundred)));
            assertEquals(0, bd("30.0").compareTo(DriverScore.computeFinalScore(hundred, null, null, null, null)));
        }

        @Test
        @DisplayName("Badges follow the score thresholds")
        void badges() {
            assertEquals(DriverScore.ScoreBadge.INSUFFICIENT, DriverScore.resolveBadge(null));
            assertEquals(DriverScore.ScoreBadge.EXCELLENCE, DriverScore.resolveBadge(bd("90.1")));
            assertEquals(DriverScore.ScoreBadge.GOOD, DriverScore.resolveBadge(bd("90")));
            assertEquals(DriverScore.ScoreBadge.SATISFACTORY, DriverScore.resolveBadge(bd("60")));
            assertEquals(DriverScore.ScoreBadge.WARNING, DriverScore.resolveBadge(bd("40")));
            assertEquals(DriverScore.ScoreBadge.INSUFFICIENT, DriverScore.resolveBadge(bd("39.9")));
        }

        @Test
        @DisplayName("Constructor requires driver, fleet, manager and period")
        void constructorGuards() {
            assertThrows(IllegalArgumentException.class, () -> score(null, FLEET, MANAGER, DriverScore.PeriodType.WEEKLY, null));
            assertThrows(IllegalArgumentException.class, () -> score(DRIVER, null, MANAGER, DriverScore.PeriodType.WEEKLY, null));
            assertThrows(IllegalArgumentException.class, () -> score(DRIVER, FLEET, null, DriverScore.PeriodType.WEEKLY, null));
            assertThrows(IllegalArgumentException.class, () -> score(DRIVER, FLEET, MANAGER, null, null));
        }

        @Test
        @DisplayName("Missing components default to zero and the badge is derived from the final score")
        void defaultsAndComponents() {
            DriverScore s = score(DRIVER, FLEET, MANAGER, DriverScore.PeriodType.MONTHLY, bd("80"));
            assertEquals(DriverScore.ScoreBadge.GOOD, s.getBadge());
            assertEquals(BigDecimal.ZERO, s.getFuelScore());
            assertNotNull(s.getCalculatedAt());
            s.setId(UUID.randomUUID());
            assertEquals(5, s.getComponents().size());
            assertEquals("N/A", s.getComponents().get(1).rawValue());
            assertEquals("3/4 missions", s.getComponents().get(3).rawValue());
            Map<String, Object> values = Accessors.read(s);
            assertEquals(DRIVER, values.get("getDriverId"));
            assertEquals(2, values.get("getIncidentCount"));
        }

        private DriverScore score(UUID driver, UUID fleet, UUID manager, DriverScore.PeriodType period, BigDecimal finalScore) {
            return new DriverScore(null, driver, fleet, manager, period, LocalDate.of(2026, 10, 1),
                    LocalDate.of(2026, 10, 31), 2, 10, null, bd("8"), null, 0, 3, 1,
                    bd("60"), null, null, null, null, finalScore, null, null);
        }
    }

    @Nested
    @DisplayName("Budget")
    class BudgetRules {

        private Budget budget(String amount, String consumed) {
            return new Budget(null, Budget.BudgetScope.FLEET, FLEET, MANAGER, LocalDate.of(2026, 11, 17),
                    bd(amount), consumed == null ? null : bd(consumed), null, false, false, "n", null, null);
        }

        @Test
        @DisplayName("Constructor validates mandatory fields and a strictly positive amount")
        void guards() {
            assertThrows(IllegalArgumentException.class, () -> new Budget(null, null, FLEET, MANAGER, LocalDate.now(), BigDecimal.TEN, null, null, false, false, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Budget(null, Budget.BudgetScope.FLEET, null, MANAGER, LocalDate.now(), BigDecimal.TEN, null, null, false, false, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Budget(null, Budget.BudgetScope.FLEET, FLEET, null, LocalDate.now(), BigDecimal.TEN, null, null, false, false, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Budget(null, Budget.BudgetScope.FLEET, FLEET, MANAGER, null, BigDecimal.TEN, null, null, false, false, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> budget("0", null));
        }

        @Test
        @DisplayName("Month is normalised to the first day and consumption defaults to zero")
        void normalisation() {
            Budget b = budget("1000", null);
            assertEquals(LocalDate.of(2026, 11, 1), b.getBudgetMonth());
            assertEquals(BigDecimal.ZERO, b.getConsumed());
            assertEquals(Budget.AlertLevel.NORMAL, b.getAlertLevel());
            assertEquals(bd("1000"), b.remaining());
            assertFalse(b.isExceeded());
        }

        @Test
        @DisplayName("Alert level becomes WARNING from 80% and EXCEEDED from 100%")
        void alertLevels() {
            Budget b = budget("1000", null);
            assertEquals(Budget.AlertLevel.NORMAL, b.updateConsumed(bd("799")));
            assertEquals(Budget.AlertLevel.WARNING, b.updateConsumed(bd("800")));
            assertEquals(Budget.AlertLevel.EXCEEDED, b.updateConsumed(bd("1200")));
            assertTrue(b.isExceeded());
            assertEquals(BigDecimal.ZERO, b.remaining());
            assertEquals(Budget.AlertLevel.NORMAL, b.updateConsumed(null));
        }

        @Test
        @DisplayName("Raising the amount recomputes the alert level; a non positive amount is refused")
        void updateAmount() {
            Budget b = budget("1000", "900");
            b.updateConsumed(bd("900"));
            b.updateAmount(bd("2000"));
            assertEquals(Budget.AlertLevel.NORMAL, b.getAlertLevel());
            assertEquals(0, bd("45.00").compareTo(b.consumptionRate()));
            assertThrows(IllegalArgumentException.class, () -> b.updateAmount(null));
            assertThrows(IllegalArgumentException.class, () -> b.updateAmount(bd("-1")));
        }

        @Test
        @DisplayName("Status DTO mirrors the budget computations")
        void statusDto() {
            Budget b = budget("1000", "850");
            b.setId(UUID.randomUUID());
            b.setNotes("x");
            b.setAlert80Sent(true);
            b.setAlert100Sent(true);
            b.setAlertLevel(Budget.AlertLevel.WARNING);
            b.setConsumed(null);
            b.setConsumed(bd("850"));
            b.setUpdatedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
            BudgetStatusDto dto = BudgetStatusDto.from(b);
            assertEquals(bd("150"), dto.remaining());
            assertEquals(Budget.AlertLevel.WARNING, dto.alertLevel());
            assertFalse(dto.exceeded());
            assertTrue(b.isAlert80Sent() && b.isAlert100Sent());
            assertEquals("x", Accessors.read(b).get("getNotes"));
        }
    }

    @Nested
    @DisplayName("KPI helpers")
    class KpiHelpers {

        @Test
        @DisplayName("Cost per km, fuel per 100 km and incident rate handle zero distance")
        void ratios() {
            assertNull(KpiSnapshot.computeCostPerKm(BigDecimal.TEN, BigDecimal.ZERO));
            assertEquals(BigDecimal.ZERO, KpiSnapshot.computeCostPerKm(null, BigDecimal.TEN));
            assertEquals(0, bd("2.5").compareTo(KpiSnapshot.computeCostPerKm(bd("250"), bd("100"))));
            assertNull(KpiSnapshot.computeFuelPer100Km(BigDecimal.TEN, null));
            assertEquals(BigDecimal.ZERO, KpiSnapshot.computeFuelPer100Km(null, BigDecimal.TEN));
            assertEquals(0, bd("8").compareTo(KpiSnapshot.computeFuelPer100Km(bd("40"), bd("500"))));
            assertEquals(BigDecimal.ZERO, KpiSnapshot.computeIncidentRate(3, BigDecimal.ZERO));
            assertEquals(0, bd("1.5").compareTo(KpiSnapshot.computeIncidentRate(3, bd("2000"))));
        }

        @Test
        @DisplayName("Delta between two periods computes absolute and percentage change")
        void delta() {
            BigDecimalDelta none = BigDecimalDelta.of(null, null);
            assertNull(none.absoluteDelta());
            BigDecimalDelta d = BigDecimalDelta.of(bd("100"), bd("150"));
            assertEquals(0, bd("50").compareTo(d.absoluteDelta()));
            assertEquals(50.0, d.percentDelta(), 0.01);
            assertEquals(0.0, BigDecimalDelta.of(null, bd("10")).percentDelta(), 0.0);
        }
    }

    @Nested
    @DisplayName("Fleet roles and coordinates")
    class RolesAndCoordinates {

        @Test
        @DisplayName("Role helpers classify drivers, managers and platform administrators")
        void roles() {
            assertTrue(FleetRole.FLEET_DRIVER.isDriver());
            assertTrue(FleetRole.FLEET_MANAGER.isManager());
            assertTrue(FleetRole.FLEET_ADMIN.isPlatformAdmin());
            assertTrue(FleetRole.FLEET_SUPER_ADMIN.isPlatformAdmin());
            assertTrue(FleetRole.FLEET_SUPER_ADMIN.isSuperAdmin());
            assertFalse(FleetRole.FLEET_ADMIN.isSuperAdmin());
            assertFalse(FleetRole.FLEET_MANAGER.isDriver());
            assertArrayEquals(new String[]{"FLEET_DRIVER", "FLEET_MANAGER", "FLEET_ADMIN", "FLEET_SUPER_ADMIN"}, FleetRole.codes());
        }

        @Test
        @DisplayName("Coordinates reject out of range values and print as WKT")
        void coordinates() {
            assertEquals("POINT(11.5 3.8)", new Coordinates(11.5, 3.8).toString());
            assertThrows(IllegalArgumentException.class, () -> new Coordinates(181, 0));
            assertThrows(IllegalArgumentException.class, () -> new Coordinates(-181, 0));
            assertThrows(IllegalArgumentException.class, () -> new Coordinates(0, 91));
            assertThrows(IllegalArgumentException.class, () -> new Coordinates(0, -91));
        }
    }
}
