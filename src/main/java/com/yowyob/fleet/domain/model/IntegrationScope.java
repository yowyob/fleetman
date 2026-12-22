package com.yowyob.fleet.domain.model;

import java.util.Arrays;
import java.util.Optional;

/** Droits (scopes OAuth 2.0) qu'une application cliente peut recevoir sur l'API d'intégration. */
public enum IntegrationScope {
    FLEET_READ("fleet.read"),
    AVAILABILITY_READ("availability.read"),
    ASSIGNMENT_WRITE("assignment.write"),
    MISSION_READ("mission.read"),
    MISSION_REFERENCE("mission.reference"),
    INCIDENT_READ("incident.read"),
    INCIDENT_WRITE("incident.write"),
    ANALYTICS_READ("analytics.read"),
    SUGGESTION_WRITE("suggestion.write");

    private final String value;

    IntegrationScope(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static Optional<IntegrationScope> of(String value) {
        return Arrays.stream(values()).filter(s -> s.value.equals(value)).findFirst();
    }
}
