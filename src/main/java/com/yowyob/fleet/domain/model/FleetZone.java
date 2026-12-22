package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.exception.GeofenceException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Zone géographique d'une flotte (dépôt, site client, zone interdite…). FleetMan en garde la
 * géométrie ; elle est appliquée à chaque véhicule suivi de la flotte sur l'API Geofence, qui
 * signale l'entrée ou la sortie selon {@link #alertOn}.
 *
 * @param vertices sommets d'un polygone, dans l'ordre, sans répéter le premier à la fin
 */
public record FleetZone(
        UUID id,
        UUID fleetId,
        UUID managerId,
        String name,
        Shape shape,
        Double centerLat,
        Double centerLng,
        Double radiusM,
        List<LatLng> vertices,
        AlertOn alertOn,
        boolean active,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {

    public enum Shape { CIRCLE, POLYGON }

    /** EXIT : alerte quand le véhicule sort de la zone ; ENTRY : quand il y entre (zone interdite). */
    public enum AlertOn { EXIT, ENTRY }

    public record LatLng(double lat, double lng) {}

    public static final double MIN_RADIUS_M = 50;
    public static final double MAX_RADIUS_M = 50_000;
    public static final int MAX_VERTICES = 100;
    public static final int NAME_MAX = 120;
    /** Côtés du polygone qui remplace un cercle (voir {@link GeofenceZonePlan}). */
    public static final int CIRCLE_SIDES = 32;

    /** Contrôle la forme, les coordonnées et le nom ; renvoie la zone avec le nom nettoyé. */
    public FleetZone validated() {
        String clean = name == null ? "" : name.trim().replaceAll("\\s+", " ");
        if (clean.length() < 2 || clean.length() > NAME_MAX) {
            throw GeofenceException.invalidZone("le nom doit compter de 2 à " + NAME_MAX + " caractères.");
        }
        if (clean.contains("'")) {
            // Geofence cite le nom entre apostrophes dans ses alertes : on s'en sert pour retrouver la zone.
            throw GeofenceException.invalidZone("le nom ne peut pas contenir d'apostrophe.");
        }
        if (shape == null) throw GeofenceException.invalidZone("forme manquante (CIRCLE ou POLYGON).");
        if (alertOn == null) throw GeofenceException.invalidZone("précisez si l'alerte se déclenche à l'entrée ou à la sortie.");
        if (fleetId == null) throw GeofenceException.invalidZone("la zone doit appartenir à une flotte.");
        switch (shape) {
            case CIRCLE -> {
                if (centerLat == null || centerLng == null || !validCoordinates(centerLat, centerLng)) {
                    throw GeofenceException.invalidZone("centre du cercle invalide.");
                }
                if (radiusM == null || radiusM < MIN_RADIUS_M || radiusM > MAX_RADIUS_M) {
                    throw GeofenceException.invalidZone("le rayon doit être compris entre "
                            + (int) MIN_RADIUS_M + " m et " + (int) (MAX_RADIUS_M / 1000) + " km.");
                }
                return new FleetZone(id, fleetId, managerId, clean, shape, centerLat, centerLng, radiusM, List.of(),
                        alertOn, active, createdAt, updatedAt);
            }
            case POLYGON -> {
                List<LatLng> points = openRing(vertices);
                if (points.size() < 3) throw GeofenceException.invalidZone("un polygone a au moins 3 sommets.");
                if (points.size() > MAX_VERTICES) {
                    throw GeofenceException.invalidZone("au plus " + MAX_VERTICES + " sommets.");
                }
                for (LatLng p : points) {
                    if (!validCoordinates(p.lat(), p.lng())) throw GeofenceException.invalidZone("sommet hors des coordonnées valides.");
                }
                return new FleetZone(id, fleetId, managerId, clean, shape, null, null, null, List.copyOf(points),
                        alertOn, active, createdAt, updatedAt);
            }
            default -> throw GeofenceException.invalidZone("forme inconnue.");
        }
    }

    /** Polygone régulier inscrit dans le cercle (même centre, sommets sur le rayon). */
    public List<LatLng> circleAsPolygon(int sides) {
        if (shape != Shape.CIRCLE) return vertices;
        List<LatLng> out = new ArrayList<>(sides);
        double latRad = Math.toRadians(centerLat);
        double dLat = radiusM / 111_320.0;
        double dLng = radiusM / (111_320.0 * Math.max(Math.cos(latRad), 1e-6));
        for (int i = 0; i < sides; i++) {
            double a = 2 * Math.PI * i / sides;
            out.add(new LatLng(centerLat + dLat * Math.sin(a), centerLng + dLng * Math.cos(a)));
        }
        return out;
    }

    public static Shape parseShape(String value) {
        if (value == null) return null;
        String v = value.trim().toUpperCase(Locale.ROOT);
        if (v.startsWith("C")) return Shape.CIRCLE;
        if (v.startsWith("P")) return Shape.POLYGON;
        return null;
    }

    static boolean validCoordinates(double lat, double lng) {
        return lat >= -90 && lat <= 90 && lng >= -180 && lng <= 180 && !(lat == 0 && lng == 0);
    }

    /** Retire le dernier sommet s'il répète le premier (anneau fermé envoyé par la carte). */
    private static List<LatLng> openRing(List<LatLng> points) {
        if (points == null) return List.of();
        List<LatLng> out = new ArrayList<>(points);
        if (out.size() > 1 && out.get(0).equals(out.get(out.size() - 1))) out.remove(out.size() - 1);
        return out;
    }
}
