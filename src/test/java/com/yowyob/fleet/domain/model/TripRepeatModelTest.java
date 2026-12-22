package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.exception.TripRepeatException;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase.CreateTripCommand;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Trame d'un trajet (dupliquer, modèles) et dates d'une répétition. */
public class TripRepeatModelTest {

    static final UUID VEHICLE = UUID.randomUUID();
    static final UUID DRIVER = UUID.randomUUID();
    static final UUID FLEET = UUID.randomUUID();

    /** Trajet terminé 08:00 → 14:30 avec deux arrêts (09:15 et sans heure) et deux lignes. */
    public static Trip completedTrip() {
        UUID s1 = UUID.randomUUID();
        UUID s2 = UUID.randomUUID();
        LocalDate day = LocalDate.of(2026, 11, 2);
        TripDetail line1 = new TripDetail(UUID.randomUUID(), null, TripDetail.ItemType.CARGO, "Sacs de riz", 40,
                new BigDecimal("2000"), 40, 38, 0);
        line1.setStopId(s1);
        line1.setDeliveredQuantity(38);
        TripDetail line2 = new TripDetail(UUID.randomUUID(), null, TripDetail.ItemType.PASSENGER, "Passagers", 3,
                null, 3, 3, 1);
        line2.setStopId(s2);
        Trip trip = new Trip(UUID.randomUUID(), "TRJ-2026-0042", VEHICLE, DRIVER, FLEET, UUID.randomUUID(),
                Trip.Status.COMPLETED, day, LocalTime.of(8, 0), "Dépôt Mvan", new BigDecimal("3.8"),
                new BigDecimal("11.5"), new BigDecimal("87200"), new BigDecimal("60"), day, LocalTime.of(15, 0),
                "Dépôt Mvan", null, null, new BigDecimal("87410"), new BigDecimal("30"), Instant.now(),
                LocalDateTime.of(day, LocalTime.of(14, 30)), "Livraison hebdomadaire", Instant.now(), 210.0, 420,
                new BigDecimal("210"), new BigDecimal("30"), null, null, new ArrayList<>(List.of(line1, line2)));
        trip.setStops(List.of(
                new TripStop(s1, trip.getId(), 1, "DELIVERY", "Marché Mokolo", null, null, "M. Abena", "+237 690000000",
                        "Quai 3", LocalDateTime.of(day, LocalTime.of(9, 15)), "COMPLETED",
                        LocalDateTime.of(day, LocalTime.of(9, 20)), LocalDateTime.of(day, LocalTime.of(9, 40)),
                        "Abena", "/files/proof.png", "RAS", null, null, 5L, "ON_TIME"),
                new TripStop(s2, trip.getId(), 2, "PICKUP", "Gare Mvan", null, null, null, null, null, null,
                        "FAILED", null, null, null, null, null, "ABSENT", null, null, null)));
        return trip;
    }

    @Test
    @DisplayName("La trame garde lieu, objet, arrêts, contacts, manifeste et ressources ; jamais relevés ni exécution")
    void blueprintKeepsPlanOnly() {
        TripBlueprint bp = TripBlueprint.fromTrip(completedTrip());

        assertThat(bp.departureLocation()).isEqualTo("Dépôt Mvan");
        assertThat(bp.missionObject()).isEqualTo("Livraison hebdomadaire");
        assertThat(bp.durationMinutes()).isEqualTo(390);
        assertThat(bp.vehicleId()).isEqualTo(VEHICLE);
        assertThat(bp.driverId()).isEqualTo(DRIVER);
        assertThat(bp.stops()).hasSize(2);
        assertThat(bp.stops().get(0).contactName()).isEqualTo("M. Abena");
        assertThat(bp.stops().get(0).instructions()).isEqualTo("Quai 3");
        assertThat(bp.stops().get(0).offsetMinutes()).isEqualTo(75L);
        assertThat(bp.stops().get(1).offsetMinutes()).isNull();
        assertThat(bp.details()).extracting(TripBlueprint.Line::stopIndex).containsExactly(0, 1);
        assertThat(bp.details().get(0).quantity()).isEqualTo(40);
    }

    @Test
    @DisplayName("La commande créée à une autre date décale le créneau et les heures prévues, sans relevés")
    void commandShiftsSlotAndOffsets() {
        TripBlueprint bp = TripBlueprint.fromTrip(completedTrip());
        UUID manager = UUID.randomUUID();
        CreateTripCommand cmd = bp.toCommand(LocalDate.of(2026, 12, 7), LocalTime.of(6, 30), manager, FLEET,
                VEHICLE, DRIVER);

        assertThat(cmd.startDate()).isEqualTo(LocalDate.of(2026, 12, 7));
        assertThat(cmd.startTime()).isEqualTo(LocalTime.of(6, 30));
        assertThat(cmd.scheduledReturnDatetime()).isEqualTo(LocalDateTime.of(2026, 12, 7, 13, 0));
        assertThat(cmd.stops().get(0).plannedArrival()).isEqualTo(LocalDateTime.of(2026, 12, 7, 7, 45));
        assertThat(cmd.stops().get(1).plannedArrival()).isNull();
        assertThat(cmd.departureKmIndex()).isNull();
        assertThat(cmd.departureFuelIndex()).isNull();
        assertThat(cmd.details().get(0).departureQuantity()).isEqualTo(40);
        assertThat(cmd.destinationLocation()).isEqualTo("Gare Mvan");
        assertThat(cmd.managerId()).isEqualTo(manager);
        // Le plan obtenu respecte les règles d'une tournée.
        TripStopRules.validatePlan(cmd.stops(), LocalDateTime.of(cmd.startDate(), cmd.startTime()),
                cmd.scheduledReturnDatetime());
    }

    @Test
    @DisplayName("Sans heure donnée, l'heure d'origine est reprise")
    void defaultTimeIsOriginal() {
        TripBlueprint bp = TripBlueprint.fromTrip(completedTrip());
        CreateTripCommand cmd = bp.toCommand(LocalDate.of(2026, 12, 7), null, null, FLEET, VEHICLE, DRIVER);
        assertThat(cmd.startTime()).isEqualTo(LocalTime.of(8, 0));
    }

    @Test
    @DisplayName("Un ancien trajet sans arrêts reprend sa destination comme arrêt unique")
    void legacyDestinationBecomesStop() {
        Trip trip = completedTrip();
        trip.setStops(List.of());
        trip.getDetails().forEach(d -> d.setStopId(null));
        trip.setDestination("Bafoussam", null, null);
        TripBlueprint bp = TripBlueprint.fromTrip(trip);
        assertThat(bp.stops()).singleElement().extracting(TripBlueprint.Stop::location).isEqualTo("Bafoussam");
        assertThat(bp.details()).extracting(TripBlueprint.Line::stopIndex).containsOnly(0);
    }

    // ── Dates ────────────────────────────────────────────────────────────────

    @Test
    void explicitDatesAreSortedAndDeduplicated() {
        LocalDate a = LocalDate.of(2026, 12, 3);
        LocalDate b = LocalDate.of(2026, 12, 1);
        assertThat(TripRecurrence.expand(List.of(a, b, a), null, null, null, null)).containsExactly(b, a);
    }

    @Test
    void weekdaysSkipWeekEnd() {
        // 30/11/2026 est un lundi.
        List<LocalDate> dates = TripRecurrence.expand(null, TripRecurrence.Rule.WEEKDAYS, null,
                LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 6));
        assertThat(dates).hasSize(5).allMatch(d -> d.getDayOfWeek().getValue() <= 5);
    }

    @Test
    void chosenDaysOfWeek() {
        List<LocalDate> dates = TripRecurrence.expand(null, TripRecurrence.Rule.DAYS_OF_WEEK,
                EnumSet.of(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY), LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 13));
        assertThat(dates).containsExactly(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 3),
                LocalDate.of(2026, 12, 8), LocalDate.of(2026, 12, 10));
    }

    @Test
    void atMost31Occurrences() {
        assertThatThrownBy(() -> TripRecurrence.expand(null, TripRecurrence.Rule.DAILY, null,
                LocalDate.of(2026, 12, 1), LocalDate.of(2027, 1, 1)))
                .isInstanceOf(TripRepeatException.class)
                .extracting("businessCode").isEqualTo("REC_806");
        assertThat(TripRecurrence.expand(null, TripRecurrence.Rule.DAILY, null,
                LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31))).hasSize(31);
    }

    @Test
    void atMost92Days() {
        assertThatThrownBy(() -> TripRecurrence.expand(List.of(LocalDate.of(2026, 12, 1), LocalDate.of(2027, 3, 15)),
                null, null, null, null))
                .extracting("businessCode").isEqualTo("REC_807");
        assertThatThrownBy(() -> TripRecurrence.expand(null, TripRecurrence.Rule.DAYS_OF_WEEK, EnumSet.of(DayOfWeek.MONDAY),
                LocalDate.of(2026, 12, 1), LocalDate.of(2027, 6, 1)))
                .extracting("businessCode").isEqualTo("REC_807");
    }

    @Test
    void datesOrRuleNotBothNorNone() {
        assertThatThrownBy(() -> TripRecurrence.expand(List.of(LocalDate.of(2026, 12, 1)), TripRecurrence.Rule.DAILY,
                null, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 2))).extracting("businessCode").isEqualTo("REC_805");
        assertThatThrownBy(() -> TripRecurrence.expand(List.of(), null, null, null, null))
                .extracting("businessCode").isEqualTo("REC_805");
        assertThatThrownBy(() -> TripRecurrence.expand(null, TripRecurrence.Rule.DAILY, null, LocalDate.of(2026, 12, 1), null))
                .extracting("businessCode").isEqualTo("REC_805");
        assertThatThrownBy(() -> TripRecurrence.expand(null, TripRecurrence.Rule.DAYS_OF_WEEK, null,
                LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 9))).extracting("businessCode").isEqualTo("REC_805");
    }
}
