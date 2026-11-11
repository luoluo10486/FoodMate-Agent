package com.foodmate.application.knowledge.service;

import com.foodmate.application.common.port.out.ObjectStoragePort;
import com.foodmate.application.knowledge.port.out.KnowledgeRepository;
import com.foodmate.application.knowledge.port.out.KnowledgeVectorIndexPort;
import com.foodmate.application.runtime.model.EmbeddingRouteConfiguration;
import com.foodmate.application.runtime.port.out.EmbeddingPort;
import com.foodmate.application.runtime.service.ModelInvocationService;
import com.foodmate.shared.runtime.RuntimeException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Java 知识索引 Worker：读取对象、解析分块、批量 Embedding 并写入向量索引。 */
@Service
public final class KnowledgeIndexWorkerService {
    private static final String PUBLIC_SCOPE = "public_published";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final ObjectStoragePort storage;
    private final ModelInvocationService models;
    private final KnowledgeVectorIndexPort index;
    private final EmbeddingRouteConfiguration embeddingRoute;
    private final String bucket;
    private final String mode;
    private final int dimensions;
    private final int batchSize;
    private final long batchTokenLimit;
    private final BigDecimal batchCostLimit;
    private final KnowledgeDocumentParser parser = new KnowledgeDocumentParser();
    private final KnowledgeChunker chunker;

    public KnowledgeIndexWorkerService(
            ObjectStoragePort storage,
            ModelInvocationService models,
            KnowledgeVectorIndexPort index,
            EmbeddingRouteConfiguration embeddingRoute,
            @Value("${foodmate.storage.bucket:foodmate-private}") String bucket,
            @Value("${foodmate.rag.embedding-batch-size:32}") int batchSize,
            @Value("${foodmate.rag.batch-token-limit:100000}") long batchTokenLimit,
            @Value("${foodmate.rag.batch-cost-limit:0}") BigDecimal batchCostLimit,
            @Value("${foodmate.rag.chunk-max-characters:1000}") int chunkMaxCharacters,
            @Value("${foodmate.rag.chunk-target-characters:700}") int chunkTargetCharacters,
            @Value("${foodmate.rag.chunk-overlap-characters:80}") int chunkOverlapCharacters) {
        this.storage = require(storage, "storage");
        this.models = require(models, "models");
        this.index = require(index, "index");
        this.embeddingRoute = require(embeddingRoute, "embeddingRoute");
        this.bucket = required(bucket, "bucket");
        this.mode = normalizeMode(embeddingRoute.mode());
        if (batchSize <= 0
                || batchTokenLimit <= 0
                || batchCostLimit == null
                || batchCostLimit.signum() < 0)
            throw new IllegalArgumentException("RAG batch settings are invalid");
        this.dimensions = embeddingRoute.dimensions();
        this.batchSize = batchSize;
        this.batchTokenLimit = batchTokenLimit;
        this.batchCostLimit = batchCostLimit;
        this.chunker =
                new KnowledgeChunker(
                        chunkMaxCharacters, chunkTargetCharacters, chunkOverlapCharacters);
    }

    /** 处理一条索引命令；相同文档版本可安全重复执行。 */
    public KnowledgeRepository.IndexResult index(IndexRequest request) {
        validateRequest(request);
        if (!mode.equals(request.mode()))
            throw failure("RAG_MODE_MISMATCH", "knowledge index mode does not match worker mode");
        if (!embeddingRoute.modelName().equals(request.embeddingModel()))
            throw failure(
                    "RAG_EMBEDDING_MODEL_MISMATCH",
                    "knowledge index model does not match the configured embedding route");
        if (request.tenantId() != 0 || !PUBLIC_SCOPE.equals(request.scope()))
            throw failure("RAG_SCOPE_DENIED", "knowledge index scope is not public");
        byte[] content = storage.read(bucket, safeObjectKey(request.objectKey()));
        String filename = filename(request.objectKey());
        String text = parser.parse(filename, content);
        List<KnowledgeChunker.Chunk> chunks =
                chunker.chunk(text, request.documentId(), request.version());
        if (chunks.isEmpty())
            throw failure("RAG_EMPTY_DOCUMENT", "document contains no indexable chunks");
        EmbeddedChunks embedded = embed(request, chunks);
        if (embedded.tokens() > batchTokenLimit)
            throw failure(
                    "RAG_BATCH_TOKEN_LIMIT_EXCEEDED", "knowledge batch token budget exceeded");
        if (batchCostLimit.signum() > 0 && embedded.cost().compareTo(batchCostLimit) > 0)
            throw failure("RAG_BATCH_COST_LIMIT_EXCEEDED", "knowledge batch cost budget exceeded");
        List<KnowledgeVectorIndexPort.IndexedChunk> indexed = embedded.chunks();
        String fingerprint = mode + ":" + embeddingRoute.modelName();
        index.upsert(
                request.title().isBlank() ? filename : request.title(),
                request.documentId(),
                request.version(),
                fingerprint,
                indexed);
        long tokens = embedded.tokens();
        BigDecimal cost = embedded.cost();
        String modelVersion = embeddingRoute.modelName();
        return new KnowledgeRepository.IndexResult(
                request.itemId(),
                request.documentId(),
                request.version(),
                "indexed",
                indexed.size(),
                null,
                null,
                request.attempt(),
                tokens,
                cost,
                modelVersion,
                request.traceId(),
                indexed.stream()
                        .map(
                                chunk ->
                                        new KnowledgeRepository.IndexChunk(
                                                chunk.chunkNo(),
                                                chunk.embeddingId(),
                                                chunk.sectionPath(),
                                                chunk.text()))
                        .toList());
    }

    /** 应用文档版本可见性；索引内容本身不在这里重建。 */
    public void updateVisibility(VisibilityRequest request) {
        if (request.documentId() <= 0
                || request.version().isBlank()
                || request.tenantId() != 0
                || !PUBLIC_SCOPE.equals(request.scope()))
            throw failure("RAG_SCOPE_DENIED", "knowledge visibility scope is invalid");
        if (!List.of("published", "disabled", "deleted", "draft").contains(request.visibility()))
            throw failure("RAG_VISIBILITY_INVALID", "knowledge visibility is invalid");
        index.updateVisibility(
                request.documentId(),
                request.version(),
                request.visibility(),
                request.currentVersion());
    }

    /** 清理一个文档版本的向量，并返回可重放的删除事实。 */
    public PurgeResult purge(PurgeRequest request) {
        if (request == null
                || request.taskId() <= 0
                || request.requestId() <= 0
                || request.documentId() <= 0
                || request.version().isBlank()
                || request.tenantId() != 0
                || !PUBLIC_SCOPE.equals(request.scope()))
            throw failure("RAG_PURGE_CONTRACT_INVALID", "knowledge purge request is invalid");
        KnowledgeVectorIndexPort.DeletionResult deletion =
                index.deleteDocument(request.documentId(), request.version());
        if (!deletion.verifiedAbsent())
            throw failure("RAG_PURGE_VERIFY_FAILED", "knowledge vector deletion was not verified");
        return new PurgeResult(
                request.taskId(),
                request.requestId(),
                request.documentId(),
                request.version(),
                deletion.backend(),
                deletion.deletedCount(),
                true);
    }

    private EmbeddedChunks embed(IndexRequest request, List<KnowledgeChunker.Chunk> chunks) {
        List<KnowledgeVectorIndexPort.IndexedChunk> result = new ArrayList<>();
        ModelBudgetTotals totals = new ModelBudgetTotals();
        for (int offset = 0; offset < chunks.size(); offset += batchSize) {
            List<KnowledgeChunker.Chunk> batch =
                    chunks.subList(offset, Math.min(chunks.size(), offset + batchSize));
            EmbeddingPort.EmbeddingRequest embeddingRequest =
                    new EmbeddingPort.EmbeddingRequest(
                            "knowledge_index",
                            "route",
                            request.embeddingModel(),
                            batch.stream().map(KnowledgeChunker.Chunk::text).toList(),
                            dimensions,
                            Instant.now().plus(REQUEST_TIMEOUT),
                            REQUEST_TIMEOUT,
                            request.traceId());
            ModelInvocationService.EmbeddingInvocation invocation =
                    models.embed("knowledge_index", "embedding", embeddingRequest, totals.value());
            if (invocation.policy() == null
                    || !embeddingRoute.providerCode().equals(invocation.policy().providerCode())
                    || !embeddingRoute.modelName().equals(invocation.policy().modelName()))
                throw failure(
                        "RAG_EMBEDDING_ROUTE_MISMATCH",
                        "governed embedding route does not match the knowledge index profile");
            if (invocation.response().vectors().size() != batch.size()
                    || invocation.response().vectors().stream()
                            .anyMatch(vector -> vector == null || vector.size() != dimensions))
                throw failure(
                        "RAG_EMBEDDING_INVALID_RESPONSE",
                        "embedding response dimensions are invalid");
            totals.update(invocation);
            for (int index = 0; index < batch.size(); index++) {
                KnowledgeChunker.Chunk chunk = batch.get(index);
                result.add(
                        new KnowledgeVectorIndexPort.IndexedChunk(
                                chunk.chunkNo(),
                                chunk.embeddingId(),
                                chunk.sectionPath(),
                                chunk.text(),
                                invocation.response().vectors().get(index)));
            }
        }
        return new EmbeddedChunks(List.copyOf(result), totals.tokens, totals.cost);
    }

    private String safeObjectKey(String key) {
        if (key == null || key.isBlank() || !key.startsWith("knowledge/") || key.contains(".."))
            throw failure("RAG_OBJECT_KEY_DENIED", "object key is outside knowledge namespace");
        return key;
    }

    private String filename(String key) {
        int slash = key.lastIndexOf('/');
        return slash < 0 ? key : key.substring(slash + 1);
    }

    private void validateRequest(IndexRequest request) {
        if (request == null
                || request.itemId() <= 0
                || request.documentId() <= 0
                || request.version().isBlank()
                || request.attempt() < 1
                || request.attempt() > 3
                || request.objectKey().isBlank()
                || request.traceId().isBlank())
            throw failure("RAG_INDEX_CONTRACT_INVALID", "knowledge index request is invalid");
    }

    private String normalizeMode(String value) {
        String normalized = value == null ? "stub" : value.trim().toLowerCase(Locale.ROOT);
        if (!List.of("stub", "local").contains(normalized))
            throw failure("RAG_MODE_INVALID", "RAG mode is invalid");
        return normalized;
    }

    private RuntimeException failure(String code, String message) {
        return new RuntimeException(code, message);
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank())
            throw new IllegalArgumentException(name + " is blank");
        return value.trim();
    }

    private static <T> T require(T value, String name) {
        if (value == null) throw new IllegalArgumentException(name + " is null");
        return value;
    }

    public record IndexRequest(
            long itemId,
            long documentId,
            String version,
            int attempt,
            String mode,
            int tenantId,
            String scope,
            String title,
            String objectKey,
            String embeddingModel,
            String traceId) {
        public IndexRequest {
            version = version == null ? "" : version.trim();
            mode = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
            scope = scope == null ? "" : scope.trim();
            title = title == null ? "" : title.trim();
            objectKey = objectKey == null ? "" : objectKey.trim();
            embeddingModel =
                    embeddingModel == null || embeddingModel.isBlank()
                            ? "deterministic-local-v1"
                            : embeddingModel.trim();
            traceId = traceId == null ? "" : traceId.trim();
        }
    }

    public record VisibilityRequest(
            long documentId,
            String version,
            String visibility,
            int tenantId,
            String scope,
            boolean currentVersion) {
        public VisibilityRequest {
            version = version == null ? "" : version.trim();
            visibility = visibility == null ? "" : visibility.trim();
            scope = scope == null ? "" : scope.trim();
        }
    }

    /** 向量索引清理命令的最小契约。 */
    public record PurgeRequest(
            long taskId,
            long requestId,
            long documentId,
            String version,
            int tenantId,
            String scope) {
        public PurgeRequest {
            version = version == null ? "" : version.trim();
            scope = scope == null ? "" : scope.trim();
        }
    }

    /** 向量清理结果，字段可直接映射到 retention result topic。 */
    public record PurgeResult(
            long taskId,
            long requestId,
            long documentId,
            String version,
            String backend,
            int deletedCount,
            boolean verifiedAbsent) {}

    private static final class ModelBudgetTotals {
        private com.foodmate.application.runtime.model.ModelBudgetGuard.Totals totals =
                com.foodmate.application.runtime.model.ModelBudgetGuard.Totals.empty();
        private long tokens;
        private BigDecimal cost = BigDecimal.ZERO;

        private com.foodmate.application.runtime.model.ModelBudgetGuard.Totals value() {
            return totals;
        }

        private void update(ModelInvocationService.EmbeddingInvocation invocation) {
            totals = invocation.totals();
            tokens += invocation.response().usage().totalTokens();
            cost = cost.add(invocation.costCny());
        }
    }

    private record EmbeddedChunks(
            List<KnowledgeVectorIndexPort.IndexedChunk> chunks, long tokens, BigDecimal cost) {}
}
