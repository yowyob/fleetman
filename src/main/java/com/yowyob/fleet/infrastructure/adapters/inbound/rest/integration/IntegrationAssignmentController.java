package com.yowyob.fleet.infrastructure.adapters.inbound.rest.integration;

import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.AssignmentRequestInput;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.AssignmentRequestView;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.CancelInput;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.Client;
import com.yowyob.fleet.domain.model.IntegrationScope;
import com.yowyob.fleet.infrastructure.config.security.integration.IntegrationPrincipal;
import com.yowyob.fleet.infrastructure.config.security.integration.IntegrationSecurityConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.UUID;

/**
 * API d'intégration v1 : demandes d'affectation envoyées par une application cliente
 * (createAssignmentRequest, getAssignmentRequest, cancelAssignmentRequest), droit assignment.write.
 */
@RestController
@RequestMapping(IntegrationAssignmentController.PATH)
@RequiredArgsConstructor
@Tag(name = "Integration API v1")
public class IntegrationAssignmentController {

    static final String PATH = IntegrationSecurityConfig.BASE + "/assignment-requests";

    private final AssignmentRequestClientService requests;

    @PostMapping
    @Operation(operationId = "createAssignmentRequest", summary = "Demander à FleetMan d'effectuer une mission")
    public Mono<ResponseEntity<AssignmentRequestView>> createAssignmentRequest(
            @AuthenticationPrincipal IntegrationPrincipal client,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestHeader(value = IntegrationCorrelationWebFilter.HEADER, required = false) String correlationId,
            @RequestBody AssignmentRequestInput input) {
        client.require(IntegrationScope.ASSIGNMENT_WRITE);
        IntegrationApiController.requireIdempotencyKey(idempotencyKey);
        return requests.create(caller(client), input, correlation(correlationId))
                .map(view -> ResponseEntity.accepted().location(URI.create(PATH + "/" + view.id())).body(view));
    }

    @GetMapping("/{requestId}")
    @Operation(operationId = "getAssignmentRequest", summary = "Une demande et la décision de FleetMan")
    public Mono<AssignmentRequestView> getAssignmentRequest(@AuthenticationPrincipal IntegrationPrincipal client,
                                                            @PathVariable UUID requestId) {
        client.require(IntegrationScope.ASSIGNMENT_WRITE);
        return requests.get(caller(client), requestId);
    }

    @PostMapping("/{requestId}/cancel")
    @Operation(operationId = "cancelAssignmentRequest", summary = "Retirer une demande")
    public Mono<AssignmentRequestView> cancelAssignmentRequest(
            @AuthenticationPrincipal IntegrationPrincipal client,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @PathVariable UUID requestId,
            @RequestBody(required = false) CancelInput input) {
        client.require(IntegrationScope.ASSIGNMENT_WRITE);
        IntegrationApiController.requireIdempotencyKey(idempotencyKey);
        return requests.cancel(caller(client), requestId, input);
    }

    static Client caller(IntegrationPrincipal client) {
        return new Client(client.id(), client.name(), client.companyIds());
    }

    /** Même règle que l'écho de l'en-tête : au plus 100 caractères ASCII imprimables, sinon ignoré. */
    static String correlation(String value) {
        if (value == null || value.isBlank() || value.length() > 100) return null;
        return value.chars().allMatch(c -> c >= 0x20 && c < 0x7f) ? value : null;
    }
}
