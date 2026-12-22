package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.TripChecklistService;
import com.yowyob.fleet.domain.model.TripChecklistRules;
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

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/** Check-list avant départ d'un trajet planifié (chauffeur, ou gestionnaire à sa place). */
@RestController
@RequestMapping("/api/v1/trips")
@RequiredArgsConstructor
@Tag(name = OpenApiConfig.TAG_TRIPS_OPS)
@SecurityRequirement(name = "bearerAuth")
public class TripChecklistController {

    private static final String MANAGERS = "hasAnyRole('FLEET_MANAGER', 'FLEET_ADMIN', 'FLEET_SUPER_ADMIN')";
    private static final String CREW = "hasAnyRole('FLEET_DRIVER', 'FLEET_MANAGER', 'FLEET_ADMIN', 'FLEET_SUPER_ADMIN')";

    private final TripChecklistService checklists;

    public record ItemRequest(@NotNull String itemCode, @NotNull String status, String severity,
                              String comment, String photoUrl) {}

    public record SubmitRequest(@NotNull List<@Valid ItemRequest> items, LocalDateTime filledAt) {}

    public record DecisionRequest(@NotNull String decision, String reason) {}

    public record WaiverRequest(String reason) {}

    @GetMapping("/checklist-items")
    @PreAuthorize(CREW)
    @Operation(summary = "Points de la check-list avant départ (codes fixes, libellés français)",
            description = "vehicleType : code du type de véhicule (BIKE, BUS, TRUCK…), véhicule léger par défaut ; "
                    + "withTrailer : ajoute les points de la remorque attelée. La liste d'un trajet précis est aussi "
                    + "renvoyée par GET /trips/{tripId}/checklist (expectedItems).")
    public Flux<TripChecklistRules.Item> catalog(@RequestParam(required = false) String vehicleType,
                                                 @RequestParam(defaultValue = "false") boolean withTrailer) {
        return Flux.fromIterable(TripChecklistRules.itemsFor(vehicleType, withTrailer));
    }

    @GetMapping("/checklist-states")
    @PreAuthorize(MANAGERS)
    @Operation(summary = "État de la check-list de plusieurs trajets planifiés (indicateur de la liste)",
            description = "tripIds séparés par des virgules (300 au plus) ; les trajets hors périmètre ou non planifiés sont ignorés.")
    public Flux<TripChecklistService.StateSummary> states(@RequestParam List<UUID> tripIds, Authentication auth) {
        return checklists.states(tripIds, AuthPrincipal.userId(auth));
    }

    @GetMapping("/{tripId}/checklist")
    @PreAuthorize(CREW)
    @Operation(summary = "Check-list avant départ du trajet : état, effet sur le départ, points, décision, contournement")
    public Mono<TripChecklistService.TripChecklistView> get(@PathVariable UUID tripId, Authentication auth) {
        return checklists.get(tripId, AuthPrincipal.userId(auth));
    }

    @PutMapping("/{tripId}/checklist")
    @PreAuthorize(CREW)
    @Operation(summary = "Remplir (ou refaire) la check-list avant départ",
            description = "Ouverte 12 h avant le départ prévu, jusqu'au départ. Tous les points sont obligatoires ; "
                    + "un défaut exige un commentaire, un défaut grave une photo (/api/v1/files/...). "
                    + "La nouvelle check-list remplace la précédente et remet la décision à zéro.")
    public Mono<TripChecklistService.TripChecklistView> submit(@PathVariable UUID tripId,
                                                               @Valid @RequestBody SubmitRequest req, Authentication auth) {
        List<TripChecklistRules.Answer> answers = req.items() == null ? List.of() : req.items().stream()
                .map(i -> new TripChecklistRules.Answer(i.itemCode(), i.status(), i.severity(), i.comment(), i.photoUrl()))
                .toList();
        return checklists.submit(tripId, AuthPrincipal.userId(auth),
                new TripChecklistService.SubmitCommand(answers, req.filledAt()));
    }

    @PostMapping("/{tripId}/checklist/decision")
    @PreAuthorize(MANAGERS)
    @Operation(summary = "Décider d'un défaut grave : AUTHORIZED (départ autorisé) ou VEHICLE_IMMOBILIZED (motif obligatoire)")
    public Mono<TripChecklistService.TripChecklistView> decide(@PathVariable UUID tripId,
                                                               @Valid @RequestBody DecisionRequest req, Authentication auth) {
        return checklists.decide(tripId, AuthPrincipal.userId(auth), req.decision(), req.reason());
    }

    @PostMapping("/{tripId}/checklist/waiver")
    @PreAuthorize(MANAGERS)
    @Operation(summary = "Autoriser le départ sans check-list (motif obligatoire, tracé)")
    public Mono<TripChecklistService.TripChecklistView> waive(@PathVariable UUID tripId,
                                                              @RequestBody WaiverRequest req, Authentication auth) {
        return checklists.waive(tripId, AuthPrincipal.userId(auth), req != null ? req.reason() : null);
    }
}
