package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.exception.MaintenanceWorkflowException;
import com.yowyob.fleet.testsupport.Accessors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class OperationsModelTest {

    private static final UUID FLEET = UUID.randomUUID();
    private static final UUID MANAGER = UUID.randomUUID();
    private static final UUID VEHICLE = UUID.randomUUID();
    private static final UUID DRIVER = UUID.randomUUID();
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 6, 9, 0);

    @Nested
    @DisplayName("Expense")
    class Expenses {

        private Expense expense(Expense.SourceType source) {
            return new Expense(null, Expense.ExpenseType.TOLL, new BigDecimal("2500"), "Toll", null, source, null,
                    VEHICLE, "LT 1", FLEET, MANAGER, DRIVER, "John", null);
        }

        @Test
        @DisplayName("Constructor validates type, positive amount, vehicle, manager and fleet")
        void guards() {
            BigDecimal ten = BigDecimal.TEN;
            assertThrows(IllegalArgumentException.class, () -> new Expense(null, null, ten, null, null, null, null, VEHICLE, null, FLEET, MANAGER, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Expense(null, Expense.ExpenseType.FINE, BigDecimal.ZERO, null, null, null, null, VEHICLE, null, FLEET, MANAGER, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Expense(null, Expense.ExpenseType.FINE, ten, null, null, null, null, null, null, FLEET, MANAGER, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Expense(null, Expense.ExpenseType.FINE, ten, null, null, null, null, VEHICLE, null, FLEET, null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Expense(null, Expense.ExpenseType.FINE, ten, null, null, null, null, VEHICLE, null, null, MANAGER, null, null, null));
        }

        @Test
        @DisplayName("Manual expense starts pending and can be approved once")
        void manualApproval() {
            Expense e = expense(null);
            assertEquals(Expense.SourceType.MANUAL, e.getSourceType());
            assertTrue(e.isManualAndPending());
            UUID validator = UUID.randomUUID();
            e.approve(validator);
            assertEquals(Expense.ExpenseStatus.APPROVED, e.getStatus());
            assertNotNull(e.getValidatedAt());
            assertThrows(IllegalStateException.class, () -> e.approve(validator));
            assertThrows(IllegalStateException.class, () -> e.reject(validator, "late"));
        }

        @Test
        @DisplayName("Rejecting requires a reason")
        void rejection() {
            Expense e = expense(Expense.SourceType.MANUAL);
            assertThrows(IllegalArgumentException.class, () -> e.reject(MANAGER, " "));
            e.reject(MANAGER, "No receipt");
            assertEquals(Expense.ExpenseStatus.REJECTED, e.getStatus());
            assertEquals("No receipt", e.getRejectionReason());
        }

        @Test
        @DisplayName("Manual amount can change, auto-generated amount only follows its source")
        void amounts() {
            Expense manual = expense(Expense.SourceType.MANUAL);
            manual.updateAmount(new BigDecimal("3000"));
            assertEquals(new BigDecimal("3000"), manual.getAmount());
            assertThrows(IllegalArgumentException.class, () -> manual.updateAmount(BigDecimal.ZERO));
            assertThrows(IllegalStateException.class, () -> manual.syncWithSource(BigDecimal.ONE));
            assertThrows(IllegalStateException.class, manual::requireValidation);

            Expense auto = expense(Expense.SourceType.AUTO);
            assertEquals(Expense.ExpenseStatus.APPROVED, auto.getStatus());
            assertThrows(IllegalStateException.class, () -> auto.updateAmount(BigDecimal.ONE));
            assertThrows(IllegalArgumentException.class, () -> auto.syncWithSource(null));
            auto.syncWithSource(new BigDecimal("4000"));
            assertEquals(new BigDecimal("4000"), auto.getAmount());
            auto.requireValidation();
            assertEquals(Expense.ExpenseStatus.PENDING, auto.getStatus());
            assertFalse(auto.isManualAndPending());
        }

        @Test
        @DisplayName("Receipt, approval level and other setters are reflected by accessors")
        void setters() {
            Expense e = expense(Expense.SourceType.MANUAL);
            assertFalse(e.hasReceipt());
            e.attachReceipt("https://r", "r.pdf", "application/pdf");
            assertTrue(e.hasReceipt());
            e.attachReceipt(" ", null, null);
            assertFalse(e.hasReceipt());
            e.setApprovalLevel(null);
            assertEquals(Expense.ApprovalLevel.MANAGER, e.getApprovalLevel());
            e.setApprovalLevel(Expense.ApprovalLevel.ADMIN);
            e.setOverBudget(true);
            e.setCreatedBy(MANAGER);
            e.setId(UUID.randomUUID());
            e.setDescription("d");
            e.setStatus(Expense.ExpenseStatus.APPROVED);
            e.setValidatedAt(NOW);
            e.setValidatedBy(MANAGER);
            e.setRejectionReason(null);
            e.setDriverId(DRIVER);
            e.setDriverFullName("Jane");
            var values = Accessors.read(e);
            assertEquals(Expense.ApprovalLevel.ADMIN, values.get("getApprovalLevel"));
            assertEquals("Jane", values.get("getDriverFullName"));
            assertEquals(true, values.get("isOverBudget"));
        }
    }

    @Nested
    @DisplayName("Incident")
    class Incidents {

        private Incident incident(Incident.Type type, Incident.Severity severity) {
            return new Incident(null, type, "desc", severity, null, new Coordinates(11.5, 3.8), BigDecimal.TEN,
                    "driver", VEHICLE, "LT 1", DRIVER, "John");
        }

        @Test
        @DisplayName("Constructor validates type, vehicle and non negative cost")
        void guards() {
            assertThrows(IllegalArgumentException.class, () -> incident(null, null));
            assertThrows(IllegalArgumentException.class, () -> new Incident(null, Incident.Type.OTHER, null, null, null, null, null, null, null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Incident(null, Incident.Type.OTHER, null, null, null, null, new BigDecimal("-1"), null, VEHICLE, null, null, null));
            Incident i = incident(Incident.Type.OTHER, null);
            assertEquals(Incident.Severity.MEDIUM, i.getSeverity());
            assertEquals(Incident.Status.REPORTED, i.getStatus());
            assertThrows(IllegalArgumentException.class, () -> i.setCost(new BigDecimal("-2")));
            assertEquals("Panne", Incident.Type.BREAKDOWN.label());
            assertEquals("critique", Incident.Severity.CRITICAL.label());
        }

        @Test
        @DisplayName("Open critical, stolen or undrivable incidents immobilise the vehicle unless overridden")
        void immobilisation() {
            assertTrue(incident(Incident.Type.BREAKDOWN, Incident.Severity.HIGH).immobilizesVehicle());
            assertTrue(incident(Incident.Type.THEFT, Incident.Severity.LOW).immobilizesVehicle());
            Incident minor = incident(Incident.Type.OTHER, Incident.Severity.LOW);
            assertFalse(minor.immobilizesVehicle());
            minor.setVehicleDrivable(false);
            assertTrue(minor.immobilizesVehicle());
            minor.setImmobilizationOverride(false);
            assertFalse(minor.immobilizesVehicle());
            minor.cancel();
            minor.setImmobilizationOverride(true);
            assertFalse(minor.immobilizesVehicle(), "a closed case never immobilises");
        }

        @Test
        @DisplayName("Resolve, close and status updates track the resolution date")
        void lifecycle() {
            Incident i = incident(Incident.Type.ACCIDENT, Incident.Severity.CRITICAL);
            assertTrue(i.isCritical());
            assertTrue(i.isOpen());
            i.updateStatus(Incident.Status.ACKNOWLEDGED);
            assertNull(i.getResolvedAt());
            i.resolve("fixed");
            assertEquals(Incident.Status.RESOLVED, i.getStatus());
            assertEquals("fixed", i.getReport());
            assertNotNull(i.getResolvedAt());
            i.close();
            assertThrows(IllegalStateException.class, () -> i.resolve("again"));
            Incident other = incident(Incident.Type.OTHER, Incident.Severity.LOW);
            other.close();
            assertNotNull(other.getResolvedAt());
            other.updateStatus(Incident.Status.CLOSED);
            other.restoreStatus(Incident.Status.UNDER_INVESTIGATION, null);
            assertTrue(other.isOpen());
        }

        @Test
        @DisplayName("Witness and case references are stored")
        void setters() {
            Incident i = incident(Incident.Type.ACCIDENT, Incident.Severity.LOW);
            i.addWitness("Paul", "699");
            i.setId(UUID.randomUUID());
            i.setSeverity(Incident.Severity.HIGH);
            i.setDescription("x");
            i.setCost(BigDecimal.ONE);
            i.setPoliceReportNumber("PV-1");
            i.setInsuranceClaimNumber("INS-1");
            i.setLocation(null);
            i.setReport("r");
            i.setVehicleImmobilized(true);
            var values = Accessors.read(i);
            assertEquals("Paul", values.get("getWitnessName"));
            assertEquals("PV-1", values.get("getPoliceReportNumber"));
            assertEquals(true, values.get("isVehicleImmobilized"));
        }
    }

    @Nested
    @DisplayName("Assignment")
    class Assignments {

        private Assignment assignment() {
            return new Assignment(null, null, FLEET, VEHICLE, DRIVER, NOW, NOW.plusHours(8), null, null, null, null);
        }

        @Test
        @DisplayName("Constructor validates fleet, vehicle, driver and slot")
        void guards() {
            assertThrows(IllegalArgumentException.class, () -> new Assignment(null, null, null, VEHICLE, DRIVER, NOW, NOW.plusHours(1), null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Assignment(null, null, FLEET, null, DRIVER, NOW, NOW.plusHours(1), null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Assignment(null, null, FLEET, VEHICLE, null, NOW, NOW.plusHours(1), null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Assignment(null, null, FLEET, VEHICLE, DRIVER, null, NOW, null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Assignment(null, null, FLEET, VEHICLE, DRIVER, NOW, NOW, null, null, null, null));
        }

        @Test
        @DisplayName("Pending assignment starts, completes and can no longer be cancelled")
        void happyPath() {
            Assignment a = assignment();
            assertTrue(a.isActive());
            a.start();
            assertThrows(IllegalStateException.class, a::start);
            assertThrows(IllegalStateException.class, a::markNoShow);
            a.complete(new BigDecimal("120"));
            assertEquals(Assignment.Status.COMPLETED, a.getStatus());
            assertEquals(new BigDecimal("120"), a.getActualKm());
            assertFalse(a.isActive());
            assertThrows(IllegalStateException.class, () -> a.cancel("late"));
            assertThrows(IllegalStateException.class, () -> a.complete(null));
        }

        @Test
        @DisplayName("Pending assignment can be cancelled or marked as no-show; overlap is half-open")
        void cancelAndNoShow() {
            Assignment a = assignment();
            a.cancel("vehicle down");
            assertEquals(Assignment.Status.CANCELLED, a.getStatus());
            Assignment b = assignment();
            b.markNoShow();
            assertEquals(Assignment.Status.NO_SHOW, b.getStatus());
            assertTrue(b.overlapsWith(NOW.plusHours(7), NOW.plusHours(9)));
            assertFalse(b.overlapsWith(NOW.plusHours(8), NOW.plusHours(9)));
            b.setId(UUID.randomUUID());
            b.setScheduleId(UUID.randomUUID());
            b.setNotes("n");
            assertEquals("n", Accessors.read(b).get("getNotes"));
        }
    }

    @Nested
    @DisplayName("Fuel recharge")
    class Recharges {

        private FuelRecharge recharge(String qty, String price) {
            return new FuelRecharge(null, new BigDecimal(qty), new BigDecimal(price), null, null,
                    FuelRecharge.StationName.TOTAL, VEHICLE, "LT 1", DRIVER, "John");
        }

        @Test
        @DisplayName("Constructor validates quantity, price and vehicle")
        void guards() {
            assertThrows(IllegalArgumentException.class, () -> recharge("0", "10"));
            assertThrows(IllegalArgumentException.class, () -> recharge("10", "-1"));
            assertThrows(IllegalArgumentException.class, () -> new FuelRecharge(null, BigDecimal.ONE, BigDecimal.ONE, null, null, null, null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new FuelRecharge(null, null, BigDecimal.ONE, null, null, null, VEHICLE, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new FuelRecharge(null, BigDecimal.ONE, null, null, null, null, VEHICLE, null, null, null));
        }

        @Test
        @DisplayName("Unit cost, odometer, station label and receipt rules")
        void details() {
            FuelRecharge r = recharge("40", "30000");
            assertEquals(new BigDecimal("750.00"), r.unitCost());
            assertThrows(IllegalArgumentException.class, () -> r.setOdometerKm(new BigDecimal("-1")));
            r.setOdometerKm(new BigDecimal("12000"));
            r.setStationLabel("  Total Bastos ");
            assertEquals("Total Bastos", r.getStationLabel());
            r.setStationLabel(" ");
            assertNull(r.getStationLabel());
            r.attachReceipt("https://r", "r.jpg", "image/jpeg");
            assertTrue(r.hasReceipt());
            r.setCreatedBy(MANAGER);
            r.setId(UUID.randomUUID());
            FuelRecharge copy = r.copyDetailsTo(recharge("1", "1"));
            assertEquals(new BigDecimal("12000"), copy.getOdometerKm());
            assertEquals("r.jpg", copy.getReceiptName());
            assertEquals(MANAGER, copy.getCreatedBy());
            r.attachReceipt("", "ignored", "ignored");
            assertFalse(r.hasReceipt());
            assertNull(r.getReceiptName());
            assertNull(r.getReceiptMime());
            assertNotNull(Accessors.read(r).get("getRechargeDateTime"));
        }
    }

    @Nested
    @DisplayName("Maintenance workflow")
    class MaintenanceWorkflow {

        private Maintenance maintenance() {
            return new Maintenance(null, "Oil change", BigDecimal.TEN, null, null, null, null, VEHICLE, "LT 1", DRIVER, "John");
        }

        @Test
        @DisplayName("Constructor validates subject, vehicle and cost")
        void guards() {
            assertThrows(IllegalArgumentException.class, () -> new Maintenance(null, " ", null, null, null, null, null, VEHICLE, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Maintenance(null, "s", null, null, null, null, null, null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new Maintenance(null, "s", new BigDecimal("-1"), null, null, null, null, VEHICLE, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> maintenance().updateCost(new BigDecimal("-1")));
        }

        @Test
        @DisplayName("Initial state: cancelled is refused, planned requires a date, emergency is urgent")
        void init() {
            Maintenance m = maintenance();
            assertThrows(MaintenanceWorkflowException.class, () -> m.initWorkflow(Maintenance.Status.CANCELLED, null, false, null, MANAGER, NOW));
            assertThrows(MaintenanceWorkflowException.class, () -> m.initWorkflow(Maintenance.Status.PLANNED, null, false, null, MANAGER, NOW));
            m.initWorkflow(Maintenance.Status.IN_PROGRESS, "EMERGENCY", false, null, MANAGER, NOW);
            assertTrue(m.isUrgent());
            assertEquals(NOW, m.getStartedAt());
            Maintenance done = maintenance();
            done.initWorkflow(null, "UNKNOWN", false, null, MANAGER, NOW);
            assertEquals(Maintenance.Status.COMPLETED, done.getStatus());
            assertNull(done.getMaintenanceType());
            assertEquals(NOW, done.getCompletedAt());
        }

        @Test
        @DisplayName("Requested maintenance is planned, started and completed with its final cost and report")
        void fullFlow() {
            Maintenance m = maintenance();
            m.initWorkflow(Maintenance.Status.REQUESTED, "PREVENTIVE", false, null, MANAGER, NOW);
            assertThrows(MaintenanceWorkflowException.class, () -> m.plan(null, "Garage"));
            m.plan(NOW.plusDays(1), "  Garage Central ");
            assertEquals("Garage Central", m.getLocationName());
            m.start(NOW.plusDays(1));
            m.complete(NOW.plusDays(2), new BigDecimal("50000"), " done ");
            assertEquals(Maintenance.Status.COMPLETED, m.getStatus());
            assertEquals("done", m.getReport());
            assertEquals(new BigDecimal("50000"), m.getCost());
            assertThrows(MaintenanceWorkflowException.class, () -> m.start(NOW));
            assertThrows(MaintenanceWorkflowException.class, () -> m.cancel(NOW, "x"));
        }

        @Test
        @DisplayName("Cancellation requires a reason; restore keeps persisted workflow values")
        void cancelAndRestore() {
            Maintenance m = maintenance();
            m.initWorkflow(Maintenance.Status.REQUESTED, null, false, null, MANAGER, NOW);
            assertThrows(MaintenanceWorkflowException.class, () -> m.cancel(NOW, " "));
            m.cancel(NOW, " no budget ");
            assertEquals("no budget", m.getCancelReason());
            Maintenance r = maintenance();
            r.restoreWorkflow(null, "CORRECTIVE", true, NOW, NOW, null, null, null, MANAGER);
            assertEquals(Maintenance.Status.COMPLETED, r.getStatus());
            r.addReport("rep");
            r.updateLocation(new Coordinates(1, 1), "Garage");
            r.setId(UUID.randomUUID());
            assertEquals("Garage", Accessors.read(r).get("getLocationName"));
        }
    }

    @Test
    @DisplayName("Trip exposes its full state and interruption flag")
    void tripState() {
        Trip trip = new Trip(UUID.randomUUID(), "TRP-1", VEHICLE, DRIVER, FLEET, MANAGER, Trip.Status.values()[0],
                LocalDate.of(2026, 11, 6), LocalTime.of(8, 0), "Depot", BigDecimal.ONE, BigDecimal.ONE,
                new BigDecimal("1000"), new BigDecimal("50"), null, null, null, null, null, null, null, null,
                NOW.plusHours(4), "Delivery", Instant.EPOCH, 12.5, 60, BigDecimal.TEN, BigDecimal.ONE, null, null, null);
        assertTrue(trip.getDetails().isEmpty());
        assertFalse(trip.isInterrupted());
        trip.setInterruption(NOW, null, UUID.randomUUID());
        assertTrue(trip.isInterrupted());
        trip.setInterruption(NOW, NOW.plusHours(1), null);
        assertFalse(trip.isInterrupted());
        trip.setDestination("Client", BigDecimal.ONE, BigDecimal.TEN);
        trip.setArrival(NOW, "Client gate", "ok");
        trip.setAssignmentId(UUID.randomUUID());
        trip.setStops(null);
        assertTrue(trip.getStops().isEmpty());
        trip.setId(UUID.randomUUID());
        trip.setTripCode("TRP-2");
        trip.setDriverId(DRIVER);
        trip.setStatus(Trip.Status.values()[1]);
        trip.setEndDate(LocalDate.of(2026, 11, 6));
        trip.setEndTime(LocalTime.NOON);
        trip.setReturnLocation("Depot");
        trip.setReturnKmIndex(new BigDecimal("1100"));
        trip.setReturnFuelIndex(BigDecimal.TEN);
        trip.setReturnRegisteredAt(Instant.EPOCH);
        trip.setComputedDistanceKm(new BigDecimal("100"));
        trip.setComputedFuelConsumed(BigDecimal.ONE);
        trip.setDistanceKm(100.0);
        trip.setDurationMinutes(240);
        trip.setVehicleId(VEHICLE);
        trip.setDepartureLocation("Depot");
        trip.setDepartureKmIndex(new BigDecimal("1000"));
        trip.setDepartureFuelIndex(BigDecimal.ONE);
        trip.setMissionObject("m");
        trip.setStartDate(LocalDate.of(2026, 11, 6));
        trip.setStartTime(LocalTime.of(8, 0));
        trip.setCancelReason(null);
        trip.setCancelledAt(null);
        trip.setDetails(List.of(new TripDetail(null, null, TripDetail.ItemType.CARGO, "boxes", 10, BigDecimal.ONE, 10, null, 0)));
        var values = Accessors.read(trip);
        assertEquals("TRP-2", values.get("getTripCode"));
        assertEquals("Client", values.get("getDestinationLocation"));
        assertEquals("Client gate", values.get("getArrivalLocation"));
        assertEquals(240, values.get("getDurationMinutes"));
    }

    @Test
    @DisplayName("Trip detail keeps quantities, delivery and shortage information")
    void tripDetail() {
        TripDetail d = new TripDetail(UUID.randomUUID(), UUID.randomUUID(), TripDetail.ItemType.PASSENGER, "staff", 4,
                null, 4, 3, 1);
        d.setDeliveredQuantity(3);
        d.setStopId(UUID.randomUUID());
        d.setShortageReason("one missing");
        d.setId(UUID.randomUUID());
        d.setReturnQuantity(3);
        var values = Accessors.read(d);
        assertEquals(3, values.get("getDeliveredQuantity"));
        assertEquals("one missing", values.get("getShortageReason"));
        assertEquals(4, values.get("getQuantity"));
    }
}
