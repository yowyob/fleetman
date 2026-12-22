package com.yowyob.fleet.infrastructure.messaging;

import tools.jackson.databind.JsonNode;
import com.yowyob.fleet.domain.ports.out.OperationEventPort.IncidentReportedEvent;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class EventEnvelopeCodecTest {

    private final IncidentReportedEvent payload = new IncidentReportedEvent(
            UUID.randomUUID(), "ACCIDENT", "HIGH", UUID.randomUUID(), "LT-123-AB", null, UUID.randomUUID(), true);

    @Test
    void envelopeRoundTripKeepsAllFields() throws Exception {
        UUID tenant = UUID.randomUUID();
        EventEnvelope<IncidentReportedEvent> envelope = new EventEnvelope<>(UUID.randomUUID(),
                EventTypes.INCIDENT_REPORTED, 1, Instant.parse("2026-11-06T08:30:00Z"), "fleetman",
                tenant, "corr-42", payload);

        String json = EventCodec.toJson(envelope);
        JsonNode tree = EventCodec.objectMapper().readTree(json);
        assertEquals("2026-11-06T08:30:00Z", tree.get("occurredAt").asString(), "ISO-8601 UTC date");
        assertEquals(1, tree.get("eventVersion").asInt());
        assertFalse(tree.has("__TypeId__"));

        IncomingEvent decoded = EventCodec.decode(json, new RecordHeaders());
        assertFalse(decoded.legacy());
        assertEquals(envelope.eventId(), decoded.eventId());
        assertEquals(EventTypes.INCIDENT_REPORTED, decoded.eventType());
        assertEquals(1, decoded.eventVersion());
        assertEquals(envelope.occurredAt(), decoded.occurredAt());
        assertEquals("fleetman", decoded.source());
        assertEquals(tenant, decoded.tenantId());
        assertEquals("corr-42", decoded.correlationId());
        assertEquals(payload, EventCodec.convertPayload(decoded.payload(), IncidentReportedEvent.class));
    }

    @Test
    void optionalFieldsAreOmittedWhenNull() throws Exception {
        String json = EventCodec.toJson(EventEnvelope.of(EventTypes.INCIDENT_REPORTED, 1, null, null, payload));
        JsonNode tree = EventCodec.objectMapper().readTree(json);
        assertFalse(tree.has("tenantId"));
        assertFalse(tree.has("correlationId"));
        assertEquals("fleetman", tree.get("source").asString());
    }

    @Test
    void unknownFieldsAreIgnoredForAdditiveChanges() {
        String json = """
                {"eventId":"%s","eventType":"fleet.incident.reported","eventVersion":1,
                 "occurredAt":"2026-11-06T08:30:00Z","source":"fleetman","futureField":"x",
                 "payload":{"incidentId":"%s","incidentType":"THEFT","severity":"LOW","isCritical":false,"newField":3}}
                """.formatted(UUID.randomUUID(), UUID.randomUUID());
        IncomingEvent decoded = EventCodec.decode(json, new RecordHeaders());
        IncidentReportedEvent event = EventCodec.convertPayload(decoded.payload(), IncidentReportedEvent.class);
        assertEquals("THEFT", event.incidentType());
    }

    @Test
    void versionFallsBackToHeaderAndToleratesVPrefix() {
        RecordHeaders headers = new RecordHeaders();
        headers.add(EventHeaders.EVENT_VERSION, EventHeaders.bytes("v2"));
        String json = "{\"eventType\":\"fleet.x\",\"payload\":{}}";
        assertEquals(2, EventCodec.decode(json, headers).eventVersion());
    }

    @Test
    void bareObjectIsDecodedAsLegacy() {
        IncomingEvent decoded = EventCodec.decode("{\"incidentId\":\"" + UUID.randomUUID() + "\"}", new RecordHeaders());
        assertTrue(decoded.legacy());
        assertEquals(0, decoded.eventVersion());
        assertTrue(decoded.isSupportedVersion(1));
    }

    @Test
    void invalidInputRaisesMalformedEvent() {
        assertThrows(EventCodec.MalformedEventException.class, () -> EventCodec.decode("not json", null));
        assertThrows(EventCodec.MalformedEventException.class, () -> EventCodec.decode("[1,2]", null));
        assertThrows(EventCodec.MalformedEventException.class,
                () -> EventCodec.decode("{\"eventType\":\"a\",\"payload\":{}}", new RecordHeaders()));
    }

    @Test
    void envelopeRejectsInvalidVersion() {
        assertThrows(IllegalArgumentException.class,
                () -> EventEnvelope.of(EventTypes.INCIDENT_REPORTED, 0, null, null, payload));
    }
}
