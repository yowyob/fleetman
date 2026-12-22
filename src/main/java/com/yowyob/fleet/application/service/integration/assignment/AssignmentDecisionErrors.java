package com.yowyob.fleet.application.service.integration.assignment;

import com.yowyob.fleet.domain.exception.IntegrationException;
import org.springframework.http.HttpStatus;

/**
 * Erreurs de la décision du gestionnaire sur les demandes d'affectation (codes ASG_2xx stables).
 * Les refus des règles de trajet (TRP_xxx, etc.) remontent tels quels, sans passer par ici.
 */
public final class AssignmentDecisionErrors {

    private AssignmentDecisionErrors() {
    }

    public static IntegrationException notFound() {
        return new IntegrationException("Demande d'affectation introuvable.", HttpStatus.NOT_FOUND, "ASG_201");
    }

    public static IntegrationException outsideScope() {
        return new IntegrationException("Cette demande d'affectation concerne une flotte que vous ne gérez pas.",
                HttpStatus.FORBIDDEN, "ASG_202");
    }

    public static IntegrationException notPending(String status) {
        return new IntegrationException("Cette demande n'est plus en attente (statut : " + label(status) + ").",
                HttpStatus.CONFLICT, "ASG_203");
    }

    public static IntegrationException expired() {
        return new IntegrationException("Cette demande a expiré : elle ne peut plus être acceptée ni refusée.",
                HttpStatus.CONFLICT, "ASG_204");
    }

    public static IntegrationException crewRequired() {
        return new IntegrationException("Choisissez un véhicule et un chauffeur pour accepter la demande.",
                HttpStatus.BAD_REQUEST, "ASG_205");
    }

    public static IntegrationException reasonRequired() {
        return new IntegrationException("Le motif du refus est obligatoire (500 caractères au plus).",
                HttpStatus.BAD_REQUEST, "ASG_206");
    }

    public static IntegrationException invalidRefusalCode() {
        return new IntegrationException(
                "Code de refus invalide : lettres majuscules, chiffres et « _ », 30 caractères au plus.",
                HttpStatus.BAD_REQUEST, "ASG_207");
    }

    public static IntegrationException unreadableMission() {
        return new IntegrationException("La mission décrite par cette demande est illisible : elle ne peut pas être acceptée.",
                HttpStatus.UNPROCESSABLE_CONTENT, "ASG_208");
    }

    public static IntegrationException invalidStatus(String status) {
        return new IntegrationException("Statut inconnu : " + status
                + " (PENDING, ACCEPTED, REFUSED, EXPIRED ou CANCELLED).", HttpStatus.BAD_REQUEST, "ASG_209");
    }

    static String label(String status) {
        if (status == null) return "inconnu";
        return switch (status) {
            case "PENDING" -> "en attente";
            case "ACCEPTED" -> "acceptée";
            case "REFUSED" -> "refusée";
            case "EXPIRED" -> "expirée";
            case "CANCELLED" -> "annulée par l'application cliente";
            default -> status;
        };
    }
}
