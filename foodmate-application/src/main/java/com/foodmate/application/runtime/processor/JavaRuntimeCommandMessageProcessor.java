package com.foodmate.application.runtime.processor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.application.runtime.messaging.MqConsumeDecision;
import com.foodmate.application.runtime.messaging.MqMessageHandler;
import com.foodmate.application.runtime.messaging.MqMessageHandler.MqMessageContext;
import com.foodmate.application.runtime.service.JavaRuntimeCommandService;
import com.foodmate.shared.runtime.V1CancelCommand;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1SkipCommand;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** 消费 Java Runtime command topic 的 V1 命令处理器。 */
@Service
@ConditionalOnProperty(name = "foodmate.runtime.java.enabled", havingValue = "true")
public final class JavaRuntimeCommandMessageProcessor implements MqMessageHandler {
    private static final Logger log =
            LoggerFactory.getLogger(JavaRuntimeCommandMessageProcessor.class);

    private final JavaRuntimeCommandService runtime;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    public JavaRuntimeCommandMessageProcessor(JavaRuntimeCommandService runtime) {
        this.runtime = runtime;
    }

    @Override
    public MqConsumeDecision handle(String body, MqMessageContext context) {
        String type = context.properties().get("foodmate_message_type");
        if (type == null || type.isBlank()) type = inferType(body);
        try {
            switch (type) {
                case "RunCommand" -> runtime.dispatch(mapper.readValue(body, V1RunCommand.class));
                case "CancelCommand" ->
                        runtime.cancel(mapper.readValue(body, V1CancelCommand.class));
                case "SkipCommand" -> runtime.skip(mapper.readValue(body, V1SkipCommand.class));
                default -> {
                    log.warn("Unsupported Java Runtime message type: {}", type);
                    return MqConsumeDecision.REJECT;
                }
            }
            return MqConsumeDecision.ACK;
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            log.warn("Java Runtime command contract rejected: type={}", type, exception);
            return MqConsumeDecision.REJECT;
        } catch (com.foodmate.shared.runtime.RuntimeException exception) {
            log.warn("Java Runtime command failed: type={}, code={}", type, exception.code());
            return retryable(exception.code()) ? MqConsumeDecision.RETRY : MqConsumeDecision.REJECT;
        }
    }

    private String inferType(String body) {
        try {
            var node = mapper.readTree(body);
            if (node.has("cancel_id")) return "CancelCommand";
            if (node.has("skip_id")) return "SkipCommand";
            if (node.has("message") && node.has("runtime_options")) return "RunCommand";
        } catch (JsonProcessingException ignored) {
            // Parsing below returns REJECT with a contract error.
        }
        return "Unknown";
    }

    private boolean retryable(String code) {
        return switch (code) {
            case "RUNTIME_UNAVAILABLE",
                    "RUNTIME_COORDINATION_UNAVAILABLE",
                    "RUNTIME_DEADLINE_EXCEEDED" ->
                    true;
            default -> false;
        };
    }
}
