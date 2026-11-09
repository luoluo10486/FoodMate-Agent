package com.foodmate.application.runtime.port.out;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** Embedding 模型端口；向量服务和密钥只允许存在于 infra 适配器。 */
public interface EmbeddingPort {
    boolean supports(String providerCode);

    EmbeddingResponse embed(EmbeddingRequest request);

    record EmbeddingRequest(
            String scene,
            String providerCode,
            String modelName,
            List<String> texts,
            int dimensions,
            Instant deadlineAt,
            Duration timeout,
            String traceId) {
        public EmbeddingRequest {
            require(scene, "scene");
            require(providerCode, "providerCode");
            require(modelName, "modelName");
            if (texts == null || texts.isEmpty() || texts.stream().anyMatch(value -> value == null))
                throw new IllegalArgumentException("texts invalid");
            texts = List.copyOf(texts);
            if (dimensions <= 0) throw new IllegalArgumentException("dimensions invalid");
            if (deadlineAt == null) throw new IllegalArgumentException("deadlineAt is null");
            if (timeout == null || timeout.isZero() || timeout.isNegative())
                throw new IllegalArgumentException("timeout invalid");
            require(traceId, "traceId");
        }

        public EmbeddingRequest withRoute(String provider, String model) {
            return new EmbeddingRequest(
                    scene, provider, model, texts, dimensions, deadlineAt, timeout, traceId);
        }
    }

    record EmbeddingResponse(
            List<List<Double>> vectors, ModelUsage usage, String providerRequestId) {
        public EmbeddingResponse {
            if (vectors == null
                    || vectors.isEmpty()
                    || vectors.stream().anyMatch(value -> value == null))
                throw new IllegalArgumentException("vectors invalid");
            vectors = vectors.stream().map(List::copyOf).toList();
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
