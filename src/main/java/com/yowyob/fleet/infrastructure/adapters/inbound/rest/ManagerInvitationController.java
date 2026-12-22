package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.ManagerInvitationService;
import com.yowyob.fleet.infrastructure.config.OpenApiConfig;
import com.yowyob.fleet.infrastructure.config.security.AuthPrincipal;
import com.yowyob.fleet.infrastructure.config.security.SsoIdentityResolver;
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

/** Invitation d'une personne Yowyob One ID existante comme gestionnaire (admin de l'entreprise). */
@RestController
@RequestMapping("/api/v1/admin/management/manager-invitations")
@RequiredArgsConstructor
@Tag(name = OpenApiConfig.TAG_ADMIN_MANAGERS)
@SecurityRequirement(name = "bearerAuth")
@PreAuthorize("hasRole('FLEET_ADMIN')")
public class ManagerInvitationController {

    private final ManagerInvitationService invitations;

    public record InviteManagerRequest(String identifier, String firstName, String lastName, String phone, List<UUID> fleetIds) {}

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Inviter un gestionnaire (compte Yowyob One ID existant)",
            description = "identifier : e-mail (ou identifiant / UUID One ID) de la personne ; fleetIds : flottes à lui "
                    + "confier. Rattachement Kernel à l'organisation de l'entreprise (agence de la première flotte). "
                    + "ACCEPTED si l'identité est connue tout de suite, sinon PENDING jusqu'à sa première connexion.")
    public Mono<ManagerInvitationService.Invitation> invite(@RequestBody InviteManagerRequest req, Authentication auth) {
        return invitations.invite(AuthPrincipal.userId(auth), SsoIdentityResolver.from(auth),
                new ManagerInvitationService.InviteCommand(req.identifier(), req.firstName(), req.lastName(), req.phone(),
                        req.fleetIds()));
    }

    @GetMapping
    @Operation(summary = "Invitations de gestionnaires de l'entreprise")
    public Flux<ManagerInvitationService.Invitation> list(Authentication auth) {
        return invitations.list(AuthPrincipal.userId(auth));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Annuler une invitation en attente")
    public Mono<Void> cancel(@PathVariable UUID id, Authentication auth) {
        return invitations.cancel(AuthPrincipal.userId(auth), id);
    }
}
