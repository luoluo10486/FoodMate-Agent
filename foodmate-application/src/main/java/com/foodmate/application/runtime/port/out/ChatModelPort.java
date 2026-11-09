package com.foodmate.application.runtime.port.out;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;

/** Chat 模型端口；provider、网络协议和密钥均由 infra 适配器隐藏。 */
public interface ChatModelPort {
    boolean supports(String providerCode);

    ChatResponse complete(ChatRequest request);

    record ChatRequest(
            String scene,
            String providerCode,
            String modelName,
            String prompt,
            int maxOutputTokens,
            BigDecimal temperature,
            Instant deadlineAt,
            Duration timeout,
            String traceId) {
        public ChatRequest {
            require(scene, "scene");
            require(providerCode, "providerCode");
            require(modelName, "modelName");
            require(prompt, "prompt");
            if (maxOutputTokens <= 0) throw new IllegalArgumentException("maxOutputTokens invalid");
            if (temperature == null
                    || temperature.signum() < 0
                    || temperature.compareTo(new BigDecimal("2")) > 0)
                throw new IllegalArgumentException("temperature invalid");
            if (deadlineAt == null) throw new IllegalArgumentException("deadlineAt is null");
            if (timeout == null || timeout.isZero() || timeout.isNegative())
                throw new IllegalArgumentException("timeout invalid");
            require(traceId, "traceId");
        }

        public ChatRequest withRoute(String provider, String model) {
            return new ChatRequest(
                    scene,
                    provider,
                    model,
                    prompt,
                    maxOutputTokens,
                    temperature,
                    deadlineAt,
                    timeout,
                    traceId);
        }
    }

    record ChatResponse(String content, ModelUsage usage, String providerRequestId) {
        public ChatResponse {
            require(content, "content");
            if (usage == null) throw new IllegalArgumentException("usage is null");
            if (providerRequestId != null && providerRequestId.length() > 256)
                throw new IllegalArgumentException("providerRequestId is too long");
        }
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank())
            throw new IllegalArgumentException(name + " is blank");
    }
}
