package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.TripClosureService;
import com.yowyob.fleet.application.service.TripClosureService.ClosureView;
import com.yowyob.fleet.application.service.TripReturnDeclarationStore.DetailReturn;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.infrastructure.config.OpenApiConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

/** Clôture du trajet en deux temps : le chauffeur déclare son retour, le gestionnaire le valide. */
@RestController
@RequestMapping("/api/v1/trips/{id}/return-declaration")
@RequiredArgsConstructor
@SecurityRequirement(name = "bearerAuth")
public class TripClosureController {

    private final TripClosureService closure;

    private static UUID userId(Authentication auth) {
        return ((AuthPort.UserDetail) auth.getPrincipal()).id();
    }

    public record DetailReturnRequest(@NotNull UUID detailId, @NotNull @PositiveOrZero Integer returnQuantity) {}

    public record DeclareReturnRequest(
        LocalDateTime returnedAt,
        String returnLocation,
        BigDecimal returnLat,
        BigDecimal returnLng,
        @PositiveOrZero(message = "L'index kilométrique ne peut pas être négatif.") BigDecimal returnKmIndex,
        @PositiveOrZero(message = "L'index carburant (L) ne peut pas être négatif.") BigDecimal returnFuelIndex,
        String dashboardPhotoUrl,
        String notes,
        @Valid List<DetailReturnRequest> detailReturns
    ) {}

    public record CorrectionsRequest(
        LocalDateTime returnedAt,
        String returnLocation,
        @PositiveOrZero(message = "L'index kilométrique ne peut pas être négatif.") BigDecimal returnKmIndex,
        @PositiveOrZero(message = "L'index carburant (L) ne peut pas être négatif.") BigDecimal returnFuelIndex,
        @Valid List<DetailReturnRequest> detailReturns
    ) {}

    /** {@code corrections} absent : validation telle quelle ; présent : motif obligatoire. */
    public record ValidateReturnRequest(@Valid CorrectionsRequest corrections, String reason) {}

    public record CorrectionRequest(String reason) {}

    private static List<DetailReturn> returns(List<DetailReturnRequest> list) {
        return list == null ? null : list.stream().map(d -> new DetailReturn(d.detailId(), d.returnQuantity())).toList();
    }

    @Tag(name = OpenApiConfig.TAG_TRIPS_OPS)
    @PostMapping
    @PreAuthorize("hasRole('FLEET_DRIVER')")
    @Operation(summary = "Chauffeur : déclarer son retour (relevés, photo du tableau de bord, quantités rapportées)")
    public Mono<ClosureView> declare(@PathVariable UUID id, @Valid @RequestBody DeclareReturnRequest req, Authentication auth) {
        return closure.declare(id, new TripClosureService.DeclareCommand(req.returnedAt(), req.returnLocation(),
                req.returnLat(), req.returnLng(), req.returnKmIndex(), req.returnFuelIndex(), req.dashboardPhotoUrl(),
                req.notes(), returns(req.detailReturns()) != null ? returns(req.detailReturns()) : List.of()),
            userId(auth));
    }

    @Tag(name = OpenApiConfig.TAG_TRIPS_OPS)
    @GetMapping
    @PreAuthorize("hasAnyRole('FLEET_DRIVER', 'FLEET_MANAGER', 'FLEET_ADMIN', 'FLEET_SUPER_ADMIN')")
    @Operation(summary = "État de la clôture : déclaration courante, historique, distance et consommation calculées, signaux")
    public Mono<ClosureView> get(@PathVariable UUID id, Authentication auth) {
        return closure.get(id, userId(auth));
    }

    @Tag(name = OpenApiConfig.TAG_TRIPS_MGT)
    @PostMapping("/validate")
    @PreAuthorize("hasAnyRole('FLEET_MANAGER', 'FLEET_ADMIN', 'FLEET_SUPER_ADMIN')")
    @Operation(summary = "Gestionnaire : valider le retour déclaré, tel quel ou corrigé (motif obligatoire)")
    public Mono<ClosureView> validate(@PathVariable UUID id, @Valid @RequestBody(required = false) ValidateReturnRequest req,
                                      Authentication auth) {
        CorrectionsRequest c = req != null ? req.corrections() : null;
        TripClosureService.Corrections corrections = c == null ? null : new TripClosureService.Corrections(
            c.returnedAt(), c.returnLocation(), c.returnKmIndex(), c.returnFuelIndex(), returns(c.detailReturns()));
        return closure.validate(id, corrections, req != null ? req.reason() : null, userId(auth));
    }

    @Tag(name = OpenApiConfig.TAG_TRIPS_MGT)
    @PostMapping("/request-correction")
    @PreAuthorize("hasAnyRole('FLEET_MANAGER', 'FLEET_ADMIN', 'FLEET_SUPER_ADMIN')")
    @Operation(summary = "Gestionnaire : demander au chauffeur de corriger sa déclaration (motif obligatoire)")
    public Mono<ClosureView> requestCorrection(@PathVariable UUID id, @RequestBody(required = false) CorrectionRequest req,
                                               Authentication auth) {
        return closure.requestCorrection(id, req != null ? req.reason() : null, userId(auth));
    }
}
