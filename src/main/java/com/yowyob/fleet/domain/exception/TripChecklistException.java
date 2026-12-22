package com.yowyob.fleet.domain.exception;

import org.springframework.http.HttpStatus;

/** Check-list avant départ (codes CHK_501..). */
public class TripChecklistException extends DomainException {

    private TripChecklistException(String message, HttpStatus status, String code) {
        super(message, status, code);
    }

    public static TripChecklistException notOpenYet(String opensAt) {
        return new TripChecklistException(
                "La check-list ne peut être remplie qu'à partir de 12 h avant le départ prévu (le " + opensAt + ").",
                HttpStatus.CONFLICT, "CHK_501");
    }

    public static TripChecklistException tripNotScheduled() {
        return new TripChecklistException(
                "La check-list ne se remplit, ne se décide et ne se contourne que sur un trajet planifié, avant son départ.",
                HttpStatus.CONFLICT, "CHK_502");
    }

    public static TripChecklistException invalidAnswers(String detail) {
        return new TripChecklistException("Check-list incomplète ou invalide : " + detail, HttpStatus.BAD_REQUEST, "CHK_503");
    }

    public static TripChecklistException commentRequired(String item) {
        return new TripChecklistException(
                "Un défaut doit être décrit par un commentaire (point « " + item + " »).", HttpStatus.BAD_REQUEST, "CHK_504");
    }

    public static TripChecklistException photoRequired(String item) {
        return new TripChecklistException(
                "Un défaut grave exige une photo (point « " + item + " »).", HttpStatus.BAD_REQUEST, "CHK_505");
    }

    public static TripChecklistException missing() {
        return new TripChecklistException(
                "Départ impossible : la check-list avant départ n'a pas été remplie pour ce véhicule. "
                        + "Le chauffeur doit la remplir, ou le gestionnaire la saisir à sa place ou accorder un départ sans check-list motivé.",
                HttpStatus.CONFLICT, "CHK_506");
    }

    public static TripChecklistException majorDefectPending() {
        return new TripChecklistException(
                "Départ impossible : la check-list signale un défaut grave qui attend la décision du gestionnaire.",
                HttpStatus.CONFLICT, "CHK_507");
    }

    public static TripChecklistException vehicleImmobilized() {
        return new TripChecklistException(
                "Départ impossible : le véhicule a été immobilisé après la check-list. Changez le véhicule du trajet.",
                HttpStatus.CONFLICT, "CHK_508");
    }

    public static TripChecklistException noDecisionExpected() {
        return new TripChecklistException(
                "Aucune décision attendue : la check-list valable de ce trajet ne signale pas de défaut grave en attente.",
                HttpStatus.CONFLICT, "CHK_509");
    }

    public static TripChecklistException reasonRequired() {
        return new TripChecklistException(
                "Un motif est obligatoire (3 à 500 caractères).", HttpStatus.BAD_REQUEST, "CHK_510");
    }

    public static TripChecklistException waiverNotApplicable() {
        return new TripChecklistException(
                "Contournement inutile : une check-list valable existe déjà pour ce trajet (un défaut grave se traite par une décision).",
                HttpStatus.CONFLICT, "CHK_511");
    }

    public static TripChecklistException notFound() {
        return new TripChecklistException("Aucune check-list pour ce trajet.", HttpStatus.NOT_FOUND, "CHK_512");
    }

    public static TripChecklistException cannotImmobilize(String why) {
        return new TripChecklistException("Immobilisation impossible : " + why + ".", HttpStatus.CONFLICT, "CHK_513");
    }

    public static TripChecklistException forbidden() {
        return new TripChecklistException(
                "Seuls le chauffeur du trajet et les gestionnaires de sa flotte accèdent à sa check-list.",
                HttpStatus.FORBIDDEN, "CHK_514");
    }

    public static TripChecklistException invalidFilledAt() {
        return new TripChecklistException(
                "Heure de remplissage invalide : elle doit être comprise entre l'ouverture de la check-list et maintenant.",
                HttpStatus.BAD_REQUEST, "CHK_515");
    }

    public static TripChecklistException invalidDecision() {
        return new TripChecklistException(
                "Décision inconnue : AUTHORIZED (départ autorisé) ou VEHICLE_IMMOBILIZED (véhicule immobilisé).",
                HttpStatus.BAD_REQUEST, "CHK_516");
    }
}
