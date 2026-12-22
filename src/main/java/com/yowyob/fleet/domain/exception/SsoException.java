package com.yowyob.fleet.domain.exception;

import org.springframework.http.HttpStatus;

/**
 * Erreur du parcours SSO Yowyob One ID. {@link #getBusinessCode()} porte le code renvoyé au front
 * ({@code login_expired}, {@code invalid_state}, {@code invalid_grant}, {@code sso_error} pour
 * l'échange ; {@code CONTEXT_NOT_AVAILABLE}, {@code AGENCY_NOT_AVAILABLE}, {@code SWITCH_UNSUPPORTED}
 * pour le changement de contexte).
 */
public class SsoException extends DomainException {

    public static final String LOGIN_EXPIRED = "login_expired";
    public static final String INVALID_STATE = "invalid_state";
    public static final String INVALID_GRANT = "invalid_grant";
    public static final String SSO_ERROR = "sso_error";
    public static final String CONTEXT_NOT_AVAILABLE = "CONTEXT_NOT_AVAILABLE";
    public static final String AGENCY_NOT_AVAILABLE = "AGENCY_NOT_AVAILABLE";
    public static final String SWITCH_UNSUPPORTED = "SWITCH_UNSUPPORTED";

    public SsoException(String code, String message, HttpStatus status) {
        super(message, status, code);
    }

    public static SsoException loginExpired() {
        return new SsoException(LOGIN_EXPIRED, "Aucune connexion en cours ou délai dépassé : recommencez.",
                HttpStatus.BAD_REQUEST);
    }

    public static SsoException invalidState() {
        return new SsoException(INVALID_STATE, "Retour de connexion invalide : recommencez.", HttpStatus.BAD_REQUEST);
    }

    public static SsoException invalidGrant() {
        return new SsoException(INVALID_GRANT,
                "Le code de connexion est expiré ou déjà utilisé : recommencez.", HttpStatus.BAD_REQUEST);
    }

    public static SsoException ssoError(String message, HttpStatus status) {
        return new SsoException(SSO_ERROR,
                message != null ? message : "La connexion n'a pas pu être finalisée : recommencez.", status);
    }

    public static SsoException unavailable() {
        return new SsoException(SSO_ERROR, "La connexion Yowyob One ID n'est pas disponible.",
                HttpStatus.SERVICE_UNAVAILABLE);
    }

    public static SsoException switchUnsupported() {
        return new SsoException(SWITCH_UNSUPPORTED,
                "Le changement d'organisation sans reconnexion n'est pas disponible sur la plateforme.",
                HttpStatus.NOT_FOUND);
    }

    public String code() {
        return getBusinessCode();
    }
}
