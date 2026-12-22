package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.exception.TripCrewException;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Règles pures de l'équipage d'un trajet.
 * <ul>
 *   <li>au plus {@value #MAX_MEMBERS} équipiers, dont au plus un second chauffeur (CO_DRIVER) ;</li>
 *   <li>le second chauffeur est un chauffeur de la flotte ; un assistant est un chauffeur de la flotte ou une
 *       personne externe (nom + téléphone) ;</li>
 *   <li>une même personne n'apparaît qu'une fois (ni deux fois dans l'équipage, ni chauffeur principal) ;</li>
 *   <li>composition modifiable tant que le trajet est planifié ; pendant le trajet, seul un retrait motivé
 *       est possible ;</li>
 *   <li>places : chauffeur + équipiers + passagers du manifeste ≤ places du véhicule (si connues).</li>
 * </ul>
 */
public final class TripCrewRules {

    public static final String CO_DRIVER = "CO_DRIVER";
    public static final String ASSISTANT = "ASSISTANT";
    public static final int MAX_MEMBERS = 3;
    public static final int MAX_REASON = 500;

    private TripCrewRules() {}

    public static String normalizeRole(String role) {
        String r = role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
        if (!CO_DRIVER.equals(r) && !ASSISTANT.equals(r)) throw TripCrewException.invalidRole();
        return r;
    }

    /** Composition modifiable (ajout) : trajet planifié seulement. */
    public static boolean canAdd(String tripStatus) {
        return "SCHEDULED".equals(tripStatus);
    }

    /** Retrait possible : trajet planifié (motif facultatif) ou en cours (motif obligatoire). */
    public static void assertRemovable(String tripStatus, String reason) {
        if ("SCHEDULED".equals(tripStatus)) return;
        if (!"DEPARTED".equals(tripStatus) && !"ARRIVED".equals(tripStatus)) throw TripCrewException.notRemovable();
        if (reason == null || reason.isBlank()) throw TripCrewException.removalReasonRequired();
    }

    /**
     * Vérifie l'ajout d'un équipier à la composition actuelle (équipiers actifs). Pour une personne
     * externe, renvoie le nom et le téléphone nettoyés.
     */
    public static void assertCanJoin(List<TripCrewMember> current, String role, UUID driverId, UUID principalDriverId) {
        List<TripCrewMember> active = current.stream().filter(TripCrewMember::active).toList();
        if (CO_DRIVER.equals(role) && driverId == null) throw TripCrewException.coDriverMustBeDriver();
        if (driverId != null && (driverId.equals(principalDriverId)
                || active.stream().anyMatch(m -> driverId.equals(m.driverId())))) {
            throw TripCrewException.alreadyOnTrip();
        }
        if (CO_DRIVER.equals(role) && active.stream().anyMatch(TripCrewMember::coDriver)) {
            throw TripCrewException.coDriverAlreadySet();
        }
        if (active.size() >= MAX_MEMBERS) throw TripCrewException.full(MAX_MEMBERS);
    }

    /** Nom d'une personne externe : obligatoire, 2 à 150 caractères. */
    public static String externalName(String name) {
        String n = name == null ? "" : name.trim().replaceAll("\\s+", " ");
        if (n.length() < 2 || n.length() > 150) throw TripCrewException.externalIdentityRequired();
        return n;
    }

    /** Téléphone d'une personne externe : chiffres, espaces, +, -, points ; 6 à 15 chiffres. */
    public static String externalPhone(String phone) {
        String p = phone == null ? "" : phone.trim();
        if (!p.matches("[+0-9 ().-]{6,30}")) throw TripCrewException.externalIdentityRequired();
        long digits = p.chars().filter(Character::isDigit).count();
        if (digits < 6 || digits > 15) throw TripCrewException.externalIdentityRequired();
        return p;
    }

    /** Personnes à bord : chauffeur principal + équipiers + passagers du manifeste. */
    public static int peopleOnBoard(int crewMembers, int passengers) {
        return 1 + Math.max(0, crewMembers) + Math.max(0, passengers);
    }

    /** Places du véhicule respectées (ignoré si le nombre de places n'est pas connu). */
    public static void assertSeats(Integer seats, int crewMembers, int passengers) {
        if (seats == null || seats <= 0) return;
        int needed = peopleOnBoard(crewMembers, passengers);
        if (needed > seats) throw TripCrewException.seatsExceeded(needed, seats);
    }

    public static String reason(String reason) {
        if (reason == null || reason.isBlank()) return null;
        String r = reason.trim();
        return r.length() > MAX_REASON ? r.substring(0, MAX_REASON) : r;
    }
}
