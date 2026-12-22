package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.TripCouplingService;
import com.yowyob.fleet.infrastructure.config.OpenApiConfig;
import com.yowyob.fleet.infrastructure.config.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

/** Attelage d'une remorque au véhicule (camion, tracteur routier) d'un trajet planifié. */
@RestController
@RequestMapping("/api/v1/trips")
@RequiredArgsConstructor
@Tag(name = OpenApiConfig.TAG_TRIPS_OPS)
@SecurityRequirement(name = "bearerAuth")
public class TripCouplingController {

    private static final String MANAGERS = "hasAnyRole('FLEET_MANAGER', 'FLEET_ADMIN', 'FLEET_SUPER_ADMIN')";
    private static final String CREW = "hasAnyRole('FLEET_DRIVER', 'FLEET_MANAGER', 'FLEET_ADMIN', 'FLEET_SUPER_ADMIN')";

    private final TripCouplingService coupling;

    public record AttachRequest(@NotNull UUID trailerId) {}

    @GetMapping("/{tripId}/coupling")
    @PreAuthorize(CREW)
    @Operation(summary = "Remorque attelée au trajet, et si son véhicule peut en tracter une")
    public Mono<TripCouplingService.CouplingView> get(@PathVariable UUID tripId, Authentication auth) {
        return coupling.get(tripId, AuthPrincipal.userId(auth));
    }

    @GetMapping("/{tripId}/coupling/candidates")
    @PreAuthorize(MANAGERS)
    @Operation(summary = "Remorques de la flotte, disponibles ou non sur le créneau du trajet (avec le motif)")
    public Flux<TripCouplingService.Candidate> candidates(@PathVariable UUID tripId, Authentication auth) {
        return coupling.candidates(tripId, AuthPrincipal.userId(auth));
    }

    @PutMapping("/{tripId}/coupling")
    @PreAuthorize(MANAGERS)
    @Operation(summary = "Atteler une remorque (trajet planifié ; camion ou tracteur ; permis E des chauffeurs)",
            description = "Remplace la remorque déjà attelée. Codes d'erreur CPL_1001 à CPL_1011.")
    public Mono<TripCouplingService.CouplingView> attach(@PathVariable UUID tripId,
                                                         @Valid @RequestBody AttachRequest request, Authentication auth) {
        return coupling.attach(tripId, AuthPrincipal.userId(auth), request.trailerId());
    }

    @DeleteMapping("/{tripId}/coupling")
    @PreAuthorize(MANAGERS)
    @Operation(summary = "Dételer la remorque (trajet planifié)")
    public Mono<TripCouplingService.CouplingView> detach(@PathVariable UUID tripId, Authentication auth) {
        return coupling.detach(tripId, AuthPrincipal.userId(auth));
    }
}
