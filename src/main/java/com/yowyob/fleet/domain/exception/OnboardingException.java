package com.yowyob.fleet.domain.exception;

import org.springframework.http.HttpStatus;

/** Activation d'une entreprise One ID, invitations de gestionnaires, demandes chauffeur One ID (ONB_xxx). */
public class OnboardingException extends DomainException {

    public OnboardingException(String message, HttpStatus status, String businessCode) {
        super(message, status, businessCode);
    }

    public static OnboardingException noOrganization() {
        return new OnboardingException("Votre session Yowyob One ID n'est rattachée à aucune organisation. "
                + "Créez ou choisissez votre organisation sur Yowyob One ID, puis reconnectez-vous.",
                HttpStatus.BAD_REQUEST, "ONB_001");
    }

    public static OnboardingException organizationTaken() {
        return new OnboardingException("FleetMan est déjà activé pour cette organisation.", HttpStatus.CONFLICT, "ONB_002");
    }

    public static OnboardingException alreadyMember() {
        return new OnboardingException("Votre compte a déjà un accès FleetMan.", HttpStatus.CONFLICT, "ONB_003");
    }

    public static OnboardingException invalid(String message) {
        return new OnboardingException(message, HttpStatus.BAD_REQUEST, "ONB_004");
    }

    public static OnboardingException invitationExists() {
        return new OnboardingException("Une invitation est déjà en attente pour cette personne.", HttpStatus.CONFLICT, "ONB_005");
    }

    public static OnboardingException fleetsNotInCompany() {
        return new OnboardingException("Certaines flottes n'appartiennent pas à votre entreprise.", HttpStatus.FORBIDDEN, "ONB_006");
    }

    public static OnboardingException personNotAvailable() {
        return new OnboardingException("Cette personne a déjà un autre rôle dans FleetMan (administrateur ou chauffeur).",
                HttpStatus.CONFLICT, "ONB_007");
    }

    public static OnboardingException invitationNotFound() {
        return new OnboardingException("Invitation introuvable.", HttpStatus.NOT_FOUND, "ONB_008");
    }
}
