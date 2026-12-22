package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.SubscriptionPlanService;
import com.yowyob.fleet.application.service.SubscriptionRegistrationService;
import com.yowyob.fleet.domain.model.SubscriptionPlan;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.ApiResponse;
import com.yowyob.fleet.infrastructure.config.OpenApiConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/public")
@RequiredArgsConstructor
@Tag(name = OpenApiConfig.TAG_AUTH)
public class PublicApiController {

    private final SubscriptionPlanService planService;
    private final SubscriptionRegistrationService registrationService;
    private final com.yowyob.fleet.application.service.PublicStatsService statsService;

    @GetMapping("/stats")
    @Operation(summary = "Chiffres globaux de la page d'accueil (véhicules, chauffeurs, trajets terminés, km), cache 10 min")
    public Mono<ApiResponse<com.yowyob.fleet.application.service.PublicStatsService.PublicStats>> stats() {
        return statsService.stats().map(ApiResponse::ok);
    }

    @GetMapping("/subscription-plans")
    @Operation(summary = "Plans tarifaires actifs (page d'accueil)")
    public Mono<ApiResponse<java.util.List<SubscriptionPlan>>> listActivePlans() {
        return planService.listPlans()
                .filter(SubscriptionPlan::isActive)
                .collectList()
                .map(ApiResponse::ok);
    }

    public record RegisterDocumentRequest(
            @NotBlank(message = "Le type de chaque document est obligatoire.") String docType,
            String docNumber,
            @NotBlank(message = "Chaque document doit avoir un fichier joint.") String fileUrl,
            String fileMimeType,
            String fileOriginalName,
            String issuer,
            String issueDate,
            String expiryDate,
            String notes
    ) {}

    public record RegisterManagerRequest(
            @NotBlank(message = "Le nom d'utilisateur est obligatoire.") String username,
            @NotBlank(message = "Le mot de passe est obligatoire.")
            @Pattern(
                regexp = "^(?=.*[a-z])(?=.*[A-Z])(?=.*\\d)(?=.*[^A-Za-z0-9]).{10,}$",
                message = "Le mot de passe doit contenir au moins 10 caractères, une majuscule, une minuscule, un chiffre et un symbole."
            )
            String password,
            @Email(message = "L'adresse email n'est pas valide.") @NotBlank(message = "L'adresse email est obligatoire.") String email,
            @NotBlank(message = "Le téléphone est obligatoire.") String phone,
            @NotBlank(message = "Le prénom est obligatoire.") String firstName,
            @NotBlank(message = "Le nom est obligatoire.") String lastName,
            @NotBlank(message = "Le nom de l'entreprise est obligatoire.") String companyName,
            UUID requestedPlanId,
            /** Cycle souhaité : MONTHLY (défaut) ou ANNUAL. */
            com.yowyob.fleet.domain.model.BillingCycle requestedBillingCycle,
            @NotEmpty(message = "Joignez au moins un document.") @Size(max = 10, message = "10 documents au maximum.") List<@Valid RegisterDocumentRequest> documents
    ) {}

    @PostMapping("/register-manager")
    @Operation(summary = "Demande d'inscription gestionnaire avec documents")
    public Mono<ApiResponse<java.util.Map<String, Object>>> registerManager(
            @Valid @RequestBody RegisterManagerRequest req
    ) {
        var docs = req.documents().stream()
                .map(d -> new SubscriptionRegistrationService.DocumentInput(
                        d.docType(), d.docNumber(), d.fileUrl(), d.fileMimeType(),
                        d.fileOriginalName(), d.issuer(), d.issueDate(), d.expiryDate(), d.notes()))
                .toList();
        return registrationService.registerManager(
                new SubscriptionRegistrationService.RegisterManagerCommand(
                        req.username(), req.password(), req.email(), req.phone(),
                        req.firstName(), req.lastName(), req.companyName(),
                        req.requestedPlanId(), req.requestedBillingCycle(), docs))
                .map(ApiResponse::ok);
    }
}
