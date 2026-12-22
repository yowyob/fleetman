package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.domain.ports.in.GeofenceAlertsUseCase;
import com.yowyob.fleet.domain.ports.in.GeofenceTrackingUseCase;
import com.yowyob.fleet.domain.ports.in.ManageFleetZonesUseCase;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.domain.ports.out.GeofencePlatformPort;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.GeofenceDtos.AlertResponse;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.GeofenceDtos.MarkedResponse;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.GeofenceDtos.ServiceStatusResponse;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.GeofenceDtos.TrackingStatusResponse;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.GeofenceDtos.ZoneRequest;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.GeofenceDtos.ZoneResponse;
import com.yowyob.fleet.infrastructure.config.OpenApiConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Géofencing : zones des flottes (appliquées par l'API Geofence aux véhicules suivis pendant leurs
 * trajets) et alertes reçues (sortie ou entrée de zone, excès de vitesse).
 */
@RestController
@RequestMapping("/api/v1/geofence")
@RequiredArgsConstructor
@Tag(name = OpenApiConfig.TAG_GEOFENCING)
@SecurityRequirement(name = "bearerAuth")
public class GeofenceController {

    private static final String MANAGERS = "hasAnyRole('FLEET_MANAGER', 'FLEET_ADMIN')";

    private final ManageFleetZonesUseCase zones;
    private final GeofenceAlertsUseCase alerts;
    private final GeofenceTrackingUseCase tracking;
    private final GeofencePlatformPort platform;

    @Value("${application.geofence-platform.alert-mode:poll}")
    private String alertMode;

    private static UUID actor(Authentication auth) {
        return ((AuthPort.UserDetail) auth.getPrincipal()).id();
    }

    @GetMapping("/status")
    @Operation(summary = "Suivi Geofence actif sur ce serveur")
    @PreAuthorize(MANAGERS)
    public Mono<ServiceStatusResponse> status() {
        return Mono.just(new ServiceStatusResponse(platform.enabled(), alertMode));
    }

    // ── Zones ─────────────────────────────────────────────────────────────────

    @GetMapping("/zones")
    @Operation(summary = "Zones d'une flotte, ou de toutes les flottes visibles")
    @PreAuthorize(MANAGERS)
    public Flux<ZoneResponse> list(@RequestParam(required = false) UUID fleetId, Authentication auth) {
        return zones.list(actor(auth), fleetId).map(ZoneResponse::of);
    }

    @GetMapping("/my-zones")
    @Operation(summary = "Zones de toutes les flottes visibles")
    @PreAuthorize(MANAGERS)
    public Flux<ZoneResponse> myZones(Authentication auth) {
        return zones.list(actor(auth), null).map(ZoneResponse::of);
    }

    @PostMapping("/zones")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Créer une zone",
            description = "Appliquée en arrière-plan aux véhicules de la flotte déjà suivis par Geofence.")
    @PreAuthorize(MANAGERS)
    public Mono<ZoneResponse> create(@RequestBody ZoneRequest request, Authentication auth) {
        return zones.create(actor(auth), request.toDomain()).map(ZoneResponse::of);
    }

    @GetMapping("/zones/{id}")
    @Operation(summary = "Détail d'une zone")
    @PreAuthorize(MANAGERS)
    public Mono<ZoneResponse> get(@PathVariable UUID id, Authentication auth) {
        return zones.get(actor(auth), id).map(ZoneResponse::of);
    }

    @PutMapping("/zones/{id}")
    @Operation(summary = "Modifier une zone (nom, forme, géométrie, déclenchement)")
    @PreAuthorize(MANAGERS)
    public Mono<ZoneResponse> update(@PathVariable UUID id, @RequestBody ZoneRequest request, Authentication auth) {
        return zones.update(actor(auth), id, request.toDomain()).map(ZoneResponse::of);
    }

    @PatchMapping("/zones/{id}/active")
    @Operation(summary = "Activer ou suspendre une zone")
    @PreAuthorize(MANAGERS)
    public Mono<ZoneResponse> setActive(@PathVariable UUID id, @RequestParam boolean value, Authentication auth) {
        return zones.setActive(actor(auth), id, value).map(ZoneResponse::of);
    }

    @DeleteMapping("/zones/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Supprimer une zone")
    @PreAuthorize(MANAGERS)
    public Mono<Void> delete(@PathVariable UUID id, Authentication auth) {
        return zones.delete(actor(auth), id);
    }

    // ── Alertes ───────────────────────────────────────────────────────────────

    @GetMapping("/alerts")
    @Operation(summary = "Alertes Geofence des flottes visibles, les plus récentes d'abord")
    @PreAuthorize(MANAGERS)
    public Flux<AlertResponse> alerts(@RequestParam(required = false) UUID fleetId,
                                      @RequestParam(required = false) UUID vehicleId,
                                      @RequestParam(defaultValue = "false") boolean unreadOnly,
                                      @RequestParam(defaultValue = "false") boolean withDuplicates,
                                      @RequestParam(defaultValue = "50") int limit,
                                      Authentication auth) {
        return alerts.list(actor(auth), fleetId, vehicleId, unreadOnly, withDuplicates, limit).map(AlertResponse::of);
    }

    @PatchMapping("/alerts/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Marquer une alerte comme lue")
    @PreAuthorize(MANAGERS)
    public Mono<Void> markRead(@PathVariable UUID id, Authentication auth) {
        return alerts.markRead(actor(auth), id);
    }

    @PatchMapping("/alerts/read-all")
    @Operation(summary = "Marquer comme lues toutes les alertes (d'une flotte, ou de toutes)")
    @PreAuthorize(MANAGERS)
    public Mono<MarkedResponse> markAllRead(@RequestParam(required = false) UUID fleetId, Authentication auth) {
        return alerts.markAllRead(actor(auth), fleetId).map(MarkedResponse::new);
    }

    // ── Suivi d'un véhicule ───────────────────────────────────────────────────

    @GetMapping("/vehicles/{vehicleId}/tracking")
    @Operation(summary = "État du suivi Geofence d'un véhicule")
    @PreAuthorize(MANAGERS)
    public Mono<TrackingStatusResponse> trackingStatus(@PathVariable UUID vehicleId, Authentication auth) {
        return tracking.status(actor(auth), vehicleId).map(TrackingStatusResponse::of);
    }
}
