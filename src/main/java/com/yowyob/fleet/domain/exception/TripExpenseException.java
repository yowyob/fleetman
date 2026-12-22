package com.yowyob.fleet.domain.exception;

import org.springframework.http.HttpStatus;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * Exceptions métier des frais rattachés au trajet (codes TEX_701 à TEX_709).
 */
public class TripExpenseException extends DomainException {

    private static final DateTimeFormatter FR = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");

    protected TripExpenseException(String message, HttpStatus status, String businessCode) {
        super(message, status, businessCode);
    }

    public static TripExpenseException tripNotFound(UUID tripId) {
        return new TripExpenseException("Trajet introuvable (ID: " + tripId + ").", HttpStatus.NOT_FOUND, "TEX_701");
    }

    public static TripExpenseException tripNotStarted() {
        return new TripExpenseException(
                "Ce trajet n'a pas encore démarré : un frais ne peut être rattaché qu'à un trajet parti, arrivé ou terminé.",
                HttpStatus.UNPROCESSABLE_ENTITY, "TEX_702");
    }

    public static TripExpenseException tripClosedStatus(String status) {
        return new TripExpenseException(
                "Ce trajet est " + ("CANCELLED".equals(status) ? "annulé" : "manqué")
                        + " : aucun frais ne peut lui être rattaché.",
                HttpStatus.UNPROCESSABLE_ENTITY, "TEX_703");
    }

    public static TripExpenseException declarationPeriodOver(LocalDateTime until) {
        return new TripExpenseException(
                "Le délai de déclaration des frais de ce trajet est dépassé (48 h après la fin, jusqu'au "
                        + FR.format(until) + ").",
                HttpStatus.UNPROCESSABLE_ENTITY, "TEX_704");
    }

    public static TripExpenseException dateOutsideTrip(LocalDateTime from, LocalDateTime to) {
        return new TripExpenseException(
                "La date du frais doit être comprise entre le départ du trajet (" + FR.format(from) + ") et "
                        + FR.format(to) + ".",
                HttpStatus.UNPROCESSABLE_ENTITY, "TEX_705");
    }

    public static TripExpenseException vehicleMismatch() {
        return new TripExpenseException(
                "Le véhicule du frais n'est pas celui du trajet.", HttpStatus.UNPROCESSABLE_ENTITY, "TEX_706");
    }

    public static TripExpenseException fleetMismatch() {
        return new TripExpenseException(
                "Le véhicule du frais n'appartient pas à la flotte du trajet.", HttpStatus.UNPROCESSABLE_ENTITY, "TEX_707");
    }

    public static TripExpenseException forbidden() {
        return new TripExpenseException(
                "Seul le chauffeur du trajet ou un gestionnaire de sa flotte peut déclarer ou consulter ses frais.",
                HttpStatus.FORBIDDEN, "TEX_708");
    }

    public static TripExpenseException automaticType() {
        return new TripExpenseException(
                "Les frais de carburant, de maintenance et d'incident sont créés depuis leur opération (plein, "
                        + "maintenance, incident) et rattachés automatiquement au trajet.",
                HttpStatus.BAD_REQUEST, "TEX_709");
    }
}
