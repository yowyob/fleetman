package com.yowyob.fleet.domain.exception;

import org.springframework.http.HttpStatus;

/** Équipage du trajet (second chauffeur, assistants) : codes CRW_901… */
public class TripCrewException extends DomainException {

    protected TripCrewException(String message, HttpStatus status, String code) {
        super(message, status, code);
    }

    public static TripCrewException notEditable() {
        return new TripCrewException("L'équipage ne peut être complété que sur un trajet planifié, pas encore parti.",
                HttpStatus.CONFLICT, "CRW_901");
    }

    public static TripCrewException full(int max) {
        return new TripCrewException("L'équipage est complet : au plus " + max + " équipiers en plus du chauffeur principal.",
                HttpStatus.CONFLICT, "CRW_902");
    }

    public static TripCrewException coDriverAlreadySet() {
        return new TripCrewException("Ce trajet a déjà un second chauffeur : retirez-le avant d'en désigner un autre.",
                HttpStatus.CONFLICT, "CRW_903");
    }

    public static TripCrewException invalidRole() {
        return new TripCrewException("Rôle d'équipier inconnu : CO_DRIVER (second chauffeur) ou ASSISTANT (convoyeur, aide).",
                HttpStatus.BAD_REQUEST, "CRW_904");
    }

    public static TripCrewException coDriverMustBeDriver() {
        return new TripCrewException("Le second chauffeur doit être un chauffeur de la flotte.",
                HttpStatus.BAD_REQUEST, "CRW_905");
    }

    public static TripCrewException externalIdentityRequired() {
        return new TripCrewException("Pour une personne externe, le nom et un numéro de téléphone valide sont obligatoires.",
                HttpStatus.BAD_REQUEST, "CRW_906");
    }

    public static TripCrewException otherFleet() {
        return new TripCrewException("Cet équipier n'appartient pas à la flotte du trajet.",
                HttpStatus.UNPROCESSABLE_ENTITY, "CRW_907");
    }

    public static TripCrewException alreadyOnTrip() {
        return new TripCrewException("Cette personne fait déjà partie de ce trajet (chauffeur principal ou équipier).",
                HttpStatus.CONFLICT, "CRW_908");
    }

    public static TripCrewException memberBusy(String name) {
        return new TripCrewException(name + " est déjà engagé sur ce créneau (trajet, équipage ou poste).",
                HttpStatus.CONFLICT, "CRW_909");
    }

    public static TripCrewException seatsExceeded(int needed, int seats) {
        return new TripCrewException("Places insuffisantes : " + needed + " personnes à bord (chauffeur, équipage, passagers) pour "
                + seats + " places dans le véhicule.", HttpStatus.UNPROCESSABLE_ENTITY, "CRW_910");
    }

    public static TripCrewException memberNotFound() {
        return new TripCrewException("Équipier introuvable sur ce trajet.", HttpStatus.NOT_FOUND, "CRW_911");
    }

    public static TripCrewException removalReasonRequired() {
        return new TripCrewException("Le motif est obligatoire pour retirer un équipier d'un trajet en cours.",
                HttpStatus.BAD_REQUEST, "CRW_912");
    }

    public static TripCrewException notRemovable() {
        return new TripCrewException("L'équipage d'un trajet terminé, annulé ou manqué ne peut plus être modifié.",
                HttpStatus.CONFLICT, "CRW_913");
    }

    public static TripCrewException memberNotQualified(String name, String cause) {
        return new TripCrewException(name + " ne peut pas faire partie de l'équipage : " + cause,
                HttpStatus.UNPROCESSABLE_ENTITY, "CRW_914");
    }

    public static TripCrewException memberInactive() {
        return new TripCrewException("Ce chauffeur est inactif, bloqué ou sans flotte : il ne peut pas rejoindre l'équipage.",
                HttpStatus.UNPROCESSABLE_ENTITY, "CRW_915");
    }

    public static TripCrewException departureBlocked(String name, String cause) {
        return new TripCrewException("Départ impossible, équipage à revoir (" + name + ") : " + cause
                + " Retirez cet équipier ou remplacez-le.", HttpStatus.UNPROCESSABLE_ENTITY, "CRW_916");
    }

    public static TripCrewException forbidden() {
        return new TripCrewException("Accès refusé à l'équipage de ce trajet.", HttpStatus.FORBIDDEN, "CRW_917");
    }

    public static TripCrewException tooManyTrips(int max) {
        return new TripCrewException("Trop de trajets demandés à la fois (au plus " + max + ").",
                HttpStatus.BAD_REQUEST, "CRW_918");
    }

    public static TripCrewException driverNotFound() {
        return new TripCrewException("Chauffeur introuvable.", HttpStatus.NOT_FOUND, "CRW_919");
    }
}
