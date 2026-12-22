package com.yowyob.fleet.domain.exception;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Messages de conflit de poste lisibles : nom, plaque et créneau réel, jamais d'identifiant. */
class PlanningConflictMessageTest {

    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 11, 8, 0);

    @Test
    void driverConflict_sameDay() {
        assertEquals("Jean Mbarga a déjà un poste le 11/12/2026 de 08:00 à 17:00 sur DL-201-CC.",
                PlanningException.driverConflict("Jean Mbarga", "un poste", "DL-201-CC", START, START.plusHours(9)).getMessage());
    }

    @Test
    void driverConflict_overnightWithoutPartner() {
        assertEquals("Jean Mbarga a déjà une place d'équipier sur un trajet du 11/12/2026 à 22:00 au 12/12/2026 à 06:00.",
                PlanningException.driverConflict("Jean Mbarga", "une place d'équipier sur un trajet", null,
                        START.plusHours(14), START.plusHours(22)).getMessage());
    }

    @Test
    void vehicleConflict_tripWithoutReturn_andFallbacks() {
        assertEquals("Le véhicule DL-201-CC a déjà un trajet à partir du 11/12/2026 à 08:00 (sans retour prévu) avec Awa Bella.",
                PlanningException.vehicleConflict("DL-201-CC", "un trajet", "Awa Bella", START, null).getMessage());
        assertEquals("Ce véhicule a déjà un poste le 11/12/2026 de 08:00 à 17:00 avec un autre conducteur.",
                PlanningException.vehicleConflict("ce véhicule", "un poste", "Ce conducteur", START, START.plusHours(9)).getMessage());
    }
}
