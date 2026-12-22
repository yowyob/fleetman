package com.yowyob.fleet.infrastructure.adapters.inbound.rest.integration;

import com.yowyob.fleet.application.service.integration.IntegrationApiService;
import com.yowyob.fleet.application.service.integration.IntegrationApiService.*;
import com.yowyob.fleet.domain.exception.IntegrationException;
import com.yowyob.fleet.domain.model.IntegrationScope;
import com.yowyob.fleet.infrastructure.config.security.integration.IntegrationPrincipal;
import com.yowyob.fleet.infrastructure.config.security.integration.IntegrationSecurityConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * API d'intégration v1 : les opérations adossées aux services FleetMan existants
 * (contrat docs/api-contracts/fleetman-integration-api.v1.yaml).
 */
@RestController
@RequestMapping(IntegrationSecurityConfig.BASE)
@RequiredArgsConstructor
@Tag(name = "Integration API v1")
@io.swagger.v3.oas.annotations.security.SecurityRequirement(name = "integrationAuth")
public class IntegrationApiController {

    private final IntegrationApiService api;

    @GetMapping("/fleets")
    @Operation(operationId = "listFleets", summary = "Flottes que l'application peut utiliser")
    public Mono<Map<String, List<FleetView>>> listFleets(@AuthenticationPrincipal IntegrationPrincipal client) {
        client.require(IntegrationScope.FLEET_READ);
        return api.fleets(client.companyIds()).collectList().map(items -> Map.of("items", items));
    }

    @GetMapping("/vehicles")
    @Operation(operationId = "listVehicles", summary = "Véhicules")
    public Mono<PageOf<VehicleView>> listVehicles(@AuthenticationPrincipal IntegrationPrincipal client,
                                                  @RequestParam(required = false) UUID fleetId,
                                                  @RequestParam(required = false) String status,
                                                  @RequestParam(defaultValue = "0") int page,
                                                  @RequestParam(defaultValue = "50") int size) {
        client.require(IntegrationScope.FLEET_READ);
        return api.vehicles(client.companyIds(), fleetId, upper(status), page, size);
    }

    @GetMapping("/vehicles/{vehicleId}")
    @Operation(operationId = "getVehicle", summary = "Un véhicule et sa dernière position connue")
    public Mono<VehicleView> getVehicle(@AuthenticationPrincipal IntegrationPrincipal client, @PathVariable UUID vehicleId) {
        client.require(IntegrationScope.FLEET_READ);
        return api.vehicle(client.companyIds(), vehicleId);
    }

    @GetMapping("/drivers")
    @Operation(operationId = "listDrivers", summary = "Chauffeurs (données personnelles réduites)")
    public Mono<PageOf<DriverView>> listDrivers(@AuthenticationPrincipal IntegrationPrincipal client,
                                                @RequestParam(required = false) UUID fleetId,
                                                @RequestParam(defaultValue = "0") int page,
                                                @RequestParam(defaultValue = "50") int size) {
        client.require(IntegrationScope.FLEET_READ);
        return api.drivers(client.companyIds(), fleetId, page, size);
    }

    @GetMapping("/availability")
    @Operation(operationId = "getAvailability", summary = "Véhicules et chauffeurs libres sur un créneau")
    public Mono<AvailabilityView> getAvailability(
            @AuthenticationPrincipal IntegrationPrincipal client,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(required = false) UUID fleetId,
            @RequestParam(required = false) UUID vehicleId,
            @RequestParam(required = false) UUID driverId) {
        client.require(IntegrationScope.AVAILABILITY_READ);
        return api.availability(client.companyIds(), from, to, fleetId, vehicleId, driverId);
    }

    @GetMapping("/missions")
    @Operation(operationId = "listMissions", summary = "Missions, les plus récentes d'abord")
    public Mono<PageOf<MissionView>> listMissions(
            @AuthenticationPrincipal IntegrationPrincipal client,
            @RequestParam(required = false) UUID fleetId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        client.require(IntegrationScope.MISSION_READ);
        return api.missions(client.companyIds(), fleetId, upper(status), from, to, page, size);
    }

    @GetMapping("/missions/{missionId}")
    @Operation(operationId = "getMission", summary = "Une mission, ses arrêts et son état")
    public Mono<MissionView> getMission(@AuthenticationPrincipal IntegrationPrincipal client, @PathVariable UUID missionId) {
        client.require(IntegrationScope.MISSION_READ);
        return api.mission(client.companyIds(), missionId);
    }

    @GetMapping("/missions/{missionId}/positions")
    @Operation(operationId = "getMissionPositions", summary = "Positions enregistrées pendant une mission")
    public Mono<MissionPositions> getMissionPositions(
            @AuthenticationPrincipal IntegrationPrincipal client, @PathVariable UUID missionId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime since) {
        client.require(IntegrationScope.MISSION_READ);
        return api.positions(client.companyIds(), missionId, since);
    }

    @GetMapping("/incidents")
    @Operation(operationId = "listIncidents", summary = "Incidents, les plus récents d'abord")
    public Mono<PageOf<IncidentView>> listIncidents(
            @AuthenticationPrincipal IntegrationPrincipal client,
            @RequestParam(required = false) UUID fleetId,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        client.require(IntegrationScope.INCIDENT_READ);
        return api.incidents(client.companyIds(), fleetId, upper(severity), from, page, size);
    }

    @PostMapping("/incidents")
    @Operation(operationId = "reportIncident", summary = "Déclarer un incident détecté par votre système")
    public Mono<ResponseEntity<IncidentView>> reportIncident(
            @AuthenticationPrincipal IntegrationPrincipal client,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody IncidentInput input) {
        client.require(IntegrationScope.INCIDENT_WRITE);
        requireIdempotencyKey(idempotencyKey);
        return api.reportIncident(new Caller(client.name(), client.companyIds()), input)
                .map(view -> ResponseEntity.status(HttpStatus.CREATED).body(view));
    }

    @GetMapping("/kpis/fleets/{fleetId}")
    @Operation(operationId = "getFleetKpis", summary = "Indicateurs d'une flotte sur la dernière période")
    public Mono<KpiView> getFleetKpis(@AuthenticationPrincipal IntegrationPrincipal client, @PathVariable UUID fleetId,
                                      @RequestParam(defaultValue = "MONTHLY") String period) {
        client.require(IntegrationScope.ANALYTICS_READ);
        return api.fleetKpis(client.companyIds(), fleetId, period);
    }

    static void requireIdempotencyKey(String key) {
        if (key == null || key.isBlank()) throw IntegrationException.idempotencyKeyRequired();
        try {
            UUID.fromString(key.trim());
        } catch (IllegalArgumentException e) {
            throw IntegrationException.idempotencyKeyRequired();
        }
    }

    private static String upper(String value) {
        return value == null || value.isBlank() ? null : value.trim().toUpperCase();
    }
}
