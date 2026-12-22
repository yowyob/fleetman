package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.model.FleetZone.LatLng;

import java.util.ArrayList;
import java.util.List;

/**
 * Zones à appliquer sur l'objet Geofence d'un véhicule.
 *
 * <p>Contournement d'une limite de l'API Geofence (rapport du 11/12/2026, P13) : sur un même objet,
 * seul le premier cercle est évalué, alors que tous les polygones le sont. Le premier cercle actif
 * reste donc un cercle ; les suivants sont envoyés comme polygones de {@link FleetZone#CIRCLE_SIDES}
 * côtés. Quand Geofence sera corrigé, il suffira d'envoyer tous les cercles tels quels.
 */
public record GeofenceZonePlan(List<Circle> circles, List<Polygon> polygons) {

    public record Circle(String name, double centerLat, double centerLng, double radiusM, FleetZone.AlertOn alertOn) {}

    public record Polygon(String name, List<LatLng> vertices, FleetZone.AlertOn alertOn) {}

    public static GeofenceZonePlan of(List<FleetZone> zones) {
        List<Circle> circles = new ArrayList<>();
        List<Polygon> polygons = new ArrayList<>();
        for (FleetZone z : zones) {
            if (!z.active() || z.shape() == null) continue;
            if (z.shape() == FleetZone.Shape.CIRCLE) {
                if (circles.isEmpty()) {
                    circles.add(new Circle(z.name(), z.centerLat(), z.centerLng(), z.radiusM(), z.alertOn()));
                } else {
                    polygons.add(new Polygon(z.name(), z.circleAsPolygon(FleetZone.CIRCLE_SIDES), z.alertOn()));
                }
            } else {
                polygons.add(new Polygon(z.name(), z.vertices(), z.alertOn()));
            }
        }
        return new GeofenceZonePlan(List.copyOf(circles), List.copyOf(polygons));
    }
}
