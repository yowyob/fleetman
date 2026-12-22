package com.yowyob.fleet.domain.exception;

import org.springframework.http.HttpStatus;

/** Erreurs de l'API d'intégration (applications clientes, codes INT_xxx stables). */
public class IntegrationException extends DomainException {

    public IntegrationException(String message, HttpStatus status, String code) {
        super(message, status, code);
    }

    public static IntegrationException invalidToken() {
        return new IntegrationException("Jeton d'application absent, invalide ou expiré.", HttpStatus.UNAUTHORIZED, "INT_001");
    }

    public static IntegrationException clientRevoked() {
        return new IntegrationException("Cette application cliente est révoquée.", HttpStatus.UNAUTHORIZED, "INT_002");
    }

    public static IntegrationException missingScope(String scope) {
        return new IntegrationException("Droit manquant pour cette opération : " + scope + ".", HttpStatus.FORBIDDEN, "INT_003");
    }

    public static IntegrationException outsideCompanies() {
        return new IntegrationException(
                "Cette ressource appartient à une entreprise qui n'a pas autorisé votre application.",
                HttpStatus.FORBIDDEN, "INT_004");
    }

    public static IntegrationException notFound(String what) {
        return new IntegrationException(what + " introuvable.", HttpStatus.NOT_FOUND, "INT_005");
    }

    public static IntegrationException invalidSlot() {
        return new IntegrationException("Créneau invalide : « to » doit être après « from ».", HttpStatus.BAD_REQUEST, "INT_006");
    }

    public static IntegrationException idempotencyKeyRequired() {
        return new IntegrationException("En-tête Idempotency-Key obligatoire (UUID) pour cette opération.",
                HttpStatus.BAD_REQUEST, "INT_007");
    }

    public static IntegrationException unknownScope(String scope) {
        return new IntegrationException("Droit inconnu : " + scope + ".", HttpStatus.BAD_REQUEST, "INT_008");
    }

    public static IntegrationException clientNotFound() {
        return new IntegrationException("Application cliente introuvable.", HttpStatus.NOT_FOUND, "INT_009");
    }

    public static IntegrationException companyRequired() {
        return new IntegrationException("Action réservée à l'administrateur d'une entreprise.", HttpStatus.FORBIDDEN, "INT_010");
    }

    public static IntegrationException invalidInput(String message) {
        return new IntegrationException(message, HttpStatus.BAD_REQUEST, "INT_011");
    }
}
