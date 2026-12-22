package com.yowyob.fleet.infrastructure.messaging;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Common versioned envelope wrapping every event FleetMan publishes on Kafka.
 *
 * <p>{@code eventVersion} is the major version of the payload schema: additive changes keep the
 * same version, breaking changes bump it (see docs/events.md).
 *
 * @param eventId       unique id of this event occurrence (consumers may use it for de-duplication)
 * @param eventType     dotted event name, e.g. {@code fleet.incident.reported}
 * @param eventVersion  major schema version of the payload, starting at 1
 * @param occurredAt    when the business fact happened (UTC, serialized as ISO-8601)
 * @param source        producing system, always {@code fleetman} for FleetMan events
 * @param tenantId      tenant owning the event (FleetMan: the fleet manager / company account), optional
 * @param correlationId optional id tying several events or requests together
 * @param payload       event-specific data
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record EventEnvelope<T>(
        UUID eventId,
        String eventType,
        int eventVersion,
        Instant occurredAt,
        String source,
        UUID tenantId,
        String correlationId,
        T payload
) {

    public static final String SOURCE_FLEETMAN = "fleetman";

    public EventEnvelope {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(source, "source");
        if (eventVersion < 1) {
            throw new IllegalArgumentException("eventVersion must be >= 1");
        }
    }

    /** Builds a FleetMan envelope with a fresh event id, occurring now. */
    public static <T> EventEnvelope<T> of(String eventType, int eventVersion, UUID tenantId,
                                          String correlationId, T payload) {
        return new EventEnvelope<>(UUID.randomUUID(), eventType, eventVersion, Instant.now(),
                SOURCE_FLEETMAN, tenantId, correlationId, payload);
    }
}
