package com.yowyob.fleet.infrastructure.messaging;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;

import java.util.Optional;

/**
 * Shared consumer-side handling: decode a record and decide whether it can be processed.
 *
 * <p>Malformed records and unsupported major versions are logged with their coordinates
 * (topic/partition/offset) and skipped. They are never rethrown, so the listener container
 * commits the offset and does not retry them in a loop.
 */
public final class ConsumedEvents {

    /** Consumer property override making a listener receive the raw JSON text (decoded by EventCodec). */
    public static final String STRING_VALUE_DESERIALIZER =
            "value.deserializer=org.apache.kafka.common.serialization.StringDeserializer";

    private ConsumedEvents() {
    }

    /**
     * Decodes {@code record} and checks its major version.
     *
     * @return the decoded event, or empty when it was malformed or of an unsupported version (already logged)
     */
    public static Optional<IncomingEvent> accept(ConsumerRecord<String, String> record, int maxSupportedVersion,
                                                 Logger log) {
        IncomingEvent event;
        try {
            event = EventCodec.decode(record.value(), record.headers());
        } catch (EventCodec.MalformedEventException e) {
            log.warn("Skipping malformed event at {}-{}@{}: {}",
                    record.topic(), record.partition(), record.offset(), e.getMessage());
            return Optional.empty();
        }
        if (!event.isSupportedVersion(maxSupportedVersion)) {
            log.warn("Rejecting event {} v{} (id={}) at {}-{}@{}: unsupported major version, this consumer "
                            + "supports up to v{}. The event is skipped; upgrade FleetMan to process it.",
                    event.eventType(), event.eventVersion(), event.eventId(),
                    record.topic(), record.partition(), record.offset(), maxSupportedVersion);
            return Optional.empty();
        }
        return Optional.of(event);
    }
}
