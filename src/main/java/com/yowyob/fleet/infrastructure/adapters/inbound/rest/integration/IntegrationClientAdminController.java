package com.yowyob.fleet.infrastructure.adapters.inbound.rest.integration;

import com.yowyob.fleet.application.service.integration.IntegrationClientService;
import com.yowyob.fleet.application.service.integration.IntegrationClientService.ClientView;
import com.yowyob.fleet.application.service.integration.IntegrationClientService.CompanyClientView;
import com.yowyob.fleet.application.service.integration.IntegrationClientService.IssuedCredentials;
import com.yowyob.fleet.infrastructure.config.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.UUID;

/**
 * Gestion des applications clientes de l'API d'intégration.
 * <ul>
 *   <li>Super administrateur : créer, lister, renouveler le secret, révoquer, fixer les entreprises.</li>
 *   <li>Administrateur d'entreprise : voir les applications et autoriser ou retirer l'accès à ses flottes.</li>
 * </ul>
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Integration API: client applications")
@SecurityRequirement(name = "bearerAuth")
public class IntegrationClientAdminController {

    private final IntegrationClientService clients;

    public record CreateClientRequest(String name, String systemName, String description, List<String> scopes,
                                      List<UUID> companyIds) {}

    public record CompaniesRequest(List<UUID> companyIds) {}

    // ── Super administrateur ────────────────────────────────────────────────

    @PostMapping("/api/v1/admin/integration-clients")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('FLEET_SUPER_ADMIN')")
    @Operation(summary = "Créer une application cliente (le secret n'est montré qu'une fois)")
    public Mono<IssuedCredentials> create(Authentication auth, @RequestBody CreateClientRequest body) {
        return clients.create(AuthPrincipal.userId(auth), new IntegrationClientService.CreateCommand(
                body.name(), body.systemName(), body.description(), body.scopes(), body.companyIds()));
    }

    @GetMapping("/api/v1/admin/integration-clients")
    @PreAuthorize("hasRole('FLEET_SUPER_ADMIN')")
    @Operation(summary = "Lister les applications clientes")
    public Flux<ClientView> list() {
        return clients.list();
    }

    @GetMapping("/api/v1/admin/integration-clients/{id}")
    @PreAuthorize("hasRole('FLEET_SUPER_ADMIN')")
    @Operation(summary = "Détail d'une application cliente")
    public Mono<ClientView> get(@PathVariable UUID id) {
        return clients.get(id).switchIfEmpty(Mono.error(
                com.yowyob.fleet.domain.exception.IntegrationException.clientNotFound()));
    }

    @PostMapping("/api/v1/admin/integration-clients/{id}/rotate-secret")
    @PreAuthorize("hasRole('FLEET_SUPER_ADMIN')")
    @Operation(summary = "Renouveler le secret (l'ancien cesse aussitôt de fonctionner)")
    public Mono<IssuedCredentials> rotateSecret(@PathVariable UUID id) {
        return clients.rotateSecret(id);
    }

    @PostMapping("/api/v1/admin/integration-clients/{id}/revoke")
    @PreAuthorize("hasRole('FLEET_SUPER_ADMIN')")
    @Operation(summary = "Révoquer une application (effet immédiat, y compris sur les jetons émis)")
    public Mono<ClientView> revoke(Authentication auth, @PathVariable UUID id) {
        return clients.revoke(id, AuthPrincipal.userId(auth));
    }

    @PutMapping("/api/v1/admin/integration-clients/{id}/companies")
    @PreAuthorize("hasRole('FLEET_SUPER_ADMIN')")
    @Operation(summary = "Fixer les entreprises qui autorisent l'application")
    public Mono<ClientView> setCompanies(Authentication auth, @PathVariable UUID id, @RequestBody CompaniesRequest body) {
        return clients.setCompanies(id, body.companyIds(), AuthPrincipal.userId(auth));
    }

    // ── Administrateur d'entreprise ─────────────────────────────────────────

    @GetMapping("/api/v1/organization/integration-clients")
    @Operation(summary = "Applications clientes et autorisation de mon entreprise")
    public Flux<CompanyClientView> companyList(Authentication auth) {
        return clients.listForCompany(AuthPrincipal.userId(auth));
    }

    @PutMapping("/api/v1/organization/integration-clients/{id}/authorization")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Autoriser une application à utiliser les flottes de mon entreprise")
    public Mono<Void> authorize(Authentication auth, @PathVariable UUID id) {
        return clients.authorizeForCompany(AuthPrincipal.userId(auth), id);
    }

    @DeleteMapping("/api/v1/organization/integration-clients/{id}/authorization")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Retirer l'autorisation (effet immédiat)")
    public Mono<Void> withdraw(Authentication auth, @PathVariable UUID id) {
        return clients.withdrawForCompany(AuthPrincipal.userId(auth), id);
    }
}
