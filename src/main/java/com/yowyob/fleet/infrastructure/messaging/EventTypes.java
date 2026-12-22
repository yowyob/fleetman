package com.yowyob.fleet.infrastructure.messaging;

/**
 * Catalogue of event types and their current major versions. Keep in sync with docs/events.md.
 */
public final class EventTypes {

    // Produced by FleetMan on application.kafka.topics.operation-events
    public static final String MAINTENANCE_CREATED = "fleet.maintenance.created";
    public static final int MAINTENANCE_CREATED_VERSION = 1;

    public static final String INCIDENT_REPORTED = "fleet.incident.reported";
    public static final int INCIDENT_REPORTED_VERSION = 1;

    // Produced by FleetMan for client applications (docs/api-contracts/fleetman-events.v1.asyncapi.yaml)
    // on application.kafka.topics.mission-events
    public static final String MISSION_STATUS_CHANGED = "fleet.mission.status-changed";
    public static final int MISSION_STATUS_CHANGED_VERSION = 1;

    public static final String MISSION_STOP_UPDATED = "fleet.mission.stop-updated";
    public static final int MISSION_STOP_UPDATED_VERSION = 1;

    public static final String ASSIGNMENT_REQUEST_DECIDED = "fleet.assignment-request.decided";
    public static final int ASSIGNMENT_REQUEST_DECIDED_VERSION = 1;

    // ... and on application.kafka.topics.resource-events
    public static final String VEHICLE_STATUS_CHANGED = "fleet.vehicle.status-changed";
    public static final int VEHICLE_STATUS_CHANGED_VERSION = 1;

    // Consumed from the Kernel / central core on application.kafka.topics.kernel-events
    public static final String CORE_ORGANIZATION_SUSPENDED = "core.organization.suspended";
    public static final String CORE_RESOURCE_STATUS_CHANGED = "core.resource.status-changed";
    public static final String CORE_ACTOR_DEACTIVATED = "core.actor.deactivated";
    public static final int CORE_EVENTS_VERSION = 1;

    private EventTypes() {
    }
}
