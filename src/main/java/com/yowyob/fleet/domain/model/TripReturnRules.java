package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.exception.TripClosureException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Règles pures de la clôture en deux temps (déclaration du retour par le chauffeur, contrôle par le
 * gestionnaire) : bornes des relevés et de l'heure, distance du tracé GPS et signaux d'anomalie.
 */
public final class TripReturnRules {

    /** Écart toléré entre la distance déclarée et le tracé GPS : le plus grand de 10 km et 30 %. */
    static final double GPS_TOLERANCE_KM = 10;
    static final double GPS_TOLERANCE_RATIO = 0.30;
    /** Consommation hors norme : au-delà de 1,5 fois ou en deçà de la moitié de la moyenne du véhicule. */
    static final double HIGH_RATIO = 1.5;
    static final double LOW_RATIO = 0.5;
    /** Sans moyenne connue pour le véhicule : plafond de vraisemblance (L/100 km). */
    static final double DEFAULT_MAX_L_PER_100 = 40;
    /** En deçà de cette distance, la consommation aux 100 km n'est pas significative. */
    static final double MIN_DISTANCE_FOR_RATE_KM = 10;

    private TripReturnRules() {}

    /** Signal d'anomalie montré au gestionnaire avant validation. */
    public record Signal(String code, String message) {}

    /**
     * Heure de retour déclarée (saisie hors ligne possible) : gardée si elle est connue, bornée entre
     * le départ réel et maintenant.
     */
    public static LocalDateTime boundReturnedAt(LocalDateTime requested, LocalDateTime departedAt, LocalDateTime now) {
        LocalDateTime at = requested == null || requested.isAfter(now) ? now : requested;
        return departedAt != null && at.isBefore(departedAt) ? departedAt : at;
    }

    /** Heure corrigée par le gestionnaire : refusée (et non bornée) si hors de [départ, maintenant]. */
    public static void checkCorrectedReturnedAt(LocalDateTime at, LocalDateTime departedAt, LocalDateTime now) {
        if (at.isAfter(now.plusMinutes(1)) || (departedAt != null && at.isBefore(departedAt))) {
            throw TripClosureException.returnBeforeDeparture();
        }
    }

    /**
     * Index kilométrique de retour : au moins l'index de départ et, s'il est fourni, le dernier relevé
     * du compteur du véhicule.
     */
    public static void checkKm(BigDecimal km, BigDecimal departureKm, BigDecimal odometer) {
        if (departureKm != null && km.compareTo(departureKm) < 0) {
            throw TripClosureException.kmBelowDeparture(departureKm);
        }
        if (odometer != null && km.compareTo(odometer) < 0) {
            throw TripClosureException.kmBelowOdometer(odometer);
        }
    }

    public static void checkFuelTank(BigDecimal fuel, BigDecimal tankCapacity) {
        if (tankCapacity != null && tankCapacity.signum() > 0 && fuel.compareTo(tankCapacity) > 0) {
            throw TripClosureException.fuelExceedsTank(tankCapacity);
        }
    }

    public static BigDecimal distance(BigDecimal returnKm, BigDecimal departureKm) {
        return returnKm == null || departureKm == null ? null : returnKm.subtract(departureKm);
    }

    /** Longueur du tracé GPS (km), null s'il a moins de deux points. */
    public static Double gpsDistanceKm(List<TripTracking.PositionPoint> points) {
        if (points == null || points.size() < 2) return null;
        double total = 0;
        for (int i = 1; i < points.size(); i++) {
            var a = points.get(i - 1);
            var b = points.get(i);
            total += haversineKm(a.lat(), a.lng(), b.lat(), b.lng());
        }
        return total;
    }

    static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * r * Math.asin(Math.sqrt(h));
    }

    /**
     * Signaux pour le gestionnaire.
     *
     * @param gpsTruncated le tracé ne garde que les derniers points : il peut sous-estimer la distance,
     *                     seule une distance déclarée inférieure au tracé est alors signalée
     * @param averageLPer100 consommation moyenne du véhicule (L/100 km), null si inconnue
     */
    public static List<Signal> signals(BigDecimal distanceKm, Double gpsKm, boolean gpsTruncated,
                                       BigDecimal fuelConsumed, BigDecimal averageLPer100) {
        List<Signal> out = new ArrayList<>();
        if (distanceKm != null && gpsKm != null && gpsKm >= 1) {
            double declared = distanceKm.doubleValue();
            double tolerance = Math.max(GPS_TOLERANCE_KM, gpsKm * GPS_TOLERANCE_RATIO);
            String gps = fmt(gpsKm);
            if (declared - gpsKm > tolerance && !gpsTruncated) {
                out.add(new Signal("DISTANCE_ABOVE_GPS", "Distance déclarée (" + fmt(declared)
                    + " km) nettement supérieure au tracé GPS (" + gps + " km)."));
            } else if (gpsKm - declared > tolerance) {
                out.add(new Signal("DISTANCE_BELOW_GPS", "Distance déclarée (" + fmt(declared)
                    + " km) nettement inférieure au tracé GPS (" + gps + " km)."));
            }
        }
        if (distanceKm != null && fuelConsumed != null) {
            double km = distanceKm.doubleValue();
            double liters = fuelConsumed.doubleValue();
            if (km < 1 && liters > 5) {
                out.add(new Signal("CONSUMPTION_WITHOUT_DISTANCE",
                    fmt(liters) + " L consommés sans distance parcourue."));
            } else if (km >= MIN_DISTANCE_FOR_RATE_KM) {
                double rate = liters * 100 / km;
                double ref = averageLPer100 != null ? averageLPer100.doubleValue() : 0;
                if (ref > 0 && rate > ref * HIGH_RATIO) {
                    out.add(new Signal("CONSUMPTION_HIGH", "Consommation de " + fmt(rate)
                        + " L/100 km, au-dessus de la moyenne du véhicule (" + fmt(ref) + " L/100 km)."));
                } else if (ref > 0 && rate < ref * LOW_RATIO) {
                    out.add(new Signal("CONSUMPTION_LOW", "Consommation de " + fmt(rate)
                        + " L/100 km, très en dessous de la moyenne du véhicule (" + fmt(ref) + " L/100 km)."));
                } else if (ref <= 0 && rate > DEFAULT_MAX_L_PER_100) {
                    out.add(new Signal("CONSUMPTION_HIGH", "Consommation de " + fmt(rate) + " L/100 km, inhabituelle."));
                }
            }
        }
        return out;
    }

    /** Consommation aux 100 km, null si la distance est trop courte pour être significative. */
    public static BigDecimal ratePer100(BigDecimal distanceKm, BigDecimal fuelConsumed) {
        if (distanceKm == null || fuelConsumed == null || distanceKm.doubleValue() < MIN_DISTANCE_FOR_RATE_KM) return null;
        return fuelConsumed.multiply(BigDecimal.valueOf(100)).divide(distanceKm, 1, RoundingMode.HALF_UP);
    }

    private static String fmt(double value) {
        return BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}
