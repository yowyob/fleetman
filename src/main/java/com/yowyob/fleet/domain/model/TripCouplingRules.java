package com.yowyob.fleet.domain.model;

import java.util.Locale;
import java.util.Set;

/**
 * Attelage d'une remorque : une remorque ne roule jamais seule, elle est attelée au véhicule tracteur
 * d'un trajet. Deux sortes : TRAILER (remorque, permis E) que tractent un camion ou un tracteur routier,
 * et LIGHT_TRAILER (remorque légère, permis B) que tractent aussi un pickup. Le permis exigé de qui
 * conduit l'ensemble est la catégorie du type de la remorque.
 */
public final class TripCouplingRules {

    public static final String TRAILER_TYPE = "TRAILER";
    public static final String LIGHT_TRAILER_TYPE = "LIGHT_TRAILER";

    /** Types de véhicules qui tractent toute remorque. */
    public static final Set<String> HEAVY_TOWING_TYPES = Set.of("TRUCK", "TRACTOR");
    /** Types de véhicules qui ne tractent qu'une remorque légère. */
    public static final Set<String> LIGHT_TOWING_TYPES = Set.of("PICKUP");

    private TripCouplingRules() {
    }

    /** Remorque ou remorque légère : jamais le véhicule d'un trajet. */
    public static boolean isTrailer(String vehicleTypeCode) {
        String code = normalize(vehicleTypeCode);
        return TRAILER_TYPE.equals(code) || LIGHT_TRAILER_TYPE.equals(code);
    }

    public static boolean isLightTrailer(String vehicleTypeCode) {
        return LIGHT_TRAILER_TYPE.equals(normalize(vehicleTypeCode));
    }

    /** Ce véhicule peut-il tracter au moins une sorte de remorque ? */
    public static boolean canTow(String vehicleTypeCode) {
        String code = normalize(vehicleTypeCode);
        return code != null && (HEAVY_TOWING_TYPES.contains(code) || LIGHT_TOWING_TYPES.contains(code));
    }

    /** Ce véhicule peut-il tracter cette remorque ? Le pickup ne tracte qu'une remorque légère. */
    public static boolean canTow(String vehicleTypeCode, String trailerTypeCode) {
        String code = normalize(vehicleTypeCode);
        if (code == null || !isTrailer(trailerTypeCode)) return false;
        if (HEAVY_TOWING_TYPES.contains(code)) return true;
        return LIGHT_TOWING_TYPES.contains(code) && isLightTrailer(trailerTypeCode);
    }

    private static String normalize(String code) {
        return code == null ? null : code.trim().toUpperCase(Locale.ROOT);
    }
}
