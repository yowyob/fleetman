package com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto;

import com.yowyob.fleet.domain.model.FleetZone;
import com.yowyob.fleet.domain.model.GeofenceAlert;
import com.yowyob.fleet.domain.ports.in.GeofenceTrackingUseCase;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Requêtes et réponses du géofencing (zones des flottes, alertes, état du suivi). */
public final class GeofenceDtos {

    private GeofenceDtos() {}

    @Schema(description = "Zone d'une flotte. Cercle : centre + rayon. Polygone : sommets [[lat, lng], …] (3 à 100).")
    public record ZoneRequest(
            @Schema(description = "Flotte de la zone (obligatoire à la création, ignorée en modification)") UUID fleetId,
            @Schema(example = "Dépôt Bonabéri") String name,
            @Schema(description = "CIRCLE ou POLYGON") String shape,
            @Schema(example = "4.07") Double centerLat,
            @Schema(example = "9.66") Double centerLng,
            @Schema(description = "Rayon en mètres (50 m à 50 km)", example = "800") Double radiusM,
            @Schema(description = "Sommets du polygone [[lat, lng], …]") List<List<Double>> vertices,
            @Schema(description = "EXIT : alerte à la sortie (dépôt, zone autorisée) ; ENTRY : à l'entrée (zone interdite)")
            String alertOn
    ) {
        public FleetZone toDomain() {
            List<FleetZone.LatLng> points = null;
            if (vertices != null) {
                points = new ArrayList<>(vertices.size());
                for (List<Double> p : vertices) {
                    if (p != null && p.size() >= 2 && p.get(0) != null && p.get(1) != null) {
                        points.add(new FleetZone.LatLng(p.get(0), p.get(1)));
                    }
                }
            }
            FleetZone.AlertOn on = null;
            if (alertOn != null && !alertOn.isBlank()) {
                on = "ENTRY".equalsIgnoreCase(alertOn.trim()) ? FleetZone.AlertOn.ENTRY : FleetZone.AlertOn.EXIT;
            }
            return new FleetZone(null, fleetId, null, name, FleetZone.parseShape(shape), centerLat, centerLng, radiusM,
                    points, on, true, null, null);
        }
    }

    public record ZoneResponse(
            UUID id,
            UUID fleetId,
            String name,
            String shape,
            Double centerLat,
            Double centerLng,
            Double radiusM,
            List<List<Double>> vertices,
            String alertOn,
            boolean active,
            LocalDateTime createdAt,
            LocalDateTime updatedAt
    ) {
        public static ZoneResponse of(FleetZone z) {
            List<List<Double>> pts = new ArrayList<>();
            if (z.vertices() != null) for (FleetZone.LatLng p : z.vertices()) pts.add(List.of(p.lat(), p.lng()));
            return new ZoneResponse(z.id(), z.fleetId(), z.name(), z.shape().name(), z.centerLat(), z.centerLng(),
                    z.radiusM(), pts, z.alertOn().name(), z.active(), z.createdAt(), z.updatedAt());
        }
    }

    public record AlertResponse(
            UUID id,
            UUID vehicleId,
            String vehiclePlate,
            UUID fleetId,
            UUID tripId,
            UUID zoneId,
            @Schema(description = "ZONE_EXIT, ZONE_ENTRY, SPEED ou OTHER") String kind,
            String zoneName,
            String severity,
            String triggerValue,
            String message,
            boolean duplicate,
            LocalDateTime occurredAt,
            LocalDateTime readAt
    ) {
        public static AlertResponse of(GeofenceAlert a) {
            return new AlertResponse(a.id(), a.vehicleId(), a.vehiclePlate(), a.fleetId(), a.tripId(), a.zoneId(),
                    a.kind().name(), a.zoneName(), a.severity(), a.triggerValue(), a.message(), a.duplicate(),
                    a.occurredAt(), a.readAt());
        }
    }

    public record TrackingStatusResponse(
            boolean enabled,
            boolean tracked,
            boolean zonesUpToDate,
            Instant zonesSyncedAt,
            Instant lastPositionAt,
            String lastError
    ) {
        public static TrackingStatusResponse of(GeofenceTrackingUseCase.TrackingStatus s) {
            return new TrackingStatusResponse(s.enabled(), s.tracked(), s.zonesUpToDate(), s.zonesSyncedAt(),
                    s.lastPositionAt(), s.lastError());
        }
    }

    @Schema(description = "Suivi Geofence actif sur ce serveur, et mode de réception des alertes (webhook, poll, both)")
    public record ServiceStatusResponse(boolean enabled, String alertMode) {}

    public record MarkedResponse(long updated) {}
}
