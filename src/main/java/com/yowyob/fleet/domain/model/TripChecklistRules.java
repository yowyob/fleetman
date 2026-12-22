package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.exception.TripChecklistException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Règles de la check-list avant départ : liste standard des points, validation des réponses,
 * résultat (OK, défauts mineurs, défaut grave) et effet sur le départ du trajet.
 */
public final class TripChecklistRules {

    /** La check-list s'ouvre 12 h avant le départ prévu. */
    public static final int OPENS_HOURS_BEFORE = 12;
    public static final int MAX_COMMENT = 500;
    public static final int MAX_REASON = 500;
    private static final String FILE_PREFIX = "/api/v1/files/";

    public static final String OK = "OK";
    public static final String DEFECT = "DEFECT";
    public static final String NOT_APPLICABLE = "NOT_APPLICABLE";
    public static final String MINOR = "MINOR";
    public static final String MAJOR = "MAJOR";

    public static final String RESULT_OK = "OK";
    public static final String RESULT_MINOR = "MINOR_DEFECTS";
    public static final String RESULT_MAJOR = "MAJOR_DEFECTS";

    public static final String AUTHORIZED = "AUTHORIZED";
    public static final String VEHICLE_IMMOBILIZED = "VEHICLE_IMMOBILIZED";
    public static final Set<String> DECISIONS = Set.of(AUTHORIZED, VEHICLE_IMMOBILIZED);

    /** Point contrôlé sur le véhicule du trajet, ou sur la remorque attelée. */
    public static final String TARGET_VEHICLE = "VEHICLE";
    public static final String TARGET_TRAILER = "TRAILER";

    /**
     * Point de contrôle ; {@code notApplicableAllowed} : « sans objet » accepté ;
     * {@code target} : VEHICLE (véhicule du trajet) ou TRAILER (remorque attelée).
     */
    public record Item(String code, String label, boolean notApplicableAllowed, String target) {
        public Item(String code, String label, boolean notApplicableAllowed) {
            this(code, label, notApplicableAllowed, TARGET_VEHICLE);
        }
    }

    /** Famille de véhicule qui fixe la liste des points (déduite du code du type de véhicule). */
    public enum Profile { LIGHT, MOTORCYCLE, BUS, HEAVY }

    private static final Item TYRES = new Item("TYRES", "Pneus", false);
    private static final Item LIGHTS = new Item("LIGHTS", "Feux, clignotants", false);
    private static final Item BRAKES = new Item("BRAKES", "Freins", false);
    private static final Item FLUIDS = new Item("FLUIDS", "Huile, liquide de refroidissement, lave-glace", false);
    private static final Item WIPERS_MIRRORS = new Item("WIPERS_MIRRORS", "Essuie-glaces, rétroviseurs", false);
    private static final Item DASHBOARD = new Item("DASHBOARD_WARNINGS", "Voyants du tableau de bord", false);
    private static final Item BODYWORK = new Item("BODYWORK", "Carrosserie, vitres", false);
    private static final Item SAFETY_KIT = new Item("SAFETY_KIT", "Extincteur, triangle, gilet, trousse de secours", false);
    private static final Item DOCS = new Item("ON_BOARD_DOCS", "Assurance, carte grise, visite technique à bord", false);
    private static final Item SPARE = new Item("SPARE_WHEEL_TOOLS", "Roue de secours, cric", false);
    private static final Item CLEAN = new Item("CABIN_CLEAN", "Propreté", false);
    private static final Item LOAD = new Item("LOAD_SECURED", "Chargement arrimé", true);

    /** Moto : pas d'essuie-glaces, de roue de secours ni de triangle ; casque, chaîne, klaxon. */
    private static final List<Item> MOTORCYCLE_ITEMS = List.of(
            TYRES, LIGHTS, BRAKES,
            new Item("MOTO_FLUIDS", "Huile, liquide de frein", false),
            new Item("MIRRORS", "Rétroviseurs", false),
            new Item("HORN", "Klaxon", false),
            new Item("CHAIN", "Chaîne, transmission", false),
            DASHBOARD,
            new Item("HELMETS", "Casques (conducteur et passager), gants", false),
            DOCS,
            LOAD);

    /** Bus : sécurité des passagers (portes, issues de secours, sièges et ceintures), bagages en soute. */
    private static final List<Item> BUS_ITEMS = List.of(
            TYRES, LIGHTS, BRAKES, FLUIDS, WIPERS_MIRRORS, DASHBOARD, BODYWORK, SAFETY_KIT, DOCS, SPARE,
            new Item("PASSENGER_DOORS", "Portes passagers (ouverture, fermeture)", false),
            new Item("EMERGENCY_EXITS", "Issues de secours, marteaux brise-vitre", false),
            new Item("SEATS_BELTS", "Sièges et ceintures des passagers", false),
            CLEAN,
            new Item("LUGGAGE_SECURED", "Bagages en soute rangés", true));

    /** Camion et tracteur routier : chronotachygraphe, caisse ou plateau (sans objet pour un tracteur seul). */
    private static final List<Item> HEAVY_ITEMS = List.of(
            TYRES, LIGHTS, BRAKES, FLUIDS, WIPERS_MIRRORS, DASHBOARD, BODYWORK, SAFETY_KIT, DOCS, SPARE,
            new Item("TACHOGRAPH", "Chronotachygraphe (carte ou disque)", false),
            new Item("CARGO_BODY", "Caisse, plateau, hayon, bâche", true),
            CLEAN, LOAD);

    /** Points de la remorque attelée, ajoutés à la liste du véhicule tracteur. */
    private static final List<Item> TRAILER_ITEMS = List.of(
            new Item("COUPLING", "Attelage (sellette ou boule, verrou, béquilles relevées)", false, TARGET_TRAILER),
            new Item("TRAILER_CONNECTIONS", "Raccords électriques et d'air de la remorque", false, TARGET_TRAILER),
            new Item("TRAILER_TYRES", "Pneus de la remorque", false, TARGET_TRAILER),
            new Item("TRAILER_LIGHTS", "Feux, plaque et catadioptres de la remorque", false, TARGET_TRAILER),
            new Item("TRAILER_BRAKES", "Freins et frein de parc de la remorque", false, TARGET_TRAILER),
            new Item("TRAILER_BODY", "Caisse, portes, bâche de la remorque", true, TARGET_TRAILER),
            new Item("TRAILER_DOCS", "Carte grise et assurance de la remorque", false, TARGET_TRAILER),
            new Item("TRAILER_LOAD", "Chargement de la remorque arrimé", true, TARGET_TRAILER));

    /** Liste d'un véhicule léger (voiture, SUV, pickup, fourgonnette) : la liste historique. */
    public static final List<Item> ITEMS = List.of(
            TYRES, LIGHTS, BRAKES, FLUIDS, WIPERS_MIRRORS, DASHBOARD, BODYWORK, SAFETY_KIT, DOCS, SPARE, CLEAN, LOAD);

    private static final Map<String, Item> BY_CODE = new LinkedHashMap<>();
    static {
        for (List<Item> list : List.of(ITEMS, MOTORCYCLE_ITEMS, BUS_ITEMS, HEAVY_ITEMS, TRAILER_ITEMS)) {
            list.forEach(i -> BY_CODE.putIfAbsent(i.code(), i));
        }
    }

    /** Famille du véhicule selon le code de son type (inconnu ou absent : véhicule léger). */
    public static Profile profileOf(String vehicleTypeCode) {
        if (vehicleTypeCode == null) return Profile.LIGHT;
        return switch (vehicleTypeCode.trim().toUpperCase(Locale.ROOT)) {
            case "BIKE", "MOTO", "MOTORCYCLE", "SCOOTER" -> Profile.MOTORCYCLE;
            case "BUS", "MINIBUS", "COACH" -> Profile.BUS;
            case "TRUCK", "TRACTOR" -> Profile.HEAVY;
            default -> Profile.LIGHT;
        };
    }

    /** Points à contrôler pour ce type de véhicule, plus ceux de la remorque si une remorque est attelée. */
    public static List<Item> itemsFor(String vehicleTypeCode, boolean withTrailer) {
        List<Item> base = switch (profileOf(vehicleTypeCode)) {
            case MOTORCYCLE -> MOTORCYCLE_ITEMS;
            case BUS -> BUS_ITEMS;
            case HEAVY -> HEAVY_ITEMS;
            case LIGHT -> ITEMS;
        };
        if (!withTrailer) return base;
        List<Item> all = new ArrayList<>(base);
        all.addAll(TRAILER_ITEMS);
        return List.copyOf(all);
    }

    /** Le point porte-t-il sur la remorque attelée ? */
    public static boolean isTrailerItem(String code) {
        Item item = code == null ? null : BY_CODE.get(code);
        return item != null && TARGET_TRAILER.equals(item.target());
    }

    /** Réponse à un point. */
    public record Answer(String itemCode, String status, String severity, String comment, String photoUrl) {}

    /** Réponses validées et normalisées (ordre de la liste standard) et résultat global. */
    public record Evaluation(List<Answer> answers, String result) {}

    /**
     * État de la check-list vis-à-vis du départ.
     * MISSING : aucune ; OUTDATED : faite sur un autre véhicule ; WAIVED : départ sans check-list accordé ;
     * OK / MINOR_DEFECTS : départ autorisé ; MAJOR_PENDING : défaut grave en attente de décision ;
     * AUTHORIZED : défaut grave, départ autorisé ; VEHICLE_IMMOBILIZED : véhicule immobilisé (changer de véhicule).
     */
    public enum State { MISSING, OUTDATED, WAIVED, OK, MINOR_DEFECTS, MAJOR_PENDING, AUTHORIZED, VEHICLE_IMMOBILIZED }

    public record Verdict(State state, boolean departureAllowed) {}

    private TripChecklistRules() {
    }

    public static LocalDateTime opensAt(LocalDateTime plannedStart) {
        return plannedStart.minusHours(OPENS_HOURS_BEFORE);
    }

    public static boolean isKnownItem(String code) {
        return code != null && BY_CODE.containsKey(code);
    }

    /** Valide les réponses d'un véhicule léger sans remorque (liste historique). */
    public static Evaluation evaluate(List<Answer> raw) {
        return evaluate(ITEMS, raw);
    }

    /** Valide les réponses : chaque point attendu une fois, défaut décrit, défaut grave photographié. */
    public static Evaluation evaluate(List<Item> expected, List<Answer> raw) {
        Map<String, Item> expectedByCode = new LinkedHashMap<>();
        expected.forEach(i -> expectedByCode.put(i.code(), i));
        if (raw == null || raw.isEmpty()) {
            throw TripChecklistException.invalidAnswers("aucun point renseigné.");
        }
        Map<String, Answer> byCode = new HashMap<>();
        for (Answer a : raw) {
            String code = upper(a == null ? null : a.itemCode());
            if (!isKnownItem(code)) {
                throw TripChecklistException.invalidAnswers("point inconnu « " + (a == null ? null : a.itemCode()) + " ».");
            }
            if (!expectedByCode.containsKey(code)) {
                throw TripChecklistException.invalidAnswers("le point « " + BY_CODE.get(code).label()
                        + " » ne concerne pas ce véhicule.");
            }
            if (byCode.containsKey(code)) {
                throw TripChecklistException.invalidAnswers("le point « " + BY_CODE.get(code).label() + " » est renseigné deux fois.");
            }
            byCode.put(code, a);
        }
        List<Answer> out = new ArrayList<>();
        boolean minor = false;
        boolean major = false;
        for (Item item : expected) {
            Answer a = byCode.get(item.code());
            if (a == null) {
                throw TripChecklistException.invalidAnswers("le point « " + item.label() + " » n'a pas de réponse.");
            }
            String status = upper(a.status());
            String comment = clean(a.comment());
            if (comment != null && comment.length() > MAX_COMMENT) {
                throw TripChecklistException.invalidAnswers("commentaire trop long (500 caractères au plus).");
            }
            String photo = clean(a.photoUrl());
            if (photo != null && (!photo.startsWith(FILE_PREFIX) || photo.length() > 500)) {
                throw TripChecklistException.invalidAnswers("la photo doit être un fichier déposé dans FleetMan.");
            }
            if (OK.equals(status)) {
                out.add(new Answer(item.code(), OK, null, comment, photo));
            } else if (NOT_APPLICABLE.equals(status)) {
                if (!item.notApplicableAllowed()) {
                    throw TripChecklistException.invalidAnswers("« sans objet » n'est pas possible pour « " + item.label() + " ».");
                }
                out.add(new Answer(item.code(), NOT_APPLICABLE, null, comment, photo));
            } else if (DEFECT.equals(status)) {
                String severity = upper(a.severity());
                if (!MINOR.equals(severity) && !MAJOR.equals(severity)) {
                    throw TripChecklistException.invalidAnswers("gravité du défaut manquante pour « " + item.label() + " » (mineur ou grave).");
                }
                if (comment == null || comment.length() < 3) {
                    throw TripChecklistException.commentRequired(item.label());
                }
                if (MAJOR.equals(severity) && photo == null) {
                    throw TripChecklistException.photoRequired(item.label());
                }
                if (MAJOR.equals(severity)) major = true; else minor = true;
                out.add(new Answer(item.code(), DEFECT, severity, comment, photo));
            } else {
                throw TripChecklistException.invalidAnswers("réponse inconnue pour « " + item.label() + " » (OK, défaut ou sans objet).");
            }
        }
        return new Evaluation(out, major ? RESULT_MAJOR : minor ? RESULT_MINOR : RESULT_OK);
    }

    /**
     * Effet sur le départ. {@code checklistVehicleId} / {@code result} / {@code decision} sont nuls sans check-list.
     * Une check-list faite sur un autre véhicule que celui du trajet ne vaut plus.
     */
    public static Verdict verdict(UUID tripVehicleId, UUID checklistVehicleId, String result, String decision, boolean waived) {
        return verdict(tripVehicleId, null, checklistVehicleId, null, result, decision, waived);
    }

    /**
     * Comme {@link #verdict(UUID, UUID, String, String, boolean)}, la remorque en plus : une check-list
     * faite avec une autre remorque (ou sans, ou avec une remorque dételée depuis) ne vaut plus.
     */
    public static Verdict verdict(UUID tripVehicleId, UUID tripTrailerId, UUID checklistVehicleId, UUID checklistTrailerId,
                                  String result, String decision, boolean waived) {
        boolean exists = result != null;
        boolean valid = exists && checklistVehicleId != null && checklistVehicleId.equals(tripVehicleId)
                && java.util.Objects.equals(tripTrailerId, checklistTrailerId);
        if (!valid) {
            if (waived) return new Verdict(State.WAIVED, true);
            return new Verdict(exists ? State.OUTDATED : State.MISSING, false);
        }
        return switch (result) {
            case RESULT_OK -> new Verdict(State.OK, true);
            case RESULT_MINOR -> new Verdict(State.MINOR_DEFECTS, true);
            default -> {
                if (AUTHORIZED.equals(decision)) yield new Verdict(State.AUTHORIZED, true);
                if (VEHICLE_IMMOBILIZED.equals(decision)) yield new Verdict(State.VEHICLE_IMMOBILIZED, false);
                yield new Verdict(State.MAJOR_PENDING, false);
            }
        };
    }

    /** Erreur à opposer au départ pour un état bloquant (null si le départ est permis). */
    public static TripChecklistException blockingError(State state) {
        return switch (state) {
            case MISSING, OUTDATED -> TripChecklistException.missing();
            case MAJOR_PENDING -> TripChecklistException.majorDefectPending();
            case VEHICLE_IMMOBILIZED -> TripChecklistException.vehicleImmobilized();
            default -> null;
        };
    }

    /** Motif obligatoire (décision, contournement). */
    public static String requireReason(String reason) {
        String r = clean(reason);
        if (r == null || r.length() < 3 || r.length() > MAX_REASON) {
            throw TripChecklistException.reasonRequired();
        }
        return r;
    }

    public static String label(String code) {
        Item item = BY_CODE.get(code);
        return item != null ? item.label() : code;
    }

    private static String upper(String v) {
        return v == null ? null : v.trim().toUpperCase(Locale.ROOT);
    }

    private static String clean(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
