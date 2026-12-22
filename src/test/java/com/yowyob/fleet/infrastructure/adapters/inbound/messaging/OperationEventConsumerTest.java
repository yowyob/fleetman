package com.yowyob.fleet.infrastructure.adapters.inbound.messaging;

import com.yowyob.fleet.domain.ports.out.NotificationHistoryRepositoryPort;
import com.yowyob.fleet.domain.ports.out.OperationEventPort.IncidentReportedEvent;
import com.yowyob.fleet.domain.ports.out.OperationEventPort.MaintenanceCreatedEvent;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.SendNotificationRequest;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.NotificationApiClient;
import com.yowyob.fleet.infrastructure.messaging.EventCodec;
import com.yowyob.fleet.infrastructure.messaging.EventEnvelope;
import com.yowyob.fleet.infrastructure.messaging.EventHeaders;
import com.yowyob.fleet.infrastructure.messaging.EventTypes;
import com.yowyob.fleet.infrastructure.messaging.VersionedEventPublisher;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class OperationEventConsumerTest {

    private NotificationApiClient notificationApi;
    private OperationEventConsumer consumer;
    private final UUID managerId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        notificationApi = mock(NotificationApiClient.class);
        when(notificationApi.sendNotification(any())).thenReturn(Mono.empty());
        consumer = new OperationEventConsumer(mock(NotificationHistoryRepositoryPort.class), notificationApi);
    }

    private IncidentReportedEvent incident(boolean critical) {
        return new IncidentReportedEvent(UUID.randomUUID(), "ACCIDENT", "HIGH", UUID.randomUUID(),
                "LT-123-AB", null, managerId, critical);
    }

    /** Builds the record exactly as the producer would put it on the wire. */
    private static ConsumerRecord<String, String> wire(ProducerRecord<String, Object> produced) {
        return new ConsumerRecord<>(produced.topic(), 0, 7L, -1L, TimestampType.CREATE_TIME, -1, -1,
                produced.key(), EventCodec.toJson(produced.value()), produced.headers(), Optional.empty());
    }

    private static ConsumerRecord<String, String> raw(String json, RecordHeaders headers) {
        return new ConsumerRecord<>("operation-events-topic", 0, 3L, -1L, TimestampType.CREATE_TIME, -1, -1,
                "k", json, headers, Optional.empty());
    }

    private SendNotificationRequest sentRequest() {
        ArgumentCaptor<SendNotificationRequest> captor = ArgumentCaptor.forClass(SendNotificationRequest.class);
        verify(notificationApi).sendNotification(captor.capture());
        return captor.getValue();
    }

    @Test
    void acceptsV1IncidentEnvelope() {
        EventEnvelope<IncidentReportedEvent> env =
                EventEnvelope.of(EventTypes.INCIDENT_REPORTED, 1, managerId, null, incident(true));
        consumer.handleOperationEvent(wire(VersionedEventPublisher.toRecord("operation-events-topic", "k", env)));

        SendNotificationRequest request = sentRequest();
        assertEquals(10, request.templateId());
        assertEquals(managerId.toString(), request.to().get(0));
    }

    @Test
    void acceptsV1MaintenanceEnvelope() {
        MaintenanceCreatedEvent event = new MaintenanceCreatedEvent(UUID.randomUUID(), "Vidange",
                UUID.randomUUID(), "LT-1", null, managerId);
        EventEnvelope<MaintenanceCreatedEvent> env =
                EventEnvelope.of(EventTypes.MAINTENANCE_CREATED, 1, managerId, null, event);
        consumer.handleOperationEvent(wire(VersionedEventPublisher.toRecord("operation-events-topic", "k", env)));

        assertEquals(8, sentRequest().templateId());
    }

    @Test
    void acceptsLegacyPayloadTypedBySpringHeader() {
        RecordHeaders headers = new RecordHeaders();
        headers.add(EventHeaders.LEGACY_SPRING_TYPE_ID, EventHeaders.bytes(
                "com.yowyob.fleet.domain.ports.out.OperationEventPort$IncidentReportedEvent"));
        consumer.handleOperationEvent(raw(EventCodec.toJson(incident(false)), headers));

        assertEquals(9, sentRequest().templateId());
    }

    @Test
    void acceptsLegacyPayloadWithoutAnyHeader() {
        MaintenanceCreatedEvent event = new MaintenanceCreatedEvent(UUID.randomUUID(), "Freins",
                UUID.randomUUID(), "LT-2", null, managerId);
        consumer.handleOperationEvent(raw(EventCodec.toJson(event), new RecordHeaders()));

        assertEquals(8, sentRequest().templateId());
    }

    @Test
    void unknownMajorVersionIsSkippedWithoutThrowing() {
        EventEnvelope<IncidentReportedEvent> env =
                EventEnvelope.of(EventTypes.INCIDENT_REPORTED, 2, managerId, null, incident(true));
        assertDoesNotThrow(() -> consumer.handleOperationEvent(
                wire(VersionedEventPublisher.toRecord("operation-events-topic", "k", env))));
        verifyNoInteractions(notificationApi);
    }

    @Test
    void malformedAndUnknownRecordsAreSkippedWithoutThrowing() {
        assertDoesNotThrow(() -> consumer.handleOperationEvent(raw("garbage", new RecordHeaders())));
        assertDoesNotThrow(() -> consumer.handleOperationEvent(raw("{\"foo\":1}", new RecordHeaders())));
        assertDoesNotThrow(() -> consumer.handleOperationEvent(raw(
                "{\"eventType\":\"fleet.other\",\"eventVersion\":1,\"payload\":{}}", new RecordHeaders())));
        assertDoesNotThrow(() -> consumer.handleOperationEvent(raw(
                "{\"eventType\":\"fleet.incident.reported\",\"eventVersion\":1,\"payload\":{\"incidentId\":\"not-a-uuid\"}}",
                new RecordHeaders())));
        verifyNoInteractions(notificationApi);
    }
}
