package com.yowyob.fleet.domain.exception;

import org.springframework.http.HttpStatus;

import java.util.UUID;

/** Géofencing (zones des flottes, suivi par l'API Geofence, alertes) : codes GEO_001… */
public class GeofenceException extends DomainException {

    protected GeofenceException(String message, HttpStatus status, String code) {
        super(message, status, code);
    }

    public static GeofenceException zoneNotFound(UUID id) {
        return new GeofenceException("Zone introuvable (ID: " + id + ").", HttpStatus.NOT_FOUND, "GEO_001");
    }

    public static GeofenceException invalidZone(String reason) {
        return new GeofenceException("Zone invalide : " + reason, HttpStatus.BAD_REQUEST, "GEO_002");
    }

    public static GeofenceException nameTaken(String name) {
        return new GeofenceException("Une zone « " + name + " » existe déjà dans cette flotte : choisissez un autre nom.",
                HttpStatus.CONFLICT, "GEO_003");
    }

    public static GeofenceException alertNotFound(UUID id) {
        return new GeofenceException("Alerte introuvable (ID: " + id + ").", HttpStatus.NOT_FOUND, "GEO_004");
    }

    public static GeofenceException disabled() {
        return new GeofenceException("Le suivi Geofence n'est pas activé sur ce serveur.", HttpStatus.SERVICE_UNAVAILABLE, "GEO_005");
    }

    public static GeofenceException remoteFailure(String details) {
        return new GeofenceException("Le service Geofence n'a pas répondu correctement : " + details,
                HttpStatus.BAD_GATEWAY, "GEO_006");
    }

    public static GeofenceException badSignature() {
        return new GeofenceException("Signature du webhook Geofence invalide.", HttpStatus.UNAUTHORIZED, "GEO_007");
    }
}
