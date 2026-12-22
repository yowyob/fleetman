package com.yowyob.fleet.domain.model;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Alerte Geofence rattachée à un véhicule FleetMan (sortie ou entrée de zone, excès de vitesse).
 *
 * @param duplicate même véhicule, même type, même zone dans les {@link #DUPLICATE_WINDOW} précédentes :
 *                  gardée pour l'historique, sans notification
 */
public record GeofenceAlert(
        UUID id,
        String remoteAlertId,
        UUID vehicleId,
        String vehiclePlate,
        UUID fleetId,
        UUID tripId,
        UUID zoneId,
        Kind kind,
        String zoneName,
        String severity,
        String triggerValue,
        String message,
        boolean duplicate,
        LocalDateTime occurredAt,
        LocalDateTime readAt
) {

    public enum Kind { ZONE_EXIT, ZONE_ENTRY, SPEED, OTHER }

    /** Geofence peut répéter une sortie de zone à chaque position tant que le véhicule reste dehors. */
    public static final Duration DUPLICATE_WINDOW = Duration.ofMinutes(15);

    /** Alerte telle que reçue de Geofence (webhook ou lecture de /v1/alertes). */
    public record Remote(
            String remoteAlertId,
            String objectId,
            String externalId,
            String ruleType,
            String parameterName,
            String parameterType,
            String severity,
            String message,
            String value,
            Instant occurredAt
    ) {}

    private static final Pattern ZONE_NAME = Pattern.compile("zone '([^']+)'");
    private static final Pattern MAXIMUM = Pattern.compile("maximum\\s+([0-9]+(?:[.,][0-9]+)?)");

    /** Type d'alerte déduit de la règle et du message (Geofence n'envoie pas de champ dédié). */
    public static Kind kindOf(Remote r, String speedParameterName) {
        String msg = r.message() == null ? "" : r.message().toLowerCase(Locale.ROOT);
        String rule = r.ruleType() == null ? "" : r.ruleType().toUpperCase(Locale.ROOT);
        boolean zoneRule = rule.contains("ZONE") || "GEOSPATIAL".equalsIgnoreCase(r.parameterType());
        if (zoneRule || msg.contains(" zone '")) {
            if (msg.contains("left") || msg.contains("sorti")) return Kind.ZONE_EXIT;
            if (msg.contains("entered") || msg.contains("entr")) return Kind.ZONE_ENTRY;
        }
        if (speedParameterName != null && speedParameterName.equalsIgnoreCase(r.parameterName())) return Kind.SPEED;
        return Kind.OTHER;
    }

    /** Nom de la zone cité dans le message (« … zone 'Dépôt Bonabéri' … »), ou null. */
    public static String zoneNameOf(String message) {
        if (message == null) return null;
        Matcher m = ZONE_NAME.matcher(message);
        return m.find() ? m.group(1) : null;
    }

    /** Message en français, qui nomme le véhicule (Geofence nomme le paramètre, en anglais). */
    public static String frenchMessage(Kind kind, String plate, String zoneName, Remote r) {
        String vehicle = plate == null || plate.isBlank() ? "Le véhicule" : "Le véhicule " + plate;
        return switch (kind) {
            case ZONE_EXIT -> vehicle + " est sorti de la zone « " + nz(zoneName) + " ».";
            case ZONE_ENTRY -> vehicle + " est entré dans la zone « " + nz(zoneName) + " ».";
            case SPEED -> {
                String limit = limitOf(r.message());
                yield vehicle + " roule à " + nz(r.value()) + " km/h"
                        + (limit == null ? "" : " (limite " + limit + " km/h)") + ".";
            }
            case OTHER -> vehicle + " : alerte Geofence" + (r.message() == null ? "." : " (" + r.message() + ").");
        };
    }

    static String limitOf(String message) {
        if (message == null) return null;
        Matcher m = MAXIMUM.matcher(message);
        if (!m.find()) return null;
        String v = m.group(1).replace(',', '.');
        return v.endsWith(".0") ? v.substring(0, v.length() - 2) : v;
    }

    private static String nz(String s) {
        return s == null || s.isBlank() ? "?" : s;
    }
}
