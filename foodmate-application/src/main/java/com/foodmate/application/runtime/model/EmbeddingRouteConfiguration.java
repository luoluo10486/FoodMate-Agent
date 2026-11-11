package com.foodmate.application.runtime.model;

import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 在模型治理、索引与检索适配器之间共享的 Embedding 路由配置。 */
@Component
public final class EmbeddingRouteConfiguration {
    private final String mode;
    private final String providerType;
    private final String providerCode;
    private final String profile;
    private final String modelName;
    private final int dimensions;

    @Autowired
    public EmbeddingRouteConfiguration(
            @Value("${foodmate.rag.mode:stub}") String mode,
            @Value("${foodmate.rag.embedding-provider:deterministic}") String providerType,
            @Value("${foodmate.model.governance.default-embedding-provider:}")
                    String configuredProviderCode,
            @Value("${foodmate.model.http.provider-code:cloud_primary}") String httpProviderCode,
            @Value("${foodmate.rag.embedding-profile:}") String profile,
            @Value(
                            "${foodmate.model.governance.default-embedding-model:${foodmate.rag.embedding-model:deterministic-local-v1}}")
                    String modelName,
            @Value("${foodmate.rag.embedding-dimensions:0}") int configuredDimensions,
            @Value("${foodmate.rag.deterministic-dimensions:64}") int deterministicDimensions) {
        this.mode = required(mode, "mode").toLowerCase(Locale.ROOT);
        this.providerType = required(providerType, "providerType").toLowerCase(Locale.ROOT);
        if (!List.of("deterministic", "openai-compatible").contains(this.providerType))
            throw new IllegalArgumentException("embedding provider type is invalid");
        String configured = configuredProviderCode == null ? "" : configuredProviderCode.trim();
        this.providerCode =
                configured.isEmpty()
                        ? defaultProviderCode(this.providerType, httpProviderCode)
                        : configured;
        this.profile = profile == null ? "" : profile.trim();
        this.modelName = required(modelName, "modelName");
        this.dimensions =
                resolveDimensions(configuredDimensions, deterministicDimensions, this.profile);
    }

    /** 供显式配置和测试使用；该维度覆盖 provider profile 的默认值。 */
    public EmbeddingRouteConfiguration(
            String mode,
            String providerType,
            String configuredProviderCode,
            String httpProviderCode,
            String profile,
            String modelName,
            int dimensions) {
        this(
                mode,
                providerType,
                configuredProviderCode,
                httpProviderCode,
                profile,
                modelName,
                dimensions,
                64);
    }

    public String mode() {
        return mode;
    }

    public String providerType() {
        return providerType;
    }

    public String providerCode() {
        return providerCode;
    }

    public String profile() {
        return profile;
    }

    public String modelName() {
        return modelName;
    }

    public int dimensions() {
        return dimensions;
    }

    private static String defaultProviderCode(String providerType, String httpProviderCode) {
        if ("deterministic".equals(providerType)) return "deterministic";
        return required(httpProviderCode, "HTTP provider code");
    }

    private int resolveDimensions(
            int configuredDimensions, int deterministicDimensions, String configuredProfile) {
        if (configuredDimensions < 0 || deterministicDimensions <= 0)
            throw new IllegalArgumentException("embedding dimensions are invalid");
        if (configuredDimensions > 0) return configuredDimensions;
        if ("deterministic".equals(providerType)) return deterministicDimensions;
        String normalizedProfile = configuredProfile.toLowerCase(Locale.ROOT);
        if (List.of("bge-m3", "qwen3-embedding-0.6b").contains(normalizedProfile)) return 1024;
        throw new IllegalArgumentException(
                "embedding dimensions must be configured for the selected profile");
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank())
            throw new IllegalArgumentException(name + " is blank");
        return value.trim();
    }
}
