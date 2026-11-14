package com.foodmate.infrastructure.knowledge;

import com.foodmate.application.knowledge.port.out.KnowledgeVectorIndexPort;
import com.foodmate.application.runtime.model.EmbeddingRouteConfiguration;
import com.foodmate.application.runtime.model.ModelBudgetGuard;
import com.foodmate.application.runtime.port.out.EmbeddingPort;
import com.foodmate.application.runtime.service.ModelInvocationService;
import com.foodmate.shared.runtime.RuntimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/** 可重复的 Java 向量索引实现；用于 local-stub、契约测试和 Milvus 切换前的灰度。 */
@Component
@Primary
@ConditionalOnProperty(
        name = "foodmate.rag.java-index.backend",
        havingValue = "memory",
        matchIfMissing = true)
public final class MemoryKnowledgeVectorIndex implements KnowledgeVectorIndexPort {
    private static final String PUBLIC_SCOPE = "public_published";
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(10);

    private final ModelInvocationService models;
    private final EmbeddingRouteConfiguration embeddingRoute;
    private final int dimensions;
    private final Map<String, Entry> values = new ConcurrentHashMap<>();

    public MemoryKnowledgeVectorIndex(
            ModelInvocationService models, EmbeddingRouteConfiguration embeddingRoute) {
        if (models == null || embeddingRoute == null)
            throw new IllegalArgumentException("memory index settings are invalid");
        this.models = models;
        this.embeddingRoute = embeddingRoute;
        this.dimensions = embeddingRoute.dimensions();
    }

    @Override
    public void upsert(
            String title,
            long documentId,
            String version,
            String embeddingFingerprint,
            List<IndexedChunk> chunks) {
        if (documentId <= 0
                || version == null
                || version.isBlank()
                || chunks == null
                || chunks.isEmpty())
            throw new IllegalArgumentException("memory index upsert is invalid");
        chunks.forEach(
                chunk -> {
                    if (chunk == null || chunk.vector().size() != dimensions)
                        throw new RuntimeException(
                                "RAG_EMBEDDING_INVALID_RESPONSE",
                                "embedding dimensions are invalid");
                });
        values.entrySet()
                .removeIf(
                        entry ->
                                entry.getValue().documentId() == documentId
                                        && entry.getValue().version().equals(version)
                                        && chunks.stream()
                                                .noneMatch(
                                                        chunk ->
                                                                chunk.embeddingId()
                                                                        .equals(entry.getKey())));
        for (IndexedChunk chunk : chunks)
            values.put(
                    chunk.embeddingId(),
                    new Entry(
                            title == null || title.isBlank() ? "Knowledge" : title,
                            documentId,
                            version,
                            embeddingFingerprint,
                            chunk,
                            "draft",
                            true,
                            false,
                            true));
    }

    @Override
    public void updateVisibility(
            long documentId, String version, String visibility, boolean currentVersion) {
        if (!List.of("published", "disabled", "deleted", "draft").contains(visibility))
            throw new RuntimeException("RAG_VISIBILITY_INVALID", "knowledge visibility is invalid");
        values.replaceAll(
                (key, entry) ->
                        entry.documentId() == documentId && entry.version().equals(version)
                                ? entry.withVisibility(visibility, currentVersion)
                                : entry);
    }

    @Override
    public DeletionResult deleteDocument(long documentId, String version) {
        int[] deleted = {0};
        values.entrySet()
                .removeIf(
                        entry -> {
                            boolean match =
                                    entry.getValue().documentId() == documentId
                                            && entry.getValue().version().equals(version);
                            if (match) deleted[0]++;
                            return match;
                        });
        boolean remaining =
                values.values().stream()
                        .anyMatch(
                                entry ->
                                        entry.documentId() == documentId
                                                && entry.version().equals(version));
        return new DeletionResult("memory", deleted[0], !remaining);
    }

    @Override
    public SearchResult search(String query, String knowledgeScope) {
        if (!PUBLIC_SCOPE.equals(knowledgeScope))
            throw new RuntimeException(
                    "RAG_SCOPE_DENIED", "only public_published scope is supported");
        if (query == null || query.isBlank()) return new SearchResult(List.of());
        List<Double> queryVector = queryVector(query);
        List<Scored> scored =
                values.values().stream()
                        .filter(
                                entry ->
                                        entry.tenantId() == 0
                                                && PUBLIC_SCOPE.equals(entry.scope())
                                                && "published".equals(entry.visibility())
                                                && entry.indexed()
                                                && !entry.deleted()
                                                && entry.currentVersion())
                        .map(
                                entry ->
                                        new Scored(
                                                cosine(queryVector, entry.chunk().vector()), entry))
                        .filter(value -> value.score() > 0)
                        .sorted(
                                Comparator.comparingDouble(Scored::score)
                                        .reversed()
                                        .thenComparing(
                                                value -> value.entry().chunk().embeddingId()))
                        .limit(12)
                        .toList();
        List<Citation> result = new ArrayList<>();
        Map<Long, Integer> perDocument = new ConcurrentHashMap<>();
        for (Scored value : scored.stream().limit(6).toList()) {
            Entry entry = value.entry();
            int count = perDocument.getOrDefault(entry.documentId(), 0);
            if (count >= 2) continue;
            perDocument.put(entry.documentId(), count + 1);
            result.add(
                    new Citation(
                            entry.documentId(),
                            entry.chunk().embeddingId(),
                            entry.title(),
                            entry.version(),
                            entry.chunk().sectionPath(),
                            snippet(entry.chunk().text())));
            if (result.size() == 4) break;
        }
        return new SearchResult(List.copyOf(result));
    }

    private List<Double> queryVector(String query) {
        EmbeddingPort.EmbeddingRequest request =
                new EmbeddingPort.EmbeddingRequest(
                        "knowledge_search",
                        "route",
                        embeddingRoute.modelName(),
                        List.of(query),
                        embeddingRoute.dimensions(),
                        Instant.now().plus(QUERY_TIMEOUT),
                        QUERY_TIMEOUT,
                        "knowledge-search");
        ModelInvocationService.EmbeddingInvocation invocation =
                models.embed(
                        "knowledge_search", "embedding", request, ModelBudgetGuard.Totals.empty());
        if (invocation.policy() == null
                || !embeddingRoute.providerCode().equals(invocation.policy().providerCode())
                || !embeddingRoute.modelName().equals(invocation.policy().modelName()))
            throw new RuntimeException(
                    "RAG_EMBEDDING_ROUTE_MISMATCH",
                    "governed embedding route does not match the knowledge index profile");
        List<List<Double>> vectors = invocation.response().vectors();
        if (vectors.size() != 1)
            throw new RuntimeException(
                    "RAG_EMBEDDING_INVALID_RESPONSE", "embedding response count is invalid");
        List<Double> vector = vectors.getFirst();
        if (vector.size() != dimensions)
            throw new RuntimeException(
                    "RAG_EMBEDDING_INVALID_RESPONSE", "embedding dimensions are invalid");
        return vector;
    }

    private double cosine(List<Double> left, List<Double> right) {
        if (left.size() != right.size()) return 0;
        double dot = 0;
        double leftNorm = 0;
        double rightNorm = 0;
        for (int index = 0; index < left.size(); index++) {
            dot += left.get(index) * right.get(index);
            leftNorm += left.get(index) * left.get(index);
            rightNorm += right.get(index) * right.get(index);
        }
        return leftNorm == 0 || rightNorm == 0 ? 0 : dot / Math.sqrt(leftNorm * rightNorm);
    }

    private String snippet(String value) {
        return value.replaceAll("\\s+", " ")
                .trim()
                .substring(0, Math.min(240, value.replaceAll("\\s+", " ").trim().length()));
    }

    private record Scored(double score, Entry entry) {}

    private record Entry(
            String title,
            long documentId,
            String version,
            String embeddingFingerprint,
            IndexedChunk chunk,
            String visibility,
            boolean indexed,
            boolean deleted,
            boolean currentVersion) {
        private int tenantId() {
            return 0;
        }

        private String scope() {
            return PUBLIC_SCOPE;
        }

        private Entry withVisibility(String value, boolean current) {
            return new Entry(
                    title,
                    documentId,
                    version,
                    embeddingFingerprint,
                    chunk,
                    value,
                    indexed,
                    "deleted".equals(value),
                    current);
        }
    }
}
