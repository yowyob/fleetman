package com.yowyob.fleet.application.service.integration.assignment;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.domain.model.TripStopRules;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lecture des colonnes JSONB d'une demande d'affectation : {@code mission} = { object, departureLocation,
 * stops: [StopInput du contrat, avec ses references] } et {@code mission_references} = ExternalReference[].
 * Les heures avec décalage sont ramenées à l'heure du Cameroun ; sans décalage, elles le sont déjà.
 */
public final class AssignmentDecisionMission {

    static final ZoneId ZONE = ZoneId.of("Africa/Douala");

    @JsonIgnoreProperties(ignoreUnknown = true)
    record MissionJson(String object, String departureLocation,
                       @JsonAlias({"departureLat"}) BigDecimal departureLatitude,
                       @JsonAlias({"departureLng"}) BigDecimal departureLongitude,
                       List<StopJson> stops) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record StopJson(@JsonAlias({"stopType"}) String type, String location, BigDecimal latitude, BigDecimal longitude,
                    String plannedArrival, String contactName, String contactPhone, String instructions,
                    List<ExternalReference> references) {}

    /** Arrêt prêt pour la création du trajet, avec les références à poser sur l'arrêt créé de même rang. */
    public record Stop(TripStopRules.StopInput input, List<ExternalReference> references) {}

    public record Parsed(String object, String departureLocation, BigDecimal departureLatitude,
                         BigDecimal departureLongitude, List<Stop> stops, List<ExternalReference> references) {

        public List<TripStopRules.StopInput> stopInputs() {
            return stops.stream().map(Stop::input).toList();
        }
    }

    private AssignmentDecisionMission() {
    }

    /** @throws com.yowyob.fleet.domain.exception.IntegrationException ASG_208 si le JSON est illisible. */
    public static Parsed parse(ObjectMapper json, String missionJson, String referencesJson) {
        try {
            MissionJson m = missionJson == null ? null : json.readValue(missionJson, MissionJson.class);
            if (m == null) throw AssignmentDecisionErrors.unreadableMission();
            List<Stop> stops = new ArrayList<>();
            for (StopJson s : m.stops() == null ? List.<StopJson>of() : m.stops()) {
                if (s == null) continue;
                String type = s.type() == null ? null : s.type().trim().toUpperCase(Locale.ROOT);
                stops.add(new Stop(new TripStopRules.StopInput(type, s.location(), s.latitude(), s.longitude(),
                        s.contactName(), s.contactPhone(), s.instructions(), localTime(s.plannedArrival())),
                        clean(s.references())));
            }
            List<ExternalReference> refs = referencesJson == null || referencesJson.isBlank() ? List.of()
                    : json.readValue(referencesJson, new TypeReference<List<ExternalReference>>() {});
            return new Parsed(m.object(), m.departureLocation(), m.departureLatitude(), m.departureLongitude(),
                    List.copyOf(stops), clean(refs));
        } catch (tools.jackson.core.JacksonException | DateTimeParseException e) {
            throw AssignmentDecisionErrors.unreadableMission();
        }
    }

    static LocalDateTime localTime(String value) {
        if (value == null || value.isBlank()) return null;
        String v = value.trim();
        try {
            return OffsetDateTime.parse(v).atZoneSameInstant(ZONE).toLocalDateTime();
        } catch (DateTimeParseException e) {
            return LocalDateTime.parse(v);
        }
    }

    private static List<ExternalReference> clean(List<ExternalReference> refs) {
        if (refs == null) return List.of();
        return refs.stream().filter(r -> r != null && r.system() != null && r.type() != null && r.id() != null).toList();
    }
}
