package com.yowyob.fleet.infrastructure.adapters.inbound.rest.integration;

import com.yowyob.fleet.application.service.integration.MissionReferenceService;
import com.yowyob.fleet.application.service.integration.MissionReferenceService.MissionReferences;
import com.yowyob.fleet.domain.exception.MissionReferenceErrors;
import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.domain.model.IntegrationScope;
import com.yowyob.fleet.infrastructure.config.security.integration.IntegrationPrincipal;
import com.yowyob.fleet.infrastructure.config.security.integration.IntegrationSecurityConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.UUID;

/** API d'intégration v1 : références externes d'une mission (opération setMissionReferences). */
@RestController
@RequestMapping(IntegrationSecurityConfig.BASE)
@RequiredArgsConstructor
@Tag(name = "Integration API v1")
public class IntegrationReferenceController {

    private final MissionReferenceService references;

    /** Corps de setMissionReferences. */
    public record ReferencesInput(List<ExternalReference> references) {}

    @PutMapping("/missions/{missionId}/references")
    @Operation(operationId = "setMissionReferences", summary = "Remplacer vos références attachées à une mission")
    public Mono<MissionReferences> setMissionReferences(
            @AuthenticationPrincipal IntegrationPrincipal client,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @PathVariable UUID missionId,
            @RequestBody(required = false) ReferencesInput input) {
        client.require(IntegrationScope.MISSION_REFERENCE);
        IntegrationApiController.requireIdempotencyKey(idempotencyKey);
        if (input == null) throw MissionReferenceErrors.invalidReference("references", "liste obligatoire");
        return references.replace(client.companyIds(), client.id(), missionId, input.references());
    }
}
