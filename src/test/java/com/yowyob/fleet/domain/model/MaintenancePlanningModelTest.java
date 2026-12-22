package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.testsupport.Accessors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MaintenancePlanningModelTest {

    private static final UUID FLEET = UUID.randomUUID();
    private static final UUID MANAGER = UUID.randomUUID();
    private static final UUID VEHICLE = UUID.randomUUID();
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 6);

    @Nested
    @DisplayName("Maintenance alert")
    class AlertRefresh {

        private MaintenanceAlert alert(Float targetKm, LocalDate targetDate) {
            return new MaintenanceAlert(null, UUID.randomUUID(), MaintenancePlan.MaintenanceType.OIL_CHANGE,
                    VEHICLE, "LT 123 AB", FLEET, MANAGER, null, null, 10000f, targetKm, null, null,
                    TODAY.minusMonths(6), targetDate, null, null, null, null, null);
        }

        @Test
        @DisplayName("Constructor requires a vehicle and a plan and defaults to UPCOMING by date")
        void defaults() {
            assertThrows(IllegalArgumentException.class, () -> new MaintenanceAlert(null, UUID.randomUUID(), null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new MaintenanceAlert(null, null, null, VEHICLE, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null));
            MaintenanceAlert a = alert(15000f, TODAY.plusDays(20));
            assertEquals(MaintenanceAlert.AlertStatus.UPCOMING, a.getStatus());
            assertEquals(MaintenanceAlert.TriggerType.DATE, a.getTriggerType());
            assertFalse(a.isUrgent());
        }

        @Test
        @DisplayName("Reaching the target mileage makes the alert overdue and reports remaining km and days")
        void overdueByKm() {
            MaintenanceAlert a = alert(15000f, TODAY.plusDays(20));
            assertTrue(a.refreshStatus(15500f, TODAY));
            assertEquals(MaintenanceAlert.AlertStatus.OVERDUE, a.getStatus());
            assertEquals(-500f, a.getKmRemaining());
            assertEquals(20, a.getDaysRemaining());
            assertTrue(a.isUrgent());
        }

        @Test
        @DisplayName("Reaching the target date makes the alert overdue")
        void overdueByDate() {
            MaintenanceAlert a = alert(null, TODAY);
            assertTrue(a.refreshStatus(null, TODAY));
            assertEquals(MaintenanceAlert.AlertStatus.OVERDUE, a.getStatus());
        }

        @Test
        @DisplayName("Before both thresholds the alert stays upcoming and reports no change")
        void stillUpcoming() {
            MaintenanceAlert a = alert(15000f, TODAY.plusDays(5));
            assertFalse(a.refreshStatus(12000f, TODAY));
            assertEquals(MaintenanceAlert.AlertStatus.UPCOMING, a.getStatus());
            assertEquals(12000f, a.getCurrentKm());
            assertEquals(3000f, a.getKmRemaining());
            assertEquals(5, a.getDaysRemaining());
        }

        @Test
        @DisplayName("A resolved alert is never refreshed again")
        void resolved() {
            MaintenanceAlert a = alert(15000f, TODAY);
            UUID maintenance = UUID.randomUUID();
            a.resolve(maintenance);
            assertFalse(a.refreshStatus(20000f, TODAY.plusYears(1)));
            assertEquals(MaintenanceAlert.AlertStatus.RESOLVED, a.getStatus());
            assertEquals(maintenance, a.getResolvedByMaintenanceId());
            assertNotNull(a.getResolvedAt());
            a.setId(UUID.randomUUID());
            a.setStatus(MaintenanceAlert.AlertStatus.DUE);
            a.setCurrentKm(1f);
            a.setKmRemaining(2f);
            a.setDaysRemaining(3);
            a.setUpdatedAt(LocalDateTime.now());
            a.setResolvedByMaintenanceId(null);
            a.setResolvedAt(null);
            assertTrue(a.isUrgent());
            assertEquals("LT 123 AB", Accessors.read(a).get("getVehicleRegistration"));
        }
    }

    @Nested
    @DisplayName("Maintenance plan")
    class Plans {

        @Test
        @DisplayName("Constructor validates type, scope, fleet, manager, vehicle for individual plans and a threshold")
        void guards() {
            assertThrows(IllegalArgumentException.class, () -> plan(null, MaintenancePlan.PlanScope.FLEET, null, 5000, null));
            assertThrows(IllegalArgumentException.class, () -> plan(MaintenancePlan.MaintenanceType.OIL_CHANGE, null, null, 5000, null));
            assertThrows(IllegalArgumentException.class, () -> plan(MaintenancePlan.MaintenanceType.OIL_CHANGE, MaintenancePlan.PlanScope.VEHICLE, null, 5000, null));
            assertThrows(IllegalArgumentException.class, () -> plan(MaintenancePlan.MaintenanceType.OIL_CHANGE, MaintenancePlan.PlanScope.FLEET, null, 0, 0));
            assertThrows(IllegalArgumentException.class, () -> new MaintenancePlan(null, MaintenancePlan.MaintenanceType.OIL_CHANGE, MaintenancePlan.PlanScope.FLEET, null, null, MANAGER, null, null, 1, null, null, null, true, null, null));
            assertThrows(IllegalArgumentException.class, () -> new MaintenancePlan(null, MaintenancePlan.MaintenanceType.OIL_CHANGE, MaintenancePlan.PlanScope.FLEET, FLEET, null, null, null, null, 1, null, null, null, true, null, null));
        }

        @Test
        @DisplayName("Pre-alert defaults to a tenth of the km interval and 30 days; label defaults to the type")
        void defaults() {
            MaintenancePlan p = plan(MaintenancePlan.MaintenanceType.OIL_CHANGE, MaintenancePlan.PlanScope.FLEET, null, 5000, null);
            assertEquals(500, p.getPreAlertKm());
            assertEquals(30, p.getPreAlertDays());
            assertEquals("OIL_CHANGE", p.getLabel());
            assertEquals(15000f, p.computeNextMaintenanceKm(10000f));
            assertNull(p.computeNextMaintenanceDate(TODAY));
            assertNull(p.computeNextMaintenanceKm(null));
        }

        @Test
        @DisplayName("Date based plan computes the next due date")
        void dateBased() {
            MaintenancePlan p = plan(MaintenancePlan.MaintenanceType.GENERAL_INSPECTION, MaintenancePlan.PlanScope.VEHICLE, VEHICLE, null, 180);
            assertNull(p.getPreAlertKm());
            assertEquals(TODAY.plusDays(180), p.computeNextMaintenanceDate(TODAY));
            assertNull(p.computeNextMaintenanceKm(1000f));
            p.setId(UUID.randomUUID());
            p.setLabel("Revision");
            p.setDescription("d");
            p.setIntervalKm(1000);
            p.setIntervalDays(90);
            p.setPreAlertKm(100);
            p.setPreAlertDays(10);
            p.setActive(false);
            p.setUpdatedAt(LocalDateTime.now());
            assertFalse(p.isActive());
            assertEquals(1000f, p.computeNextMaintenanceKm(0f));
            assertEquals("Revision", Accessors.read(p).get("getLabel"));
        }

        private MaintenancePlan plan(MaintenancePlan.MaintenanceType type, MaintenancePlan.PlanScope scope, UUID vehicle,
                                     Integer km, Integer days) {
            return new MaintenancePlan(null, type, scope, FLEET, vehicle, MANAGER, null, null, km, days, null, null,
                    true, null, null);
        }
    }

    @Nested
    @DisplayName("Schedule")
    class Schedules {

        private Schedule schedule() {
            return new Schedule(null, FLEET, MANAGER, "Week 45", Schedule.PeriodType.WEEKLY, TODAY, TODAY.plusDays(6),
                    null, null, null, MANAGER);
        }

        @Test
        @DisplayName("Constructor validates fleet, manager, title, period and date order")
        void guards() {
            assertThrows(IllegalArgumentException.class, () -> new Schedule(null, null, MANAGER, "t", Schedule.PeriodType.DAILY, TODAY, TODAY, null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Schedule(null, FLEET, null, "t", Schedule.PeriodType.DAILY, TODAY, TODAY, null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Schedule(null, FLEET, MANAGER, " ", Schedule.PeriodType.DAILY, TODAY, TODAY, null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Schedule(null, FLEET, MANAGER, "t", null, TODAY, TODAY, null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Schedule(null, FLEET, MANAGER, "t", Schedule.PeriodType.DAILY, null, TODAY, null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Schedule(null, FLEET, MANAGER, "t", Schedule.PeriodType.DAILY, TODAY, TODAY.minusDays(1), null, null, null, null));
        }

        @Test
        @DisplayName("Draft schedule can be updated and published, archived schedule is frozen")
        void lifecycle() {
            Schedule s = schedule();
            assertEquals(Schedule.Status.DRAFT, s.getStatus());
            s.update("Week 46", "notes");
            s.update(" ", null);
            assertEquals("Week 46", s.getTitle());
            assertNull(s.getNotes());
            s.publish();
            assertEquals(Schedule.Status.PUBLISHED, s.getStatus());
            s.archive();
            assertThrows(IllegalStateException.class, s::publish);
            assertThrows(IllegalStateException.class, () -> s.update("x", null));
            s.setId(UUID.randomUUID());
            assertEquals(MANAGER, Accessors.read(s).get("getCreatedBy"));
        }
    }

    @Nested
    @DisplayName("Alert rules and events")
    class AlertRulesAndEvents {

        @Test
        @DisplayName("Rule constructor validates mandatory fields")
        void ruleGuards() {
            assertThrows(IllegalArgumentException.class, () -> rule(null, MANAGER, AlertRule.TriggerType.TRIP_OVERDUE, AlertRule.ActionType.EMAIL, AlertRule.TargetRole.MANAGER));
            assertThrows(IllegalArgumentException.class, () -> rule("r", null, AlertRule.TriggerType.TRIP_OVERDUE, AlertRule.ActionType.EMAIL, AlertRule.TargetRole.MANAGER));
            assertThrows(IllegalArgumentException.class, () -> rule("r", MANAGER, null, AlertRule.ActionType.EMAIL, AlertRule.TargetRole.MANAGER));
            assertThrows(IllegalArgumentException.class, () -> rule("r", MANAGER, AlertRule.TriggerType.TRIP_OVERDUE, null, AlertRule.TargetRole.MANAGER));
            assertThrows(IllegalArgumentException.class, () -> rule("r", MANAGER, AlertRule.TriggerType.TRIP_OVERDUE, AlertRule.ActionType.EMAIL, null));
        }

        @Test
        @DisplayName("Condition threshold parses integers and returns -1 otherwise")
        void threshold() {
            AlertRule r = rule("Budget 80", MANAGER, AlertRule.TriggerType.BUDGET_THRESHOLD, AlertRule.ActionType.IN_APP_NOTIFICATION, AlertRule.TargetRole.ADMIN);
            assertEquals(-1, r.getConditionThreshold());
            r.setConditionValue("80");
            assertEquals(80, r.getConditionThreshold());
            r.setConditionValue("abc");
            assertEquals(-1, r.getConditionThreshold());
            r.toggle(false);
            assertFalse(r.isActive());
            r.setId(UUID.randomUUID());
            r.setName("n");
            r.setDescription("d");
            r.setUpdatedAt(LocalDateTime.now());
            assertEquals("n", Accessors.read(r).get("getName"));
        }

        @Test
        @DisplayName("Event is unread by default, marked read once and can be dismissed")
        void events() {
            assertThrows(IllegalArgumentException.class, () -> event(null, "t"));
            assertThrows(IllegalArgumentException.class, () -> event(MANAGER, ""));
            AlertEvent e = event(MANAGER, "Budget exceeded");
            assertEquals(AlertEvent.ReadStatus.UNREAD, e.getReadStatus());
            e.markAsRead();
            LocalDateTime readAt = e.getReadAt();
            assertEquals(AlertEvent.ReadStatus.READ, e.getReadStatus());
            e.markAsRead();
            assertEquals(readAt, e.getReadAt());
            e.dismiss();
            assertEquals(AlertEvent.ReadStatus.DISMISSED, e.getReadStatus());
            assertEquals(readAt, e.getReadAt());
            AlertEvent other = event(MANAGER, "x");
            other.dismiss();
            assertNotNull(other.getReadAt());
            other.setId(UUID.randomUUID());
            other.setReadStatus(AlertEvent.ReadStatus.UNREAD);
            other.setReadAt(null);
            assertEquals("x", Accessors.read(other).get("getTitle"));
        }

        private AlertRule rule(String name, UUID manager, AlertRule.TriggerType trigger, AlertRule.ActionType action,
                               AlertRule.TargetRole target) {
            return new AlertRule(null, name, null, manager, trigger, action, target, true, false, null, null, null);
        }

        private AlertEvent event(UUID manager, String title) {
            return new AlertEvent(null, UUID.randomUUID(), "rule", manager, AlertRule.TriggerType.BUDGET_THRESHOLD,
                    AlertRule.ActionType.IN_APP_NOTIFICATION, title, "message", UUID.randomUUID(), "BUDGET",
                    null, null, null);
        }
    }

    @Test
    @DisplayName("Subscription plan exposes its catalog fields and setters")
    void subscriptionPlan() {
        SubscriptionPlan p = new SubscriptionPlan(UUID.randomUUID(), "Starter", "d", 1, 5, 10,
                new BigDecimal("10000"), new BigDecimal("100000"), "XAF", "[]", true, Instant.EPOCH, Instant.EPOCH);
        p.setName("Pro");
        p.setDescription("dd");
        p.setMaxFleets(2);
        p.setMaxVehicles(20);
        p.setMaxDrivers(30);
        p.setMonthlyPrice(BigDecimal.ZERO);
        p.setAnnualPrice(BigDecimal.ZERO);
        p.setFeatures("[\"TRIPS\"]");
        p.setActive(false);
        p.setSortOrder(3);
        p.setRecommended(true);
        p.setIncludedFeatures(List.of("TRIPS"));
        p.setId(UUID.randomUUID());
        var values = Accessors.read(p);
        assertEquals("Pro", values.get("getName"));
        assertEquals(20, values.get("getMaxVehicles"));
        assertEquals(List.of("TRIPS"), values.get("getIncludedFeatures"));
    }
}
