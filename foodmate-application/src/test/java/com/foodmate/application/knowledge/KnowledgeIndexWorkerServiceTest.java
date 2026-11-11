package com.foodmate.application.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.foodmate.application.common.port.out.ObjectStoragePort;
import com.foodmate.application.knowledge.port.out.KnowledgeRepository;
import com.foodmate.application.knowledge.port.out.KnowledgeVectorIndexPort;
import com.foodmate.application.knowledge.service.KnowledgeIndexWorkerService;
import com.foodmate.application.runtime.model.DeterministicChatModelPort;
import com.foodmate.application.runtime.model.DeterministicEmbeddingPort;
import com.foodmate.application.runtime.model.EmbeddingRouteConfiguration;
import com.foodmate.application.runtime.service.ModelGovernanceService;
import com.foodmate.application.runtime.service.ModelInvocationService;
import com.foodmate.shared.runtime.RuntimeException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class KnowledgeIndexWorkerServiceTest {
    private ObjectStoragePort storage;
    private ModelInvocationService models;
    private KnowledgeVectorIndexPort index;

    @BeforeEach
    void setUp() {
        storage = mock(ObjectStoragePort.class);
        ModelGovernanceService governance =
                new ModelGovernanceService(
                        null,
                        "deterministic",
                        "deterministic-local-v1",
                        "deterministic",
                        "deterministic-local-v1",
                        "route-v1",
                        "price-v1",
                        "budget-v1",
                        10000,
                        BigDecimal.ZERO,
                        20,
                        2,
                        10000,
                        BigDecimal.ZERO,
                        BigDecimal.ZERO);
        models =
                new ModelInvocationService(
                        governance,
                        List.of(new DeterministicChatModelPort()),
                        List.of(new DeterministicEmbeddingPort()));
        index = mock(KnowledgeVectorIndexPort.class);
    }

    @Test
    void indexesPublishesVisibilityAndPurgesIdempotently() {
        when(storage.read("bucket", "knowledge/public/7/guide.md"))
                .thenReturn("# Protein\n\nProtein".getBytes(StandardCharsets.UTF_8));
        when(index.deleteDocument(7, "v1"))
                .thenReturn(
                        new KnowledgeVectorIndexPort.DeletionResult("memory", 1, true),
                        new KnowledgeVectorIndexPort.DeletionResult("memory", 0, true));
        KnowledgeIndexWorkerService worker = worker(100000);

        KnowledgeRepository.IndexResult result = worker.index(request(7, 10));
        worker.index(request(7, 10));
        worker.updateVisibility(
                new KnowledgeIndexWorkerService.VisibilityRequest(
                        7, "v1", "published", 0, "public_published", true));

        assertEquals("indexed", result.status());
        assertEquals(1, result.chunkCount());
        verify(index, times(2))
                .upsert(
                        eq("Guide"),
                        eq(7L),
                        eq("v1"),
                        eq("stub:deterministic-local-v1"),
                        anyList());
        verify(index).updateVisibility(7, "v1", "published", true);

        KnowledgeIndexWorkerService.PurgeResult purge =
                worker.purge(
                        new KnowledgeIndexWorkerService.PurgeRequest(
                                20, 30, 7, "v1", 0, "public_published"));
        KnowledgeIndexWorkerService.PurgeResult repeated =
                worker.purge(
                        new KnowledgeIndexWorkerService.PurgeRequest(
                                21, 31, 7, "v1", 0, "public_published"));

        assertEquals("memory", purge.backend());
        assertEquals(0, repeated.deletedCount());
        verify(index, times(2)).deleteDocument(7, "v1");
    }

    @Test
    void stopsWhenEmbeddingBatchBudgetIsExceeded() {
        when(storage.read("bucket", "knowledge/public/7/guide.md"))
                .thenReturn("# Protein\n\nProtein".getBytes(StandardCharsets.UTF_8));
        KnowledgeIndexWorkerService worker = worker(1);

        RuntimeException exception =
                assertThrows(RuntimeException.class, () -> worker.index(request(7, 10)));

        assertEquals("RAG_BATCH_TOKEN_LIMIT_EXCEEDED", exception.code());
    }

    private KnowledgeIndexWorkerService worker(long tokenLimit) {
        return new KnowledgeIndexWorkerService(
                storage,
                models,
                index,
                embeddingRoute(),
                "bucket",
                2,
                tokenLimit,
                BigDecimal.ZERO,
                1000,
                700,
                80);
    }

    private KnowledgeIndexWorkerService.IndexRequest request(long documentId, long itemId) {
        return new KnowledgeIndexWorkerService.IndexRequest(
                itemId,
                documentId,
                "v1",
                1,
                "stub",
                0,
                "public_published",
                "Guide",
                "knowledge/public/7/guide.md",
                "deterministic-local-v1",
                "trace-1");
    }

    private EmbeddingRouteConfiguration embeddingRoute() {
        return new EmbeddingRouteConfiguration(
                "stub",
                "deterministic",
                "deterministic",
                "cloud_primary",
                "",
                "deterministic-local-v1",
                8);
    }
}
