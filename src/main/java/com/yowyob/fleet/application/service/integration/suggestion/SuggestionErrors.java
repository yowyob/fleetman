package com.yowyob.fleet.application.service.integration.suggestion;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.IntegrationException;
import org.springframework.http.HttpStatus;

/**
 * Erreurs des suggestions de réaffectation. Côté application cliente : {@link IntegrationException}
 * (codes INT_401 et suivants). Côté gestionnaire : {@link SuggestionException} (codes SUG_401 et suivants).
 */
public final class SuggestionErrors {

    private SuggestionErrors() {}

    /** Erreur de revue d'une suggestion par le gestionnaire (codes SUG_xxx). */
    public static class SuggestionException extends DomainException {
        public SuggestionException(String message, HttpStatus status, String code) {
            super(message, status, code);
        }
    }

    // ── Application cliente (INT_4xx) ────────────────────────────────────────

    public static IntegrationException missionRequired() {
        return new IntegrationException("missionId : obligatoire.", HttpStatus.BAD_REQUEST, "INT_401");
    }

    public static IntegrationException targetRequired() {
        return new IntegrationException("Indiquez au moins suggestedVehicleId ou suggestedDriverId.",
                HttpStatus.BAD_REQUEST, "INT_402");
    }

    public static IntegrationException invalidReason() {
        return new IntegrationException("reason : obligatoire, 1000 caractères au plus.", HttpStatus.BAD_REQUEST, "INT_403");
    }

    public static IntegrationException invalidConfidence() {
        return new IntegrationException("confidence : nombre entre 0 et 1.", HttpStatus.BAD_REQUEST, "INT_404");
    }

    public static IntegrationException expiryInPast() {
        return new IntegrationException("expiresAt : doit être dans le futur.", HttpStatus.BAD_REQUEST, "INT_405");
    }

    public static IntegrationException nothingChanges() {
        return new IntegrationException(
                "La suggestion reprend le véhicule et le chauffeur déjà prévus pour cette mission : rien ne changerait.",
                HttpStatus.UNPROCESSABLE_ENTITY, "INT_406");
    }

    public static IntegrationException suggestionNotFound() {
        return new IntegrationException("Suggestion introuvable.", HttpStatus.NOT_FOUND, "INT_407");
    }

    // ── Gestionnaire (SUG_4xx) ───────────────────────────────────────────────

    public static SuggestionException notFound() {
        return new SuggestionException("Suggestion de réaffectation introuvable.", HttpStatus.NOT_FOUND, "SUG_401");
    }

    public static SuggestionException forbidden() {
        return new SuggestionException("Cette suggestion concerne une flotte hors de votre périmètre.",
                HttpStatus.FORBIDDEN, "SUG_402");
    }

    public static SuggestionException notPending(String status) {
        return new SuggestionException("Cette suggestion n'attend plus de décision (statut " + status + ").",
                HttpStatus.CONFLICT, "SUG_403");
    }

    public static SuggestionException expired() {
        return new SuggestionException("Cette suggestion a expiré : elle ne peut plus être appliquée.",
                HttpStatus.CONFLICT, "SUG_404");
    }

    public static SuggestionException invalidStatus(String status) {
        return new SuggestionException("Statut inconnu : « " + status + " ». Valeurs : REJECTED_BY_RULES, "
                + "PENDING_DECISION, APPLIED, DISMISSED, EXPIRED.", HttpStatus.BAD_REQUEST, "SUG_405");
    }

    public static SuggestionException noteTooLong() {
        return new SuggestionException("La note ne doit pas dépasser 500 caractères.", HttpStatus.BAD_REQUEST, "SUG_406");
    }
}
