package com.foodmate.infrastructure.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.foodmate.application.food.port.out.NutritionFoodVectorIndexPort.IndexedFood;
import com.foodmate.application.runtime.model.EmbeddingRouteConfiguration;
import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.service.collection.request.DropCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Optional real-Milvus contract smoke; it creates and removes one isolated collection. */
@EnabledIfEnvironmentVariable(named = "MILVUS_IT_ENABLED", matches = "true")
class MilvusNutritionFoodVectorIndexIntegrationTest {
    private static final int DIMENSIONS = 64;

    @Test
    void indexesAndSearchesNutritionFoodVectors() {
        String database = setting("FOODMATE_RAG_MILVUS_DATABASE", "default");
        String collection =
                "foodmate_nutrition_it_" + UUID.randomUUID().toString().replace("-", "");
        ConnectConfig.ConnectConfigBuilder config =
                ConnectConfig.builder()
                        .uri(setting("FOODMATE_RAG_MILVUS_URI", "http://localhost:19530"))
                        .dbName(database)
                        .connectTimeoutMs(5000)
                        .rpcDeadlineMs(10000)
                        .enablePrecheck(true);
        String token = setting("FOODMATE_RAG_MILVUS_TOKEN", "");
        if (!token.isBlank()) config.token(token);
        MilvusClientV2 client = new MilvusClientV2(config.build());
        try {
            MilvusNutritionFoodVectorIndex index =
                    new MilvusNutritionFoodVectorIndex(
                            client,
                            database,
                            collection,
                            "foodmate_knowledge_it_separate",
                            new EmbeddingRouteConfiguration(
                                    "local",
                                    "deterministic",
                                    "deterministic",
                                    "cloud_primary",
                                    "it-v1",
                                    "deterministic-local-v1",
                                    DIMENSIONS));
            List<Double> vector = unitVector();
            index.upsert(
                    List.of(
                            new IndexedFood(
                                    "nutr_it_" + UUID.randomUUID().toString().replace("-", ""),
                                    1L,
                                    "Oats",
                                    "燕麦",
                                    "dry",
                                    "g",
                                    "integration-test",
                                    "it-v1",
                                    "it-v1",
                                    "oats-dry",
                                    "燕麦 rolled oats",
                                    vector)));
            index.flush();

            var matches = index.search("燕麦片", vector, 5);

            assertEquals(1, matches.size());
            assertEquals(1L, matches.getFirst().nutritionFoodId());
            assertTrue(matches.getFirst().score() > 0.99);
        } finally {
            try {
                if (Boolean.TRUE.equals(
                        client.hasCollection(
                                HasCollectionReq.builder()
                                        .databaseName(database)
                                        .collectionName(collection)
                                        .build())))
                    client.dropCollection(
                            DropCollectionReq.builder()
                                    .databaseName(database)
                                    .collectionName(collection)
                                    .build());
            } finally {
                client.close();
            }
        }
    }

    private static String setting(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static List<Double> unitVector() {
        List<Double> values = new ArrayList<>(java.util.Collections.nCopies(DIMENSIONS, 0.0));
        values.set(0, 1.0);
        return List.copyOf(values);
    }
}
