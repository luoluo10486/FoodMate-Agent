package com.foodmate.application.runtime.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.runtime.messaging.MessageProperties;
import com.foodmate.application.runtime.port.out.MessagePublisherPort;
import com.foodmate.application.runtime.service.JavaRuntimeCommandService;
import com.foodmate.application.runtime.service.V1RuntimeEventService;
import com.foodmate.shared.runtime.RuntimeException;
import com.foodmate.shared.runtime.V1CancelCommand;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1RunEvent;
import com.foodmate.shared.runtime.V1SkipCommand;
import java.time.Instant;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * Phase 1 的 Java Runtime 协议壳。
 *
 * <p>该实现只执行固定的 deterministic 协议流程，并把事件交回 Java 控制面持久化。模型、工具和 RAG 在后续阶段接入。
 */
@Service
@ConditionalOnProperty(name = "foodmate.runtime.java.enabled", havingValue = "true")
public final class JavaRuntimeCommandServiceImpl implements JavaRuntimeCommandService {
    private static final String SCHEMA_VERSION = "v1";
    private static final String DETERMINISTIC_ANSWER = "已收到请求，Java Runtime 协议壳已完成基础处理。";

    private final MessagePublisherPort publisher;
    private final V1RuntimeEventService events;
    private final String eventTopic;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    public JavaRuntimeCommandServiceImpl(
            ObjectProvider<MessagePublisherPort> publisherProvider,
            ObjectProvider<V1RuntimeEventService> eventProvider,
            @Value("${foodmate.runtime.rocketmq.event-topic:foodmate-agent-event-v1}")
                    String eventTopic) {
        this.publisher = publisherProvider.getIfAvailable();
        this.events = eventProvider.getIfAvailable();
        this.eventTopic = eventTopic;
    }

    @Override
    public Result dispatch(V1RunCommand command) {
        publish(
                command.runId(),
                command.dispatchId(),
                command.attempt(),
                command.requestId(),
                command.traceId(),
                command.requestHash(),
                "accepted",
                "run.accepted",
                object().put("status", "queued"));
        if (!Instant.now().isBefore(command.deadlineAt())) {
            publish(
                    command.runId(),
                    command.dispatchId(),
                    command.attempt(),
                    command.requestId(),
                    command.traceId(),
                    command.requestHash(),
                    "failed",
                    "run.failed",
                    object().put("code", "RUNTIME_DEADLINE_EXCEEDED").put("retryable", false));
            return new Result(command.runId(), command.dispatchId(), command.attempt(), "failed");
        }
        publish(
                command.runId(),
                command.dispatchId(),
                command.attempt(),
                command.requestId(),
                command.traceId(),
                command.requestHash(),
                "routed",
                "run.routed",
                object().put("route", "deterministic-java-runtime"));
        publish(
                command.runId(),
                command.dispatchId(),
                command.attempt(),
                command.requestId(),
                command.traceId(),
                command.requestHash(),
                "context",
                "run.context_assembled",
                contextPayload());
        publish(
                command.runId(),
                command.dispatchId(),
                command.attempt(),
                command.requestId(),
                command.traceId(),
                command.requestHash(),
                "completed",
                "run.completed",
                object().put("answer", DETERMINISTIC_ANSWER)
                        .put("status", "completed")
                        .put("result_type", "normal"));
        return new Result(command.runId(), command.dispatchId(), command.attempt(), "completed");
    }

    @Override
    public Result cancel(V1CancelCommand command) {
        publish(
                command.runId(),
                command.dispatchId(),
                command.attempt(),
                command.requestId(),
                command.traceId(),
                command.requestHash(),
                "cancel-acknowledged",
                "run.cancel_acknowledged",
                object().put("reason", command.reason()));
        publish(
                command.runId(),
                command.dispatchId(),
                command.attempt(),
                command.requestId(),
                command.traceId(),
                command.requestHash(),
                "cancelled",
                "run.cancelled",
                object().put("reason", command.reason()));
        return new Result(command.runId(), command.dispatchId(), command.attempt(), "cancelled");
    }

    @Override
    public Result skip(V1SkipCommand command) {
        throw new RuntimeException(
                "RUNTIME_STATE_CONFLICT", "tool skip is unavailable before Phase 2");
    }

    private void publish(
            String runId,
            String dispatchId,
            int attempt,
            String requestId,
            String traceId,
            String requestHash,
            String eventSuffix,
            String eventType,
            ObjectNode payload) {
        V1RunEvent event =
                new V1RunEvent(
                        SCHEMA_VERSION,
                        runId,
                        dispatchId,
                        attempt,
                        "java-" + dispatchId + "-" + eventSuffix,
                        eventSequence(eventSuffix),
                        requestId,
                        traceId,
                        requestHash,
                        Instant.now(),
                        eventType,
                        payload);
        try {
            String serializedEvent = mapper.writeValueAsString(event);
            if (publisher == null) {
                if (events == null)
                    throw new RuntimeException(
                            "RUNTIME_UNAVAILABLE", "runtime event sink is not configured");
                events.accept(event);
                return;
            }
            publisher.publish(
                    new MessagePublisherPort.PublishRequest(
                            eventTopic,
                            runId,
                            serializedEvent,
                            MessageProperties.of(
                                    new MessageProperties.Property(
                                            "foodmate_event_type", eventType),
                                    new MessageProperties.Property(
                                            "foodmate_request_hash", requestHash))));
        } catch (JsonProcessingException exception) {
            throw new RuntimeException("RUNTIME_CONTRACT_INVALID", "runtime event is not JSON");
        }
    }

    private int eventSequence(String suffix) {
        return switch (suffix) {
            case "accepted" -> 1;
            case "routed" -> 2;
            case "context" -> 3;
            case "completed" -> 4;
            case "failed" -> 2;
            case "cancel-acknowledged" -> 1;
            case "cancelled" -> 2;
            default -> throw new IllegalArgumentException("unsupported runtime event suffix");
        };
    }

    private ObjectNode contextPayload() {
        ObjectNode sourceIds = object();
        sourceIds.putArray("message_id");
        sourceIds.putArray("summary_id");
        sourceIds.putArray("memory_id");
        sourceIds.putArray("citation_id");
        return object().set("source_ids", sourceIds);
    }

    private ObjectNode object() {
        return mapper.createObjectNode();
    }
}
