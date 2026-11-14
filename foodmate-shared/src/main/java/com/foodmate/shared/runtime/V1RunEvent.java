package com.foodmate.shared.runtime;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.Objects;

/** V1 Java Runtime 发送给 Java 控制面的 RunEvent envelope 不可变 Java 表示。 */
public record V1RunEvent(
        @JsonProperty("schema_version") String schemaVersion,
        @JsonProperty("run_id") String runId,
        @JsonProperty("dispatch_id") String dispatchId,
        int attempt,
        @JsonProperty("event_id") String eventId,
        @JsonProperty("event_seq") long eventSeq,
        @JsonProperty("request_id") String requestId,
        @JsonProperty("trace_id") String traceId,
        @JsonProperty("request_hash") String requestHash,
        @JsonProperty("occurred_at") Instant occurredAt,
        @JsonProperty("event_type") String eventType,
        JsonNode payload) {
    public V1RunEvent {
        require(schemaVersion, "schemaVersion");
        require(runId, "runId");
        require(dispatchId, "dispatchId");
        require(eventId, "eventId");
        require(requestId, "requestId");
        require(traceId, "traceId");
        require(requestHash, "requestHash");
        require(eventType, "eventType");
        Objects.requireNonNull(occurredAt, "occurredAt");
        payload =
                payload == null
                        ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                        : payload.deepCopy();
        if (!"v1".equals(schemaVersion))
            throw new IllegalArgumentException("schemaVersion must be v1");
        if (attempt < 1 || eventSeq < 1)
            throw new IllegalArgumentException("attempt and eventSeq must be positive");
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank())
            throw new IllegalArgumentException(name + " must not be blank");
    }
}
