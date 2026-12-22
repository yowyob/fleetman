package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.integration.assignment.AssignmentDecisionDtos.AcceptCommand;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentDecisionDtos.RefuseCommand;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentDecisionDtos.RequestAvailability;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentDecisionDtos.RequestView;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestDecisionService;
import com.yowyob.fleet.infrastructure.config.OpenApiConfig;
import com.yowyob.fleet.infrastructure.config.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Demandes d'affectation des applications clientes, côté gestionnaire : consulter, voir les ressources
 * libres sur le créneau, accepter (crée le trajet avec toutes les règles FleetMan) ou refuser.
 * Les actions acceptent l'en-tête Idempotency-Key (filtre commun des mutations).
 */
@RestController
@RequestMapping("/api/v1/assignment-requests")
@RequiredArgsConstructor
@Tag(name = OpenApiConfig.TAG_TRIPS_MGT)
@SecurityRequirement(name = "bearerAuth")
public class AssignmentRequestController {

    private static final String MANAGERS = "hasAnyRole('FLEET_MANAGER', 'FLEET_ADMIN')";

    private final AssignmentRequestDecisionService service;

    @GetMapping
    @PreAuthorize(MANAGERS)
    @Operation(summary = "Demandes d'affectation des applications clientes (plus récentes d'abord)",
            description = "Bornées aux flottes gérées ou administrées. Filtres : status (PENDING, ACCEPTED, REFUSED, "
                    + "EXPIRED, CANCELLED), fleetId ; limit (100 par défaut, 500 au plus).")
    public Flux<RequestView> list(@RequestParam(required = false) String status,
                                  @RequestParam(required = false) UUID fleetId,
                                  @RequestParam(required = false) Integer limit,
                                  Authentication auth) {
        return service.list(AuthPrincipal.userId(auth), status, fleetId, limit);
    }

    @GetMapping("/{id}")
    @PreAuthorize(MANAGERS)
    @Operation(summary = "Détail d'une demande d'affectation")
    public Mono<RequestView> get(@PathVariable UUID id, Authentication auth) {
        return service.get(AuthPrincipal.userId(auth), id);
    }

    @GetMapping("/{id}/availability")
    @PreAuthorize(MANAGERS)
    @Operation(summary = "Véhicules et chauffeurs libres sur le créneau de la demande",
            description = "Mêmes règles que le planning des trajets ; vehicleId / driverId restreignent l'autre liste au binôme possible.")
    public Mono<RequestAvailability> availability(@PathVariable UUID id,
                                                  @RequestParam(required = false) UUID vehicleId,
                                                  @RequestParam(required = false) UUID driverId,
                                                  Authentication auth) {
        return service.availability(AuthPrincipal.userId(auth), id, vehicleId, driverId);
    }

    @PostMapping("/{id}/accept")
    @PreAuthorize(MANAGERS)
    @Operation(summary = "Accepter une demande : crée le trajet (toutes les règles revérifiées)",
            description = "vehicleId / driverId : par défaut ceux préférés par l'application. Une règle qui refuse "
                    + "renvoie son erreur et la demande reste en attente. 409 si la demande n'est plus en attente ou a expiré.")
    public Mono<RequestView> accept(@PathVariable UUID id, @RequestBody(required = false) AcceptCommand body,
                                    Authentication auth) {
        return service.accept(AuthPrincipal.userId(auth), id, body);
    }

    @PostMapping("/{id}/refuse")
    @PreAuthorize(MANAGERS)
    @Operation(summary = "Refuser une demande avec un motif",
            description = "reason obligatoire (500 caractères au plus) ; code facultatif, MANAGER_REFUSED par défaut.")
    public Mono<RequestView> refuse(@PathVariable UUID id, @RequestBody(required = false) RefuseCommand body,
                                    Authentication auth) {
        return service.refuse(AuthPrincipal.userId(auth), id, body);
    }
}
