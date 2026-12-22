package com.yowyob.fleet.application.service.integration.assignment;

import com.yowyob.fleet.application.service.integration.IntegrationApiService;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.AssignmentRequestInput;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.MissionInput;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.StopInput;
import com.yowyob.fleet.domain.exception.IntegrationException;
import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.domain.model.TripStopRules;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Contrôle et mise en forme d'une demande d'affectation (createAssignmentRequest), sans accès à la base.
 *
 * <p>Ordre : champs (400 INT_102, tous les champs fautifs nommés), créneau (400 INT_006, 422 INT_103),
 * échéance (422 INT_104), puis plan de tournée avec les règles du planning ({@link TripStopRules#validatePlan},
 * 422 TRP_027 : 20 arrêts au plus, téléphone, heures prévues dans le créneau et dans l'ordre), pour qu'une
 * demande acceptée par le gestionnaire passe la création du trajet.
 *
 * <p>Les heures sont ramenées en heure du Cameroun (comme fleet.trips) ; l'heure prévue d'un arrêt est
 * gardée dans le JSON de la mission au format date-heure avec décalage (+01:00).
 */
public final class AssignmentRequestValidator {

    public static final int MAX_REFERENCES = 200;
    public static final Duration DEFAULT_EXPIRY_BEFORE_START = Duration.ofHours(2);
    static final int EXTERNAL_REF_MAX = 100;
    static final int OBJECT_MAX = 500;
    static final int LOCATION_MAX = 255;
    static final int INSTRUCTIONS_MAX = 500;
    static final int CONTACT_NAME_MAX = 120;
    static final int CONTACT_PHONE_MAX = 30;
    static final int REF_SYSTEM_MAX = 80;
    static final int REF_TYPE_MAX = 50;
    static final int REF_ID_MAX = 200;

    /** Demande contrôlée, prête à être enregistrée. {@code mission} : JSON de la colonne mission. */
    public record Validated(String externalRef, UUID fleetId, LocalDateTime slotStart, LocalDateTime slotEnd,
                            UUID vehicleId, UUID driverId, String object, Map<String, Object> mission,
                            List<ExternalReference> missionReferences, LocalDateTime expiresAt) {}

    private AssignmentRequestValidator() {
    }

    /** {@code now} : heure courante au Cameroun. */
    public static Validated validate(AssignmentRequestInput in, LocalDateTime now) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (in == null) {
            errors.put("body", "contenu de la demande absent");
            throw AssignmentRequestErrors.invalid(errors);
        }
        String externalRef = text(in.externalRef(), "externalRef", EXTERNAL_REF_MAX, true, errors);
        if (in.fleetId() == null) errors.put("fleetId", "obligatoire");
        if (in.from() == null) errors.put("from", "obligatoire");
        if (in.to() == null) errors.put("to", "obligatoire");

        MissionInput mission = in.mission();
        String object = null;
        String departure = null;
        List<StopInput> stops = List.of();
        if (mission == null) {
            errors.put("mission", "obligatoire");
        } else {
            object = text(mission.object(), "mission.object", OBJECT_MAX, true, errors);
            departure = text(mission.departureLocation(), "mission.departureLocation", LOCATION_MAX, true, errors);
            if (mission.stops() == null || mission.stops().isEmpty()) {
                errors.put("mission.stops", "au moins un arrêt");
            } else {
                stops = mission.stops();
            }
        }

        int referenceCount = 0;
        List<ExternalReference> missionRefs = references(in.references(), "references", errors);
        referenceCount += missionRefs.size();
        List<Map<String, Object>> stopJson = new ArrayList<>();
        for (int i = 0; i < stops.size(); i++) {
            String path = "mission.stops[" + i + "]";
            StopInput s = stops.get(i);
            if (s == null) {
                errors.put(path, "arrêt vide");
                continue;
            }
            String type = s.type() == null ? null : s.type().trim().toUpperCase();
            if (type == null || !TripStopRules.STOP_TYPES.contains(type)) {
                errors.put(path + ".type", "PICKUP ou DELIVERY attendu");
            }
            String location = text(s.location(), path + ".location", LOCATION_MAX, true, errors);
            if ((s.latitude() == null) != (s.longitude() == null)) {
                errors.put(path + ".latitude", "latitude et longitude vont ensemble");
            } else if (s.latitude() != null && (Math.abs(s.latitude()) > 90 || Math.abs(s.longitude()) > 180)) {
                errors.put(path + ".latitude", "coordonnées hors limites");
            }
            String contactName = text(s.contactName(), path + ".contactName", CONTACT_NAME_MAX, false, errors);
            String contactPhone = text(s.contactPhone(), path + ".contactPhone", CONTACT_PHONE_MAX, false, errors);
            String instructions = text(s.instructions(), path + ".instructions", INSTRUCTIONS_MAX, false, errors);
            List<ExternalReference> stopRefs = references(s.references(), path + ".references", errors);
            referenceCount += stopRefs.size();

            Map<String, Object> stop = new LinkedHashMap<>();
            stop.put("type", type);
            stop.put("location", location);
            putIfPresent(stop, "latitude", s.latitude());
            putIfPresent(stop, "longitude", s.longitude());
            putIfPresent(stop, "plannedArrival", s.plannedArrival() == null ? null
                    : s.plannedArrival().atZoneSameInstant(IntegrationApiService.ZONE).toOffsetDateTime().toString());
            putIfPresent(stop, "contactName", contactName);
            putIfPresent(stop, "contactPhone", contactPhone);
            putIfPresent(stop, "instructions", instructions);
            stop.put("references", refsJson(stopRefs));
            stopJson.add(stop);
        }
        if (referenceCount > MAX_REFERENCES) {
            errors.put("references", "au plus " + MAX_REFERENCES + " références au total (mission et arrêts), "
                    + referenceCount + " reçues");
        }
        if (!errors.isEmpty()) throw AssignmentRequestErrors.invalid(errors);

        LocalDateTime start = local(in.from());
        LocalDateTime end = local(in.to());
        if (!end.isAfter(start)) throw IntegrationException.invalidSlot();
        if (!start.isAfter(now)) throw AssignmentRequestErrors.slotInPast();
        LocalDateTime expiresAt = expiry(in.expiresAt(), start, now);

        List<TripStopRules.StopInput> plan = stops.stream().map(s -> new TripStopRules.StopInput(
                s.type().trim().toUpperCase(), s.location(),
                s.latitude() == null ? null : BigDecimal.valueOf(s.latitude()),
                s.longitude() == null ? null : BigDecimal.valueOf(s.longitude()),
                s.contactName(), s.contactPhone(), s.instructions(),
                s.plannedArrival() == null ? null : local(s.plannedArrival()))).toList();
        TripStopRules.validatePlan(plan, start, end);

        Map<String, Object> missionJson = new LinkedHashMap<>();
        missionJson.put("object", object);
        missionJson.put("departureLocation", departure);
        missionJson.put("stops", stopJson);
        return new Validated(externalRef, in.fleetId(), start, end, in.vehicleId(), in.driverId(), object, missionJson,
                missionRefs, expiresAt);
    }

    /**
     * Échéance : celle donnée (ni passée, ni après le début du créneau), sinon 2 h avant le début du
     * créneau, ou le début du créneau lui-même si ces 2 h sont déjà entamées.
     */
    static LocalDateTime expiry(OffsetDateTime requested, LocalDateTime start, LocalDateTime now) {
        if (requested == null) {
            LocalDateTime byDefault = start.minus(DEFAULT_EXPIRY_BEFORE_START);
            return byDefault.isAfter(now) ? byDefault : start;
        }
        LocalDateTime expiresAt = local(requested);
        if (!expiresAt.isAfter(now)) throw AssignmentRequestErrors.invalidExpiry("cette date est déjà passée.");
        if (expiresAt.isAfter(start)) throw AssignmentRequestErrors.invalidExpiry("elle doit précéder le début du créneau (« from »).");
        return expiresAt;
    }

    /** Même conversion que l'API d'intégration : heure du Cameroun, sans décalage. */
    static LocalDateTime local(OffsetDateTime t) {
        return t.atZoneSameInstant(IntegrationApiService.ZONE).toLocalDateTime();
    }

    /** Références { system, type, id } non vides et aux longueurs de fleet.integration_external_references. */
    static List<ExternalReference> references(List<ExternalReference> refs, String path, Map<String, String> errors) {
        if (refs == null || refs.isEmpty()) return List.of();
        List<ExternalReference> out = new ArrayList<>();
        for (int i = 0; i < refs.size(); i++) {
            ExternalReference r = refs.get(i);
            String p = path + "[" + i + "]";
            if (r == null) {
                errors.put(p, "référence vide");
                continue;
            }
            String system = text(r.system(), p + ".system", REF_SYSTEM_MAX, true, errors);
            String type = text(r.type(), p + ".type", REF_TYPE_MAX, true, errors);
            String id = text(r.id(), p + ".id", REF_ID_MAX, true, errors);
            if (system != null && type != null && id != null) out.add(new ExternalReference(system, type, id));
        }
        return out;
    }

    static List<Map<String, Object>> refsJson(List<ExternalReference> refs) {
        return refs.stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("system", r.system());
            m.put("type", r.type());
            m.put("id", r.id());
            return m;
        }).toList();
    }

    /** Texte nettoyé (espaces de bord retirés), obligatoire ou non, borné à {@code max} caractères. */
    private static String text(String value, String field, int max, boolean required, Map<String, String> errors) {
        String clean = value == null ? null : value.trim();
        if (clean == null || clean.isEmpty()) {
            if (required) errors.put(field, "obligatoire");
            return null;
        }
        if (clean.length() > max) {
            errors.put(field, "au plus " + max + " caractères");
            return null;
        }
        return clean;
    }

    private static void putIfPresent(Map<String, Object> map, String key, Object value) {
        if (value != null) map.put(key, value);
    }
}
