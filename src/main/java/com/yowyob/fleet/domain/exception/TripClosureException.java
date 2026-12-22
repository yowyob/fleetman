package com.yowyob.fleet.domain.exception;

import java.math.BigDecimal;
import org.springframework.http.HttpStatus;

/** Clôture du trajet en deux temps : déclaration du retour par le chauffeur, validation par le gestionnaire (CLO_6xx). */
public class TripClosureException extends DomainException {

    protected TripClosureException(String message, HttpStatus status, String businessCode) {
        super(message, status, businessCode);
    }

    private static String num(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    public static TripClosureException notDeclarable() {
        return new TripClosureException(
            "Seul un trajet parti ou arrivé à destination peut faire l'objet d'une déclaration de retour.",
            HttpStatus.UNPROCESSABLE_ENTITY, "CLO_601");
    }

    public static TripClosureException notTripDriver() {
        return new TripClosureException(
            "Seul le chauffeur du trajet peut déclarer son retour.",
            HttpStatus.FORBIDDEN, "CLO_602");
    }

    public static TripClosureException dashboardPhotoRequired() {
        return new TripClosureException(
            "La photo du tableau de bord (kilométrage et jauge) est obligatoire.",
            HttpStatus.BAD_REQUEST, "CLO_603");
    }

    public static TripClosureException kmBelowDeparture(BigDecimal departureKm) {
        return new TripClosureException(
            "L'index kilométrique de retour est inférieur à l'index de départ (" + num(departureKm) + " km).",
            HttpStatus.UNPROCESSABLE_ENTITY, "CLO_604");
    }

    public static TripClosureException kmBelowOdometer(BigDecimal odometer) {
        return new TripClosureException(
            "L'index kilométrique de retour est inférieur au dernier relevé du compteur (" + num(odometer) + " km).",
            HttpStatus.UNPROCESSABLE_ENTITY, "CLO_605");
    }

    public static TripClosureException fuelExceedsTank(BigDecimal capacity) {
        return new TripClosureException(
            "L'index carburant de retour dépasse la capacité du réservoir (" + num(capacity) + " L).",
            HttpStatus.UNPROCESSABLE_ENTITY, "CLO_606");
    }

    public static TripClosureException noPendingDeclaration() {
        return new TripClosureException(
            "Aucun retour déclaré en attente de validation pour ce trajet.",
            HttpStatus.UNPROCESSABLE_ENTITY, "CLO_607");
    }

    public static TripClosureException reasonRequired() {
        return new TripClosureException(
            "Le motif est obligatoire.",
            HttpStatus.BAD_REQUEST, "CLO_608");
    }

    public static TripClosureException invalidReturnQuantity(int loaded) {
        return new TripClosureException(
            "Quantité rapportée invalide : elle doit être comprise entre 0 et " + loaded + ".",
            HttpStatus.BAD_REQUEST, "CLO_609");
    }

    public static TripClosureException alreadyDeclared() {
        return new TripClosureException(
            "Le retour est déjà déclaré et attend la validation du gestionnaire.",
            HttpStatus.CONFLICT, "CLO_610");
    }

    public static TripClosureException readingsRequired() {
        return new TripClosureException(
            "Les index kilométrique et carburant de retour sont obligatoires.",
            HttpStatus.BAD_REQUEST, "CLO_611");
    }

    public static TripClosureException detailNotInTrip() {
        return new TripClosureException(
            "Cette ligne du manifeste n'appartient pas à ce trajet.",
            HttpStatus.BAD_REQUEST, "CLO_612");
    }

    public static TripClosureException nothingCorrected() {
        return new TripClosureException(
            "Aucune valeur corrigée : validez le retour tel quel ou modifiez au moins une valeur.",
            HttpStatus.BAD_REQUEST, "CLO_613");
    }

    public static TripClosureException returnBeforeDeparture() {
        return new TripClosureException(
            "L'heure de retour ne peut pas précéder le départ ni être dans le futur.",
            HttpStatus.UNPROCESSABLE_ENTITY, "CLO_614");
    }
}
