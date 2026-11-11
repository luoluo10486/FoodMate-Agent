package com.foodmate.infrastructure.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.foodmate.application.knowledge.port.out.KnowledgeRepository;
import com.foodmate.application.knowledge.port.out.KnowledgeSearchPort;
import com.foodmate.application.knowledge.service.KnowledgeIndexWorkerService;
import com.foodmate.application.runtime.model.DeterministicEmbeddingPort;
import com.foodmate.application.runtime.model.EmbeddingRouteConfiguration;
import com.foodmate.application.runtime.service.ModelGovernanceService;
import com.foodmate.application.runtime.service.ModelInvocationService;
import com.foodmate.infrastructure.knowledge.MemoryKnowledgeVectorIndex;
import io.minio.MinioClient;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Optional MinIO-to-Java-knowledge-worker smoke using the deterministic embedding provider. */
@EnabledIfEnvironmentVariable(named = "MINIO_IT_ENABLED", matches = "true")
class MinioKnowledgeIndexIntegrationTest {
    private static final int DIMENSIONS = 64;
    private static final String PUBLIC_SCOPE = "public_published";
    private static final String EMBEDDING_MODEL = "deterministic-local-v1";

    @Test
    void indexesKnowledgeDocumentFromMinioAndCleansUp() {
        String endpoint = requiredSetting("MINIO_ENDPOINT");
        String accessKey = requiredSetting("MINIO_ACCESS_KEY");
        String secretKey = requiredSetting("MINIO_SECRET_KEY");
        String bucket = setting("MINIO_BUCKET", "foodmate-private");
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String objectKey = "knowledge/integration-tests/" + suffix + "/protein-guide.md";
        String version = "it-" + suffix.substring(0, 12);
        long documentId = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        long itemId = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        byte[] content =
                ("# Protein Guide\n\n"
                                + "## Balanced Meals\n\n"
                                + "Beans, eggs, fish, and tofu provide protein. "
                                + "A balanced plate includes vegetables and whole grains.\n")
                        .getBytes(StandardCharsets.UTF_8);

        MinioClient client =
                MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build();
        MinioObjectStorageAdapter storage = new MinioObjectStorageAdapter(client);
        EmbeddingRouteConfiguration route =
                new EmbeddingRouteConfiguration(
                        "local",
                        "deterministic",
                        "deterministic",
                        "cloud_primary",
                        "",
                        EMBEDDING_MODEL,
                        DIMENSIONS);
        ModelGovernanceService governance =
                new ModelGovernanceService(
                        null,
                        "deterministic",
                        "deterministic-local-v1",
                        "deterministic",
                        EMBEDDING_MODEL,
                        "minio-it-route-v1",
                        "minio-it-price-v1",
                        "minio-it-budget-v1",
                        100000,
                        BigDecimal.ZERO,
                        20,
                        2,
                        10000,
                        BigDecimal.ZERO,
                        BigDecimal.ZERO);
        ModelInvocationService models =
                new ModelInvocationService(
                        governance, List.of(), List.of(new DeterministicEmbeddingPort()));
        MemoryKnowledgeVectorIndex index = new MemoryKnowledgeVectorIndex(models, route);
        KnowledgeIndexWorkerService worker =
                new KnowledgeIndexWorkerService(
                        storage,
                        models,
                        index,
                        route,
                        bucket,
                        16,
                        100000,
                        BigDecimal.ZERO,
                        1000,
                        700,
                        80);
        boolean bucketReady = false;
        boolean objectRemoved = false;

        try {
            storage.ensureBucket(bucket);
            bucketReady = true;
            assertFalse(storage.exists(bucket, objectKey));

            storage.put(
                    bucket,
                    objectKey,
                    new ByteArrayInputStream(content),
                    content.length,
                    "text/markdown");

            assertTrue(storage.exists(bucket, objectKey));
            assertArrayEquals(content, storage.read(bucket, objectKey));

            KnowledgeIndexWorkerService.IndexRequest request =
                    new KnowledgeIndexWorkerService.IndexRequest(
                            itemId,
                            documentId,
                            version,
                            1,
                            "local",
                            0,
                            PUBLIC_SCOPE,
                            "Protein Guide",
                            objectKey,
                            EMBEDDING_MODEL,
                            "minio-it-" + suffix);
            KnowledgeRepository.IndexResult result = worker.index(request);
            KnowledgeRepository.IndexResult replay = worker.index(request);

            assertEquals("indexed", result.status());
            assertTrue(result.chunkCount() > 0);
            assertEquals(result.chunkCount(), result.chunks().size());
            assertTrue(result.tokenCount() > 0);
            assertEquals(0, result.costAmount().compareTo(BigDecimal.ZERO));
            assertEquals(
                    result.chunks().stream()
                            .map(KnowledgeRepository.IndexChunk::embeddingId)
                            .toList(),
                    replay.chunks().stream()
                            .map(KnowledgeRepository.IndexChunk::embeddingId)
                            .toList());

            worker.updateVisibility(
                    new KnowledgeIndexWorkerService.VisibilityRequest(
                            documentId, version, "published", 0, PUBLIC_SCOPE, true));
            String query = result.chunks().getFirst().text();
            KnowledgeSearchPort.SearchResult search = index.search(query, PUBLIC_SCOPE);

            assertEquals(1, search.citations().size());
            assertEquals(documentId, search.citations().getFirst().documentId());
            assertEquals("Protein Guide", search.citations().getFirst().title());

            KnowledgeIndexWorkerService.PurgeResult purge =
                    worker.purge(
                            new KnowledgeIndexWorkerService.PurgeRequest(
                                    itemId,
                                    ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE),
                                    documentId,
                                    version,
                                    0,
                                    PUBLIC_SCOPE));

            assertTrue(purge.verifiedAbsent());
            assertEquals(result.chunkCount(), purge.deletedCount());
            assertTrue(index.search(query, PUBLIC_SCOPE).citations().isEmpty());
        } finally {
            try {
                index.deleteDocument(documentId, version);
            } finally {
                if (bucketReady) {
                    if (storage.exists(bucket, objectKey)) storage.delete(bucket, objectKey);
                    objectRemoved = !storage.exists(bucket, objectKey);
                }
            }
        }

        assertTrue(objectRemoved);
    }

    private static String setting(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String requiredSetting(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank())
            throw new IllegalStateException(name + " must be set for the MinIO integration test");
        return value.trim();
    }
}
