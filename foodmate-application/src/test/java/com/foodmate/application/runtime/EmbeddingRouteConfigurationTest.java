package com.foodmate.application.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.foodmate.application.runtime.model.EmbeddingRouteConfiguration;
import org.junit.jupiter.api.Test;

class EmbeddingRouteConfigurationTest {
    @Test
    void deterministicAdapterUsesDeterministicGovernanceProvider() {
        EmbeddingRouteConfiguration route =
                new EmbeddingRouteConfiguration(
                        "local", "deterministic", "", "cloud_primary", "", "local-v1", 64);

        assertEquals("deterministic", route.providerCode());
        assertEquals("local-v1", route.modelName());
        assertEquals(64, route.dimensions());
    }

    @Test
    void deterministicDimensionIsUsedWhenGenericDimensionIsUnset() {
        EmbeddingRouteConfiguration route =
                new EmbeddingRouteConfiguration(
                        "local", "deterministic", "", "cloud_primary", "", "local-v1", 0, 96);

        assertEquals(96, route.dimensions());
    }

    @Test
    void compatibleAdapterUsesConfiguredGovernanceProviderCode() {
        EmbeddingRouteConfiguration route =
                new EmbeddingRouteConfiguration(
                        "local",
                        "openai-compatible",
                        "",
                        "cloud_primary",
                        "bge-m3",
                        "bge-m3",
                        1024);

        assertEquals("cloud_primary", route.providerCode());
        assertEquals("openai-compatible", route.providerType());
        assertEquals("bge-m3", route.profile());
    }

    @Test
    void qwenAndBgeProfilesResolveTheirVerifiedDimensions() {
        EmbeddingRouteConfiguration qwen =
                new EmbeddingRouteConfiguration(
                        "local",
                        "openai-compatible",
                        "",
                        "cloud_primary",
                        "qwen3-embedding-0.6b",
                        "Qwen/Qwen3-Embedding-0.6B",
                        0,
                        64);
        EmbeddingRouteConfiguration bge =
                new EmbeddingRouteConfiguration(
                        "local",
                        "openai-compatible",
                        "",
                        "cloud_primary",
                        "bge-m3",
                        "BAAI/bge-m3",
                        0,
                        64);

        assertEquals(1024, qwen.dimensions());
        assertEquals(1024, bge.dimensions());
    }

    @Test
    void customCompatibleModelRequiresAnExplicitDimension() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new EmbeddingRouteConfiguration(
                                "local",
                                "openai-compatible",
                                "",
                                "cloud_primary",
                                "custom-profile",
                                "custom-model",
                                0,
                                64));
    }

    @Test
    void explicitGovernanceProviderCodeOverridesAdapterDefault() {
        EmbeddingRouteConfiguration route =
                new EmbeddingRouteConfiguration(
                        "local",
                        "openai-compatible",
                        "embedding_cloud",
                        "cloud_primary",
                        "profile-v2",
                        "model-v2",
                        1024);

        assertEquals("embedding_cloud", route.providerCode());
    }

    @Test
    void rejectsUnsupportedAdapterType() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new EmbeddingRouteConfiguration(
                                "local", "unknown", "", "cloud_primary", "", "model", 64));
    }
}
