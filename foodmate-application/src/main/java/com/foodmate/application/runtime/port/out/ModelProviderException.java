package com.foodmate.application.runtime.port.out;

import java.util.List;

/** 模型 provider 的结构化失败，只有明确标记为可重试的错误才允许 fallback。 */
public final class ModelProviderException extends java.lang.RuntimeException {
    private final String code;
    private final boolean retryable;
    private final List<ProviderAttempt> attempts;

    public ModelProviderException(String code, String message, boolean retryable) {
        this(code, message, retryable, List.of());
    }

    public ModelProviderException(
            String code, String message, boolean retryable, List<ProviderAttempt> attempts) {
        super(message);
        if (code == null || code.isBlank()) throw new IllegalArgumentException("code is blank");
        this.code = code;
        this.retryable = retryable;
        this.attempts = attempts == null ? List.of() : List.copyOf(attempts);
    }

    public String code() {
        return code;
    }

    public boolean retryable() {
        return retryable;
    }

    public List<ProviderAttempt> attempts() {
        return attempts;
    }

    /** 脱敏的供应商尝试摘要，用于错误审计和 fallback 诊断。 */
    public record ProviderAttempt(
            String providerCode,
            String modelName,
            String status,
            ModelUsage usage,
            java.math.BigDecimal costCny,
            long latencyMs,
            String providerRequestId,
            String errorCode) {}
}
