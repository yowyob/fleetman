package com.yowyob.fleet.infrastructure.adapters.inbound.rest.integration;

import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionService;
import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionService.Caller;
import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionService.ClientView;
import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionService.SuggestionInput;
import com.yowyob.fleet.domain.model.IntegrationScope;
import com.yowyob.fleet.infrastructure.config.security.integration.IntegrationPrincipal;
import com.yowyob.fleet.infrastructure.config.security.integration.IntegrationSecurityConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.UUID;

/** API d'intégration v1 : suggestions de réaffectation (submitReassignmentSuggestion). */
@RestController
@RequestMapping(IntegrationSecurityConfig.BASE + "/reassignment-suggestions")
@RequiredArgsConstructor
@Tag(name = "Integration API v1")
public class IntegrationSuggestionController {

    private final ReassignmentSuggestionService suggestions;

    @PostMapping
    @Operation(operationId = "submitReassignmentSuggestion",
            summary = "Proposer un autre véhicule ou chauffeur pour une mission (vérifié par les règles FleetMan)")
    public Mono<ResponseEntity<ClientView>> submit(
            @AuthenticationPrincipal IntegrationPrincipal client,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestHeader(value = IntegrationCorrelationWebFilter.HEADER, required = false) String correlationId,
            @RequestBody SuggestionInput input) {
        client.require(IntegrationScope.SUGGESTION_WRITE);
        IntegrationApiController.requireIdempotencyKey(idempotencyKey);
        return suggestions.submit(caller(client), input, correlationId)
                .map(view -> ResponseEntity.status(HttpStatus.CREATED).body(view));
    }

    /** Hors contrat v1 (changement souhaité) : relire l'état d'une suggestion de l'application. */
    @GetMapping("/{suggestionId}")
    @Operation(operationId = "getReassignmentSuggestion", summary = "Relire une suggestion envoyée par l'application")
    public Mono<ClientView> get(@AuthenticationPrincipal IntegrationPrincipal client, @PathVariable UUID suggestionId) {
        client.require(IntegrationScope.SUGGESTION_WRITE);
        return suggestions.getForClient(caller(client), suggestionId);
    }

    private static Caller caller(IntegrationPrincipal client) {
        return new Caller(client.id(), client.name(), client.companyIds());
    }
}
