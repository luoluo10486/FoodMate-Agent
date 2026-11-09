package com.foodmate.application.runtime.processor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.application.runtime.messaging.MqConsumeDecision;
import com.foodmate.application.runtime.messaging.MqMessageHandler;
import com.foodmate.application.runtime.messaging.MqMessageHandler.MqMessageContext;
import com.foodmate.application.runtime.service.JavaRuntimeCommandService;
import com.foodmate.shared.runtime.RuntimeException;
import com.foodmate.shared.runtime.V1ToolResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** 消费 Java Tool Gateway 回传的结果，并推进 Runtime 固定状态机。 */
@Service
@ConditionalOnProperty(name = "foodmate.runtime.java.enabled", havingValue = "true")
public final class JavaRuntimeResultMessageProcessor implements MqMessageHandler {
    private static final Logger log =
            LoggerFactory.getLogger(JavaRuntimeResultMessageProcessor.class);
    private final JavaRuntimeCommandService runtime;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    public JavaRuntimeResultMessageProcessor(JavaRuntimeCommandService runtime) {
        this.runtime = runtime;
    }

    @Override
    public MqConsumeDecision handle(String body, MqMessageContext context) {
        try {
            runtime.applyToolResult(mapper.readValue(body, V1ToolResult.class));
            return MqConsumeDecision.ACK;
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            log.warn("Java Runtime result contract rejected: topic={}", context.topic(), exception);
            return MqConsumeDecision.REJECT;
        } catch (RuntimeException exception) {
            log.warn("Java Runtime result failed: code={}", exception.code());
            return retryable(exception.code()) ? MqConsumeDecision.RETRY : MqConsumeDecision.REJECT;
        } catch (java.lang.RuntimeException exception) {
            log.warn("Java Runtime result processing failed", exception);
            return MqConsumeDecision.RETRY;
        }
    }

    private boolean retryable(String code) {
        return switch (code) {
            case "RUNTIME_UNAVAILABLE", "RUNTIME_COORDINATION_UNAVAILABLE", "RUNTIME_EVENT_GAP" ->
                    true;
            default -> false;
        };
    }
}
