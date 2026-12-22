package com.yowyob.fleet.domain.exception;

import org.springframework.http.HttpStatus;

/** Trajets répétés : duplication, répétition sur plusieurs dates, séries et modèles (codes REC_801 et suivants). */
public class TripRepeatException extends DomainException {

    protected TripRepeatException(String message, HttpStatus status, String businessCode) {
        super(message, status, businessCode);
    }

    public static TripRepeatException templateNotFound() {
        return new TripRepeatException("Modèle de trajet introuvable.", HttpStatus.NOT_FOUND, "REC_801");
    }

    public static TripRepeatException invalidName() {
        return new TripRepeatException("Le nom du modèle est obligatoire (80 caractères au plus).",
                HttpStatus.BAD_REQUEST, "REC_802");
    }

    public static TripRepeatException duplicateName() {
        return new TripRepeatException("Un modèle porte déjà ce nom dans cette flotte.", HttpStatus.CONFLICT, "REC_803");
    }

    /** L'admin lit les modèles ; seuls les gestionnaires de la flotte les créent, renomment ou suppriment. */
    public static TripRepeatException managersOnly() {
        return new TripRepeatException("Seul un gestionnaire de la flotte peut modifier ses modèles de trajet.",
                HttpStatus.FORBIDDEN, "REC_804");
    }

    public static TripRepeatException invalidRequest(String detail) {
        return new TripRepeatException(detail, HttpStatus.BAD_REQUEST, "REC_805");
    }

    public static TripRepeatException tooManyOccurrences(int max) {
        return new TripRepeatException("Une répétition compte au plus " + max + " dates.", HttpStatus.BAD_REQUEST, "REC_806");
    }

    public static TripRepeatException spanTooLong(int maxDays) {
        return new TripRepeatException("Une répétition s'étend sur " + maxDays + " jours au plus.",
                HttpStatus.BAD_REQUEST, "REC_807");
    }

    /** La création d'un trajet exige un véhicule et un chauffeur : ils sont toujours repris. */
    public static TripRepeatException resourcesRequired() {
        return new TripRepeatException("Un trajet exige un véhicule et un chauffeur : la répétition garde ceux du trajet "
                + "d'origine (une date où ils ne sont pas libres est refusée).", HttpStatus.BAD_REQUEST, "REC_808");
    }

    public static TripRepeatException reasonRequired() {
        return new TripRepeatException("Le motif de l'annulation est obligatoire.", HttpStatus.BAD_REQUEST, "REC_809");
    }

    public static TripRepeatException seriesNotFound() {
        return new TripRepeatException("Série de trajets introuvable.", HttpStatus.NOT_FOUND, "REC_810");
    }

    /** Motif d'une occurrence refusée (rapport de répétition) : date déjà passée. */
    public static TripRepeatException dateInPast() {
        return new TripRepeatException("Date et heure déjà passées.", HttpStatus.BAD_REQUEST, "REC_811");
    }

    public static TripRepeatException emptyPlan() {
        return new TripRepeatException("Ce trajet n'a ni arrêt ni destination : il ne peut pas servir de trame.",
                HttpStatus.CONFLICT, "REC_812");
    }

    public static TripRepeatException tooManyTemplates(int max) {
        return new TripRepeatException("Une flotte compte au plus " + max + " modèles de trajet.",
                HttpStatus.CONFLICT, "REC_813");
    }
}
