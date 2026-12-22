package com.yowyob.fleet.domain.exception;

import org.springframework.http.HttpStatus;

/** Erreurs de l'opération setMissionReferences de l'API d'intégration (codes INT_301 et suivants). */
public final class MissionReferenceErrors {

    private MissionReferenceErrors() {
    }

    /** Corps absent ou référence invalide ({@code field} nomme le champ fautif, ex. references[2].id). */
    public static IntegrationException invalidReference(String field, String problem) {
        return new IntegrationException("Référence invalide, champ « " + field + " » : " + problem + ".",
                HttpStatus.BAD_REQUEST, "INT_301");
    }

    public static IntegrationException tooManyReferences(int max) {
        return new IntegrationException("Trop de références : " + max + " au plus par mission et par application.",
                HttpStatus.BAD_REQUEST, "INT_302");
    }

    /** La mission est terminée, annulée ou manquée : ses références ne changent plus. */
    public static IntegrationException missionClosed(String status) {
        return new IntegrationException("Les références de cette mission ne peuvent plus être modifiées (mission "
                + label(status) + ").", HttpStatus.CONFLICT, "INT_303");
    }

    private static String label(String status) {
        return switch (status == null ? "" : status) {
            case "COMPLETED" -> "terminée";
            case "CANCELLED" -> "annulée";
            case "MISSED" -> "manquée";
            default -> "close";
        };
    }
}
