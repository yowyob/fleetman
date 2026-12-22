package com.yowyob.fleet.infrastructure.messaging;

import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.springframework.kafka.core.KafkaTemplate;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/**
 * Single entry point for publishing versioned events on Kafka.
 *
 * <p>Wraps the payload in an {@link EventEnvelope}, sets the standard headers ({@code event-id},
 * {@code event-type}, {@code event-version}, {@code content-type}) and sends it with a timeout.
 * Publishing is best-effort: the returned Mono never errors, so a Kafka outage can never fail or block
 * a business operation for longer than the timeout. Failures are logged.
 */
@Slf4j
public class VersionedEventPublisher {

    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    private final KafkaTemplate<String, Object> producer;
    private final Duration timeout;

    public VersionedEventPublisher(KafkaTemplate<String, Object> producer, Duration timeout) {
        this.producer = Objects.requireNonNull(producer, "producer");
        this.timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
    }

    /** Wraps {@code payload} in a fresh envelope and publishes it. */
    public <T> Mono<Void> publish(String topic, String key, String eventType, int eventVersion,
                                  UUID tenantId, T payload) {
        return publish(topic, key, EventEnvelope.of(eventType, eventVersion, tenantId, null, payload));
    }

    /** Publishes an already-built envelope. Never emits an error. */
    public Mono<Void> publish(String topic, String key, EventEnvelope<?> envelope) {
        // KafkaTemplate.send() is not purely asynchronous: creating the producer and waiting for
        // the topic metadata block the calling thread. Keep that off the Netty event loop.
        return Mono.fromFuture(() -> producer.send(toRecord(topic, key, envelope)))
                .subscribeOn(Schedulers.boundedElastic())
                .timeout(timeout)
                .doOnSuccess(result -> log.debug("Event {} v{} ({}) published on {}",
                        envelope.eventType(), envelope.eventVersion(), envelope.eventId(), topic))
                .doOnError(e -> log.error("Failed to publish event {} v{} ({}) on {}: {}",
                        envelope.eventType(), envelope.eventVersion(), envelope.eventId(), topic, e.toString()))
                .onErrorResume(e -> Mono.empty())
                .then();
    }

    /** Builds the Kafka record with the versioning headers. Visible for tests. */
    public static ProducerRecord<String, Object> toRecord(String topic, String key, EventEnvelope<?> envelope) {
        RecordHeaders headers = new RecordHeaders();
        headers.add(EventHeaders.EVENT_ID, EventHeaders.bytes(envelope.eventId().toString()));
        headers.add(EventHeaders.EVENT_TYPE, EventHeaders.bytes(envelope.eventType()));
        headers.add(EventHeaders.EVENT_VERSION, EventHeaders.bytes(Integer.toString(envelope.eventVersion())));
        headers.add(EventHeaders.CONTENT_TYPE, EventHeaders.bytes(EventHeaders.APPLICATION_JSON));
        if (envelope.correlationId() != null) {
            headers.add(EventHeaders.CORRELATION_ID, EventHeaders.bytes(envelope.correlationId()));
        }
        return new ProducerRecord<>(topic, null, key, envelope, headers);
    }
}
