package com.yowyob.fleet.infrastructure.messaging;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import reactor.core.publisher.Mono;
import java.util.concurrent.CompletableFuture;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class VersionedEventPublisherTest {

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, Object> producer = mock(KafkaTemplate.class);

    @Test
    @SuppressWarnings("unchecked")
    void wrapsPayloadAndSetsVersioningHeaders() {
        when(producer.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));
        VersionedEventPublisher publisher = new VersionedEventPublisher(producer, Duration.ofSeconds(1));
        UUID tenant = UUID.randomUUID();

        StepVerifier.create(publisher.publish("topic-a", "key-1", "fleet.test.happened", 1, tenant, Map.of("a", 1)))
                .verifyComplete();

        ArgumentCaptor<ProducerRecord<String, Object>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(producer).send(captor.capture());
        ProducerRecord<String, Object> record = captor.getValue();
        assertEquals("topic-a", record.topic());
        assertEquals("key-1", record.key());

        EventEnvelope<?> envelope = assertInstanceOf(EventEnvelope.class, record.value());
        assertEquals("fleet.test.happened", envelope.eventType());
        assertEquals(1, envelope.eventVersion());
        assertEquals("fleetman", envelope.source());
        assertEquals(tenant, envelope.tenantId());
        assertEquals(Map.of("a", 1), envelope.payload());

        assertEquals("fleet.test.happened", EventHeaders.lastValue(record.headers(), EventHeaders.EVENT_TYPE));
        assertEquals("1", EventHeaders.lastValue(record.headers(), EventHeaders.EVENT_VERSION));
        assertEquals("application/json", EventHeaders.lastValue(record.headers(), EventHeaders.CONTENT_TYPE));
        assertEquals(envelope.eventId().toString(), EventHeaders.lastValue(record.headers(), EventHeaders.EVENT_ID));
        assertNull(record.headers().lastHeader(EventHeaders.CORRELATION_ID));
    }

    @Test
    void correlationIdIsPropagatedAsHeader() {
        EventEnvelope<String> envelope = EventEnvelope.of("fleet.test.happened", 1, null, "corr-1", "x");
        ProducerRecord<String, Object> record = VersionedEventPublisher.toRecord("t", "k", envelope);
        assertEquals("corr-1", EventHeaders.lastValue(record.headers(), EventHeaders.CORRELATION_ID));
    }

    @Test
    @SuppressWarnings("unchecked")
    void kafkaFailureNeverPropagates() {
        when(producer.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));
        VersionedEventPublisher publisher = new VersionedEventPublisher(producer, Duration.ofSeconds(1));
        StepVerifier.create(publisher.publish("t", "k", "fleet.test.happened", 1, null, "x")).verifyComplete();
    }

    @Test
    @SuppressWarnings("unchecked")
    void hangingBrokerIsCutByTimeout() {
        when(producer.send(any(ProducerRecord.class))).thenReturn(new CompletableFuture<>());
        VersionedEventPublisher publisher = new VersionedEventPublisher(producer, Duration.ofMillis(50));
        StepVerifier.create(publisher.publish("t", "k", "fleet.test.happened", 1, null, "x"))
                .expectComplete()
                .verify(Duration.ofSeconds(2));
    }

    @Test
    @SuppressWarnings("unchecked")
    void producerThrowingSynchronouslyIsContained() {
        when(producer.send(any(ProducerRecord.class))).thenThrow(new IllegalStateException("not connected"));
        VersionedEventPublisher publisher = new VersionedEventPublisher(producer, Duration.ofSeconds(1));
        StepVerifier.create(publisher.publish("t", "k", "fleet.test.happened", 1, null, "x")).verifyComplete();
    }
}
