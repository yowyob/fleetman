package com.yowyob.fleet.infrastructure.messaging;

import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

import java.nio.charset.StandardCharsets;

/** Kafka record header names carried by every versioned event, and small helpers to read them. */
public final class EventHeaders {

    public static final String EVENT_ID = "event-id";
    public static final String EVENT_TYPE = "event-type";
    public static final String EVENT_VERSION = "event-version";
    public static final String CONTENT_TYPE = "content-type";
    public static final String CORRELATION_ID = "correlation-id";
    public static final String APPLICATION_JSON = "application/json";

    /** Type header written by the legacy (pre-envelope) Spring JsonSerializer setup. */
    public static final String LEGACY_SPRING_TYPE_ID = "__TypeId__";

    private EventHeaders() {
    }

    /** Last value of a header as UTF-8 text, or null when absent. */
    public static String lastValue(Headers headers, String name) {
        if (headers == null) {
            return null;
        }
        Header header = headers.lastHeader(name);
        return header == null || header.value() == null
                ? null
                : new String(header.value(), StandardCharsets.UTF_8);
    }

    public static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
