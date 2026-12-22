package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionService;
import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionService.ManagerView;
import com.yowyob.fleet.infrastructure.config.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Revue par le gestionnaire des suggestions de réaffectation envoyées par les applications clientes
 * (API d'intégration). Périmètre : les flottes de l'utilisateur.
 */
@RestController
@RequestMapping("/api/v1/reassignment-suggestions")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('FLEET_MANAGER', 'FLEET_ADMIN', 'FLEET_SUPER_ADMIN')")
@Tag(name = "Suggestions de réaffectation")
public class ReassignmentSuggestionController {

    private final ReassignmentSuggestionService suggestions;

    public record DismissRequest(String note) {}

    @GetMapping
    @Operation(summary = "Suggestions des flottes de l'utilisateur (les plus récentes d'abord, 200 au plus)")
    public Flux<ManagerView> list(@RequestParam(required = false) String status,
                                  @RequestParam(required = false) UUID missionId, Authentication auth) {
        return suggestions.list(AuthPrincipal.userId(auth), status, missionId);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Une suggestion et le résultat de chaque règle")
    public Mono<ManagerView> get(@PathVariable UUID id, Authentication auth) {
        return suggestions.get(AuthPrincipal.userId(auth), id);
    }

    @PostMapping("/{id}/apply")
    @Operation(summary = "Appliquer la suggestion (règles revérifiées par le changement de véhicule / chauffeur du trajet)")
    public Mono<ManagerView> apply(@PathVariable UUID id, Authentication auth) {
        return suggestions.apply(AuthPrincipal.userId(auth), id);
    }

    @PostMapping("/{id}/dismiss")
    @Operation(summary = "Écarter la suggestion (note facultative, 500 caractères au plus)")
    public Mono<ManagerView> dismiss(@PathVariable UUID id, @RequestBody(required = false) DismissRequest body,
                                     Authentication auth) {
        return suggestions.dismiss(AuthPrincipal.userId(auth), id, body == null ? null : body.note());
    }
}
