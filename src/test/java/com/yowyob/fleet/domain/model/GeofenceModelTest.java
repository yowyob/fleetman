package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.exception.GeofenceException;
import com.yowyob.fleet.domain.model.FleetZone.AlertOn;
import com.yowyob.fleet.domain.model.FleetZone.LatLng;
import com.yowyob.fleet.domain.model.FleetZone.Shape;
import com.yowyob.fleet.domain.model.GeofenceAlert.Kind;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GeofenceModelTest {

    private static final UUID FLEET = UUID.randomUUID();

    private static FleetZone circle(String name, double radius) {
        return new FleetZone(null, FLEET, null, name, Shape.CIRCLE, 4.07, 9.66, radius, null, AlertOn.EXIT, true, null, null);
    }

    private static FleetZone polygon(String name, List<LatLng> vertices) {
        return new FleetZone(null, FLEET, null, name, Shape.POLYGON, null, null, null, vertices, AlertOn.ENTRY, true, null, null);
    }

    private static final List<LatLng> SQUARE = List.of(
            new LatLng(4.0, 9.65), new LatLng(4.0, 9.8), new LatLng(4.12, 9.8), new LatLng(4.12, 9.65));

    // ── Zones ─────────────────────────────────────────────────────────────────

    @Test
    void circle_is_validated_and_name_cleaned() {
        FleetZone z = circle("  Dépôt   Bonabéri ", 800).validated();
        assertEquals("Dépôt Bonabéri", z.name());
        assertEquals(List.of(), z.vertices());
    }

    @Test
    void circle_radius_bounds() {
        assertThrows(GeofenceException.class, () -> circle("Dépôt", 10).validated());
        assertThrows(GeofenceException.class, () -> circle("Dépôt", 60_000).validated());
    }

    @Test
    void name_with_apostrophe_is_refused_because_alerts_quote_it() {
        assertThrows(GeofenceException.class, () -> circle("Site d'Akwa", 500).validated());
    }

    @Test
    void polygon_closed_ring_is_opened_and_needs_three_vertices() {
        List<LatLng> closed = new java.util.ArrayList<>(SQUARE);
        closed.add(SQUARE.get(0));
        assertEquals(4, polygon("Zone Douala", closed).validated().vertices().size());
        assertThrows(GeofenceException.class, () -> polygon("Zone", SQUARE.subList(0, 2)).validated());
    }

    @Test
    void zone_needs_a_fleet() {
        FleetZone noFleet = new FleetZone(null, null, null, "Dépôt", Shape.CIRCLE, 4.07, 9.66, 800.0, null,
                AlertOn.EXIT, true, null, null);
        assertThrows(GeofenceException.class, noFleet::validated);
    }

    @Test
    void circle_as_polygon_keeps_vertices_on_the_radius() {
        FleetZone z = circle("Dépôt", 1000).validated();
        List<LatLng> pts = z.circleAsPolygon(32);
        assertEquals(32, pts.size());
        for (LatLng p : pts) {
            double dLat = (p.lat() - 4.07) * 111_320;
            double dLng = (p.lng() - 9.66) * 111_320 * Math.cos(Math.toRadians(4.07));
            assertEquals(1000, Math.hypot(dLat, dLng), 1.0);
        }
    }

    // ── Plan envoyé à Geofence (contournement P13) ────────────────────────────

    @Test
    void only_first_active_circle_stays_a_circle_others_become_polygons() {
        FleetZone c1 = circle("Dépôt", 800).validated();
        FleetZone c2 = circle("Port", 500).validated();
        FleetZone p1 = polygon("Zone Douala", SQUARE).validated();
        FleetZone off = new FleetZone(null, FLEET, null, "Inactive", Shape.CIRCLE, 4.0, 9.0, 300.0, null,
                AlertOn.EXIT, false, null, null);
        GeofenceZonePlan plan = GeofenceZonePlan.of(List.of(off, c1, p1, c2));
        assertEquals(1, plan.circles().size());
        assertEquals("Dépôt", plan.circles().get(0).name());
        assertEquals(List.of("Zone Douala", "Port"), plan.polygons().stream().map(GeofenceZonePlan.Polygon::name).toList());
        assertEquals(FleetZone.CIRCLE_SIDES, plan.polygons().get(1).vertices().size());
    }

    // ── Alertes ───────────────────────────────────────────────────────────────

    private static GeofenceAlert.Remote remote(String rule, String param, String type, String message, String value) {
        return new GeofenceAlert.Remote("a1", "o1", null, rule, param, type, "critique", message, value, Instant.now());
    }

    @Test
    void exit_alert_from_webhook_is_recognised_with_its_zone() {
        GeofenceAlert.Remote r = remote("CIRCLE_ZONE", "Position GPS", null,
                "Object 'Position GPS' left the authorized circular zone 'Depot Bonaberi' (4712 m from centre, radius 800 m)", null);
        assertEquals(Kind.ZONE_EXIT, GeofenceAlert.kindOf(r, "Vitesse"));
        assertEquals("Depot Bonaberi", GeofenceAlert.zoneNameOf(r.message()));
        assertEquals("Le véhicule LT-123-AB est sorti de la zone « Depot Bonaberi ».",
                GeofenceAlert.frenchMessage(Kind.ZONE_EXIT, "LT-123-AB", "Depot Bonaberi", r));
    }

    @Test
    void entry_alert_from_polled_list_is_recognised() {
        GeofenceAlert.Remote r = remote(null, "Position GPS", "GEOSPATIAL",
                "Object 'Position GPS' entered the forbidden polygon zone 'Zone Bassa'", "4.045,9.74");
        assertEquals(Kind.ZONE_ENTRY, GeofenceAlert.kindOf(r, "Vitesse"));
        assertEquals("Zone Bassa", GeofenceAlert.zoneNameOf(r.message()));
    }

    @Test
    void speed_alert_gives_value_and_limit() {
        GeofenceAlert.Remote r = remote("SEUIL_SIMPLE", "Vitesse", "NUMERIC", "Parameter 'Vitesse' value 95 is above the maximum 80", "95");
        assertEquals(Kind.SPEED, GeofenceAlert.kindOf(r, "Vitesse"));
        assertNull(GeofenceAlert.zoneNameOf("no zone here"));
        assertEquals("Le véhicule LT-1 roule à 95 km/h (limite 80 km/h).",
                GeofenceAlert.frenchMessage(Kind.SPEED, "LT-1", null, r));
        assertEquals("80", GeofenceAlert.limitOf("value 95 is above the maximum 80.0"));
    }

    @Test
    void unknown_alert_is_other() {
        GeofenceAlert.Remote r = remote("TENDANCE", "Carburant", "NUMERIC", "trend", "3");
        assertEquals(Kind.OTHER, GeofenceAlert.kindOf(r, "Vitesse"));
        assertTrue(GeofenceAlert.frenchMessage(Kind.OTHER, null, null, r).startsWith("Le véhicule : alerte Geofence"));
    }
}
