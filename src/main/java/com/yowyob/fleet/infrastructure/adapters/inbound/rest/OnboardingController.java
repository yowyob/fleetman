package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.DriverRegistrationService;
import com.yowyob.fleet.application.service.OnboardingService;
import com.yowyob.fleet.application.service.SubscriptionRegistrationService;
import com.yowyob.fleet.domain.model.BillingCycle;
import com.yowyob.fleet.domain.model.FleetRole;
import com.yowyob.fleet.infrastructure.config.security.SsoIdentityResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Accueil d'une personne connectée par Yowyob One ID (Bearer obligatoire, aucun rôle FleetMan exigé).
 * Contrat : .agent-state/sso/CONTRACT.md, section « Backend onboarding + model ».
 */
@RestController
@RequestMapping("/api/v1/onboarding")
@RequiredArgsConstructor
@Tag(name = "Accueil Yowyob One ID", description = "État d'accès, activation de l'entreprise, demande chauffeur")
@SecurityRequirement(name = "bearerAuth")
public class OnboardingController {

    private final OnboardingService onboarding;
    private final DriverRegistrationService driverRegistrations;

    @GetMapping("/status")
    @Operation(summary = "État d'accès à FleetMan",
            description = "READY | NEEDS_COMPANY | PENDING_APPROVAL | NO_ACCESS (reason : NOT_INVITED, "
                    + "DRIVER_REQUEST_PENDING, NO_ORGANIZATION, REJECTED). Accepte aussi une invitation de "
                    + "gestionnaire en attente pour cette personne.")
    public Mono<OnboardingService.Status> status(Authentication auth) {
        return onboarding.status(SsoIdentityResolver.from(auth), tokenRoles(auth));
    }

    public record DocumentRequest(String docType, String docNumber, String fileUrl, String fileMimeType,
                                  String fileOriginalName, String issuer, String issueDate, String expiryDate, String notes) {}

    public record ActivateCompanyRequest(String companyName, String firstName, String lastName, String phone,
                                         String legalForm, String registrationNumber, String taxId, String sector,
                                         String address, String city, String country,
                                         UUID requestedPlanId, BillingCycle requestedBillingCycle,
                                         List<DocumentRequest> documents) {}

    @PostMapping("/company")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Activer FleetMan pour l'organisation de la session",
            description = "Crée l'administrateur local et l'entreprise liée à l'organisation One ID du jeton, sur le plan "
                    + "demandé ou Découverte, en attente de validation par le super-admin (CNI et casier judiciaire requis).")
    public Mono<OnboardingService.Status> activateCompany(@RequestBody ActivateCompanyRequest req, Authentication auth) {
        List<SubscriptionRegistrationService.DocumentInput> docs = req.documents() == null ? List.of()
                : req.documents().stream()
                        .map(d -> new SubscriptionRegistrationService.DocumentInput(d.docType(), d.docNumber(), d.fileUrl(),
                                d.fileMimeType(), d.fileOriginalName(), d.issuer(), d.issueDate(), d.expiryDate(), d.notes()))
                        .toList();
        return onboarding.activateCompany(SsoIdentityResolver.from(auth), new OnboardingService.ActivateCompanyCommand(
                req.companyName(), req.firstName(), req.lastName(), req.phone(), req.legalForm(),
                req.registrationNumber(), req.taxId(), req.sector(), req.address(), req.city(), req.country(),
                req.requestedPlanId(), req.requestedBillingCycle(), docs));
    }

    @PostMapping("/driver-request")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Chauffeur : demander à rejoindre une flotte avec son compte One ID",
            description = "Code de la flotte, prénom, nom, n° de permis (téléphone facultatif). Le gestionnaire accepte : "
                    + "le compte est rattaché à la flotte, sans code d'activation.")
    public Mono<DriverRegistrationService.Submitted> driverRequest(
            @RequestBody DriverRegistrationService.RegistrationRequest req, Authentication auth) {
        return driverRegistrations.submitAsOneIdUser(SsoIdentityResolver.from(auth), req);
    }

    static Set<FleetRole> tokenRoles(Authentication auth) {
        Set<FleetRole> roles = EnumSet.noneOf(FleetRole.class);
        if (auth == null) {
            return roles;
        }
        for (GrantedAuthority a : auth.getAuthorities()) {
            String name = a.getAuthority().startsWith("ROLE_") ? a.getAuthority().substring(5) : a.getAuthority();
            for (FleetRole r : FleetRole.values()) {
                if (r.name().equals(name)) {
                    roles.add(r);
                }
            }
        }
        return roles;
    }
}
