package com.yowyob.fleet.application.service.integration.assignment;

import com.yowyob.fleet.domain.exception.IntegrationException;
import org.springframework.http.HttpStatus;

import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Erreurs des demandes d'affectation côté application cliente (codes INT_101 et suivants).
 * Les créneaux inversés gardent INT_006, une demande inconnue INT_005 (communs à l'API d'intégration).
 */
public final class AssignmentRequestErrors {

    private AssignmentRequestErrors() {
    }

    /** INT_101 (409) : la référence externe est déjà utilisée par cette application. */
    public static IntegrationException duplicateExternalRef(String externalRef, UUID existingId) {
        return new IntegrationException("Votre application a déjà envoyé une demande avec la référence « " + externalRef
                + " » : demande " + existingId + ".", HttpStatus.CONFLICT, "INT_101");
    }

    /** INT_102 (400) : champs absents ou invalides, chacun nommé dans le détail. */
    public static IntegrationException invalid(Map<String, String> fields) {
        String detail = fields.entrySet().stream()
                .map(e -> e.getKey() + " : " + e.getValue())
                .collect(Collectors.joining(" ; "));
        return new IntegrationException("Demande d'affectation invalide. " + detail + ".", HttpStatus.BAD_REQUEST, "INT_102");
    }

    /** INT_103 (422) : le créneau doit commencer dans le futur. */
    public static IntegrationException slotInPast() {
        return new IntegrationException("Le créneau demandé doit commencer dans le futur (« from » est déjà passé).",
                HttpStatus.UNPROCESSABLE_ENTITY, "INT_103");
    }

    /** INT_104 (422) : échéance de la demande déjà passée ou postérieure au début du créneau. */
    public static IntegrationException invalidExpiry(String reason) {
        return new IntegrationException("Échéance « expiresAt » invalide : " + reason, HttpStatus.UNPROCESSABLE_ENTITY, "INT_104");
    }

    /** INT_105 (422) : le véhicule préféré n'appartient pas à la flotte demandée. */
    public static IntegrationException vehicleNotInFleet() {
        return new IntegrationException("Le véhicule demandé n'appartient pas à la flotte de la demande.",
                HttpStatus.UNPROCESSABLE_ENTITY, "INT_105");
    }

    /** INT_106 (422) : le chauffeur préféré n'appartient pas à la flotte demandée. */
    public static IntegrationException driverNotInFleet() {
        return new IntegrationException("Le chauffeur demandé n'appartient pas à la flotte de la demande.",
                HttpStatus.UNPROCESSABLE_ENTITY, "INT_106");
    }

    /** INT_107 (409) : la demande est déjà close (refusée, expirée ou annulée). */
    public static IntegrationException notCancellable(String status) {
        return new IntegrationException("Cette demande ne peut plus être annulée : elle est " + statusLabel(status) + ".",
                HttpStatus.CONFLICT, "INT_107");
    }

    /** INT_108 (409) : la mission issue de la demande est déjà partie (ou close). */
    public static IntegrationException missionAlreadyStarted(String tripStatus) {
        return new IntegrationException("La mission issue de cette demande ne peut plus être annulée (état " + tripStatus
                + ") : seule une mission pas encore partie peut l'être.", HttpStatus.CONFLICT, "INT_108");
    }

    /** TRP_013 (409), même code que le planning : véhicule non engageable sur le créneau. */
    public static IntegrationException vehicleUnavailable() {
        return new IntegrationException("Le véhicule demandé n'est pas disponible sur ce créneau (déjà engagé, indisponible, "
                + "non conforme ou incompatible avec le chauffeur demandé).", HttpStatus.CONFLICT, "TRP_013");
    }

    /** TRP_014 (409), même code que le planning : chauffeur non engageable sur le créneau. */
    public static IntegrationException driverUnavailable() {
        return new IntegrationException("Le chauffeur demandé n'est pas disponible sur ce créneau (déjà engagé, absent, "
                + "dossier ou permis non valide).", HttpStatus.CONFLICT, "TRP_014");
    }

    static String statusLabel(String status) {
        return switch (status == null ? "" : status) {
            case "REFUSED" -> "refusée";
            case "EXPIRED" -> "expirée";
            case "CANCELLED" -> "déjà annulée";
            case "ACCEPTED" -> "acceptée";
            default -> "en attente";
        };
    }
}
