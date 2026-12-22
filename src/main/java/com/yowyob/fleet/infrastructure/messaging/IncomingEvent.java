package com.yowyob.fleet.infrastructure.messaging;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

/**
 * Decoded view of a consumed Kafka record, whether it was a v1+ envelope or a legacy unversioned payload.
 *
 * @param eventType    event type from the envelope or the {@code event-type} header; null for legacy
 *                     records that carry no type (the consumer then infers it)
 * @param eventVersion major version; 0 for legacy unversioned payloads
 * @param payload      the business payload (the envelope's {@code payload}, or the whole legacy body)
 * @param legacy       true when the record was not wrapped in an envelope
 * @param legacyTypeId the legacy Spring {@code __TypeId__} header, when present
 */
public record IncomingEvent(
        UUID eventId,
        String eventType,
        int eventVersion,
        Instant occurredAt,
        String source,
        UUID tenantId,
        String correlationId,
        JsonNode payload,
        boolean legacy,
        String legacyTypeId
) {

    /** True when this event can be handled by a consumer supporting majors 1..maxSupportedVersion. */
    public boolean isSupportedVersion(int maxSupportedVersion) {
        return legacy || (eventVersion >= 1 && eventVersion <= maxSupportedVersion);
    }
}
