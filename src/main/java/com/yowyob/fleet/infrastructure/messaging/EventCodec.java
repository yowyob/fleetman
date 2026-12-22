package com.yowyob.fleet.infrastructure.messaging;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;
import org.apache.kafka.common.header.Headers;

import java.time.Instant;
import java.util.UUID;

/**
 * JSON encoding/decoding of versioned events. One shared ObjectMapper so that producers and consumers
 * agree on the wire format: ISO-8601 dates, unknown fields ignored (additive changes stay compatible).
 */
public final class EventCodec {

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private EventCodec() {
    }

    public static JsonMapper objectMapper() {
        return MAPPER;
    }

    public static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Cannot serialize event: " + e.getOriginalMessage(), e);
        }
    }

    public static <T> T convertPayload(JsonNode payload, Class<T> type) {
        try {
            return MAPPER.treeToValue(payload, type);
        } catch (JacksonException e) {
            throw new MalformedEventException("Payload does not match " + type.getSimpleName()
                    + ": " + e.getOriginalMessage(), e);
        }
    }

    /**
     * Decodes a consumed record value. A JSON object having {@code eventType} and {@code payload} is read as
     * an envelope; anything else is treated as a legacy unversioned payload.
     *
     * @throws MalformedEventException when the value is not a JSON object or the envelope is invalid
     */
    public static IncomingEvent decode(String value, Headers headers) {
        if (value == null || value.isBlank()) {
            throw new MalformedEventException("Empty record value");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(value);
        } catch (JacksonException e) {
            throw new MalformedEventException("Record value is not valid JSON: " + e.getOriginalMessage(), e);
        }
        if (root == null || !root.isObject()) {
            throw new MalformedEventException("Record value is not a JSON object");
        }

        String headerType = EventHeaders.lastValue(headers, EventHeaders.EVENT_TYPE);
        String headerVersion = EventHeaders.lastValue(headers, EventHeaders.EVENT_VERSION);
        String legacyTypeId = EventHeaders.lastValue(headers, EventHeaders.LEGACY_SPRING_TYPE_ID);

        boolean envelope = root.hasNonNull("eventType") && root.has("payload");
        if (!envelope) {
            return new IncomingEvent(null, headerType, 0, null, null, null,
                    EventHeaders.lastValue(headers, EventHeaders.CORRELATION_ID), root, true, legacyTypeId);
        }

        Integer version = root.hasNonNull("eventVersion") ? parseVersion(root.get("eventVersion").asString())
                : headerVersion != null ? parseVersion(headerVersion) : null;
        if (version == null) {
            throw new MalformedEventException("Envelope without eventVersion (body or header)");
        }
        return new IncomingEvent(
                parseUuid(text(root, "eventId")),
                root.get("eventType").asString(),
                version,
                parseInstant(text(root, "occurredAt")),
                text(root, "source"),
                parseUuid(text(root, "tenantId")),
                text(root, "correlationId"),
                root.get("payload"),
                false,
                legacyTypeId);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    private static Integer parseVersion(String raw) {
        try {
            // Tolerate "1", "1.0", "v1" from other groups' producers: only the major part matters.
            String cleaned = raw.trim().toLowerCase().replaceFirst("^v", "");
            int dot = cleaned.indexOf('.');
            return Integer.parseInt(dot >= 0 ? cleaned.substring(0, dot) : cleaned);
        } catch (NumberFormatException e) {
            throw new MalformedEventException("Invalid eventVersion: " + raw, e);
        }
    }

    private static UUID parseUuid(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            throw new MalformedEventException("Invalid UUID: " + raw, e);
        }
    }

    private static Instant parseInstant(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Instant.parse(raw);
        } catch (RuntimeException e) {
            throw new MalformedEventException("Invalid occurredAt: " + raw, e);
        }
    }

    /** Raised when a consumed record cannot be decoded; consumers log and skip it (no retry loop). */
    public static class MalformedEventException extends RuntimeException {
        public MalformedEventException(String message) {
            super(message);
        }

        public MalformedEventException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
