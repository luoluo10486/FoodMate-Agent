package com.foodmate.infrastructure.knowledge;

import com.foodmate.application.knowledge.port.out.KnowledgeSearchPort;
import com.foodmate.application.knowledge.port.out.KnowledgeVectorIndexPort;
import com.foodmate.application.runtime.model.EmbeddingRouteConfiguration;
import com.foodmate.application.runtime.model.ModelBudgetGuard;
import com.foodmate.application.runtime.port.out.EmbeddingPort;
import com.foodmate.application.runtime.service.ModelInvocationService;
import com.foodmate.shared.runtime.RuntimeException;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.CreateCollectionReq.CollectionSchema;
import io.milvus.v2.service.collection.request.CreateCollectionReq.FieldSchema;
import io.milvus.v2.service.collection.request.DescribeCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.QueryReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.UpsertReq;
import io.milvus.v2.service.vector.request.data.FloatVec;
import io.milvus.v2.service.vector.response.QueryResp;
import io.milvus.v2.service.vector.response.SearchResp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/** Milvus 向量索引适配器，保持既有 collection 字段和过滤语义。 */
@Component
@Primary
@ConditionalOnProperty(name = "foodmate.rag.java-index.backend", havingValue = "milvus")
public final class MilvusKnowledgeVectorIndex implements KnowledgeVectorIndexPort {
    private static final String PUBLIC_SCOPE = "public_published";
    private static final String PRIMARY_FIELD = "embedding_id";
    private static final String VECTOR_FIELD = "vector";
    private static final int QUERY_PAGE_SIZE = 1000;
    private static final int SEARCH_LIMIT = 12;
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(10);

    private final MilvusClientV2 client;
    private final ModelInvocationService models;
    private final EmbeddingRouteConfiguration embeddingRoute;
    private final String database;
    private final String collection;
    private final String embeddingFingerprint;
    private final int dimensions;
    private final AtomicBoolean prepared = new AtomicBoolean();

    public MilvusKnowledgeVectorIndex(
            MilvusClientV2 client,
            ModelInvocationService models,
            @Value("${foodmate.rag.milvus.database:default}") String database,
            @Value(
                            "${foodmate.rag.milvus.collection:${FOODMATE_RAG_MILVUS_COLLECTION:foodmate_knowledge_chunks}}")
                    String collection,
            EmbeddingRouteConfiguration embeddingRoute) {
        this.client = Objects.requireNonNull(client, "client");
        this.models = Objects.requireNonNull(models, "models");
        this.embeddingRoute = Objects.requireNonNull(embeddingRoute, "embeddingRoute");
        this.database = required(database, "database");
        this.collection = required(collection, "collection");
        String normalizedMode =
                required(embeddingRoute.mode(), "mode").toLowerCase(java.util.Locale.ROOT);
        if (!"local".equals(normalizedMode))
            throw new IllegalArgumentException("Milvus vector index requires local RAG mode");
        if (!collection.matches("[a-zA-Z0-9_]+"))
            throw new IllegalArgumentException("Milvus collection name is invalid");
        this.embeddingFingerprint = normalizedMode + ":" + embeddingRoute.modelName();
        this.dimensions = embeddingRoute.dimensions();
    }

    @Override
    public void upsert(
            String title,
            long documentId,
            String version,
            String embeddingFingerprint,
            List<IndexedChunk> chunks) {
        if (documentId <= 0 || version == null || version.isBlank())
            throw new IllegalArgumentException("Milvus upsert identity is invalid");
        if (chunks == null || chunks.isEmpty())
            throw new IllegalArgumentException("Milvus upsert chunks are empty");
        validateFingerprint(embeddingFingerprint);
        chunks.forEach(this::validateChunk);
        prepare();
        try {
            String filter = documentFilter(documentId, version);
            List<Map<String, Object>> existing = queryAll(filter, List.of(PRIMARY_FIELD));
            List<Object> staleIds =
                    existing.stream()
                            .map(row -> row.get(PRIMARY_FIELD))
                            .filter(Objects::nonNull)
                            .filter(
                                    id ->
                                            chunks.stream()
                                                    .noneMatch(
                                                            chunk ->
                                                                    chunk.embeddingId()
                                                                            .equals(id.toString())))
                            .toList();
            if (!staleIds.isEmpty()) deleteByIds(staleIds);
            List<JsonObject> rows =
                    chunks.stream()
                            .map(
                                    chunk ->
                                            row(
                                                    title,
                                                    documentId,
                                                    version,
                                                    embeddingFingerprint,
                                                    chunk))
                            .toList();
            client.upsert(
                    UpsertReq.builder()
                            .databaseName(database)
                            .collectionName(collection)
                            .data(rows)
                            .build());
            flush();
        } catch (RuntimeException exception) {
            throw exception;
        } catch (java.lang.RuntimeException exception) {
            throw failure("RAG_MILVUS_WRITE_FAILED", "Milvus upsert failed", exception);
        }
    }

    @Override
    public void updateVisibility(
            long documentId, String version, String visibility, boolean currentVersion) {
        if (documentId <= 0 || version == null || version.isBlank())
            throw new IllegalArgumentException("Milvus visibility identity is invalid");
        if (!List.of("published", "disabled", "deleted", "draft").contains(visibility))
            throw failure("RAG_VISIBILITY_INVALID", "knowledge visibility is invalid", null);
        prepare();
        try {
            List<Map<String, Object>> rows =
                    queryAll(
                            documentFilter(documentId, version),
                            List.of(
                                    PRIMARY_FIELD,
                                    VECTOR_FIELD,
                                    "embedding_fingerprint",
                                    "document_id",
                                    "title",
                                    "version",
                                    "section_path",
                                    "text",
                                    "tenant_id",
                                    "scope",
                                    "indexed",
                                    "visibility",
                                    "deleted",
                                    "current_version"));
            if (rows.isEmpty() && "published".equals(visibility))
                throw failure(
                        "RAG_MILVUS_VISIBILITY_TARGET_NOT_FOUND",
                        "Milvus visibility target is not indexed",
                        null);
            if (rows.isEmpty()) return;
            List<JsonObject> updated = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) {
                row.put("visibility", visibility);
                row.put("deleted", "deleted".equals(visibility));
                row.put("current_version", currentVersion);
                updated.add(jsonRow(row));
            }
            client.upsert(
                    UpsertReq.builder()
                            .databaseName(database)
                            .collectionName(collection)
                            .data(updated)
                            .build());
            flush();
        } catch (RuntimeException exception) {
            throw exception;
        } catch (java.lang.RuntimeException exception) {
            throw failure("RAG_MILVUS_WRITE_FAILED", "Milvus visibility update failed", exception);
        }
    }

    @Override
    public DeletionResult deleteDocument(long documentId, String version) {
        if (documentId <= 0 || version == null || version.isBlank())
            throw new IllegalArgumentException("Milvus delete identity is invalid");
        if (!hasCollection()) return new DeletionResult("milvus", 0, true);
        prepare();
        try {
            String filter = documentFilter(documentId, version);
            List<Map<String, Object>> rows = queryAll(filter, List.of(PRIMARY_FIELD));
            List<Object> ids =
                    rows.stream()
                            .map(row -> row.get(PRIMARY_FIELD))
                            .filter(Objects::nonNull)
                            .toList();
            if (!ids.isEmpty()) deleteByIds(ids);
            flush();
            boolean absent = queryAll(filter, List.of(PRIMARY_FIELD)).isEmpty();
            return new DeletionResult("milvus", ids.size(), absent);
        } catch (RuntimeException exception) {
            throw exception;
        } catch (java.lang.RuntimeException exception) {
            throw failure("RAG_MILVUS_DELETE_FAILED", "Milvus vector delete failed", exception);
        }
    }

    @Override
    public SearchResult search(String query, String knowledgeScope) {
        if (!PUBLIC_SCOPE.equals(knowledgeScope))
            throw failure("RAG_SCOPE_DENIED", "only public_published scope is supported", null);
        if (query == null || query.isBlank()) return new SearchResult(List.of());
        prepare();
        List<Double> vector = queryVector(query);
        try {
            SearchResp response =
                    client.search(
                            SearchReq.builder()
                                    .databaseName(database)
                                    .collectionName(collection)
                                    .annsField(VECTOR_FIELD)
                                    .metricType(IndexParam.MetricType.COSINE)
                                    .topK(SEARCH_LIMIT)
                                    .filter(searchFilter())
                                    .outputFields(
                                            List.of(
                                                    PRIMARY_FIELD,
                                                    "document_id",
                                                    "title",
                                                    "version",
                                                    "section_path",
                                                    "text",
                                                    "current_version",
                                                    "embedding_fingerprint"))
                                    .data(List.of(new FloatVec(toFloatArray(vector))))
                                    .build());
            List<SearchResp.SearchResult> hits =
                    response.getSearchResults() == null || response.getSearchResults().isEmpty()
                            ? List.of()
                            : response.getSearchResults().getFirst();
            return citations(hits);
        } catch (RuntimeException exception) {
            throw exception;
        } catch (java.lang.RuntimeException exception) {
            throw failure("RAG_MILVUS_SEARCH_FAILED", "Milvus search failed", exception);
        }
    }

    private SearchResult citations(List<SearchResp.SearchResult> hits) {
        List<Citation> result = new ArrayList<>();
        Map<Long, Integer> perDocument = new HashMap<>();
        for (SearchResp.SearchResult hit : hits.stream().limit(6).toList()) {
            Map<String, Object> entity = hit.getEntity() == null ? Map.of() : hit.getEntity();
            long documentId = longValue(entity.get("document_id"));
            if (documentId <= 0 || perDocument.getOrDefault(documentId, 0) >= 2) continue;
            perDocument.merge(documentId, 1, Integer::sum);
            String text = stringValue(entity.get("text"));
            result.add(
                    new KnowledgeSearchPort.Citation(
                            documentId,
                            stringValue(entity.get(PRIMARY_FIELD)),
                            defaultValue(stringValue(entity.get("title")), "Knowledge"),
                            defaultValue(stringValue(entity.get("version")), "1"),
                            stringValue(entity.get("section_path")),
                            snippet(text)));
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
            throw failure(
                    "RAG_EMBEDDING_ROUTE_MISMATCH",
                    "governed embedding route does not match the knowledge index profile",
                    null);
        List<List<Double>> vectors = invocation.response().vectors();
        if (vectors.size() != 1 || vectors.getFirst().size() != dimensions)
            throw failure(
                    "RAG_EMBEDDING_INVALID_RESPONSE", "embedding dimensions are invalid", null);
        return vectors.getFirst();
    }

    private void prepare() {
        if (prepared.get()) return;
        synchronized (prepared) {
            if (prepared.get()) return;
            try {
                if (!hasCollection()) {
                    CollectionSchema schema =
                            CollectionSchema.builder()
                                    .fieldSchemaList(
                                            List.of(
                                                    FieldSchema.builder()
                                                            .name(PRIMARY_FIELD)
                                                            .dataType(DataType.VarChar)
                                                            .maxLength(128)
                                                            .isPrimaryKey(true)
                                                            .autoID(false)
                                                            .build(),
                                                    FieldSchema.builder()
                                                            .name(VECTOR_FIELD)
                                                            .dataType(DataType.FloatVector)
                                                            .dimension(dimensions)
                                                            .build()))
                                    .enableDynamicField(true)
                                    .build();
                    client.createCollection(
                            CreateCollectionReq.builder()
                                    .databaseName(database)
                                    .collectionName(collection)
                                    .collectionSchema(schema)
                                    .indexParam(
                                            IndexParam.builder()
                                                    .fieldName(VECTOR_FIELD)
                                                    .indexType(IndexParam.IndexType.FLAT)
                                                    .metricType(IndexParam.MetricType.COSINE)
                                                    .build())
                                    .build());
                } else {
                    verifyDimension();
                    verifyIdentity();
                }
                client.loadCollection(
                        LoadCollectionReq.builder()
                                .databaseName(database)
                                .collectionName(collection)
                                .sync(true)
                                .build());
                prepared.set(true);
            } catch (RuntimeException exception) {
                throw exception;
            } catch (java.lang.RuntimeException exception) {
                throw failure(
                        "RAG_MILVUS_UNAVAILABLE", "Milvus collection is unavailable", exception);
            }
        }
    }

    private void verifyDimension() {
        var description =
                client.describeCollection(
                        DescribeCollectionReq.builder()
                                .databaseName(database)
                                .collectionName(collection)
                                .build());
        FieldSchema vector =
                description.getCollectionSchema() == null
                        ? null
                        : description.getCollectionSchema().getField(VECTOR_FIELD);
        if (vector == null || !DataType.FloatVector.equals(vector.getDataType()))
            throw failure("RAG_MILVUS_SCHEMA_INVALID", "Milvus vector field is invalid", null);
        if (vector.getDimension() != null && vector.getDimension() != dimensions)
            throw failure(
                    "RAG_MILVUS_DIMENSION_MISMATCH",
                    "Milvus vector dimension does not match embedding model",
                    null);
    }

    private void verifyIdentity() {
        List<Map<String, Object>> rows =
                queryAll("", List.of(PRIMARY_FIELD, "embedding_fingerprint"));
        if (rows.isEmpty()) return;
        String actual = stringValue(rows.getFirst().get("embedding_fingerprint"));
        if (actual.isBlank())
            throw failure(
                    "RAG_MILVUS_MODEL_MISMATCH",
                    "Milvus collection has no embedding identity metadata",
                    null);
        if (!embeddingFingerprint.equals(actual))
            throw failure(
                    "RAG_MILVUS_MODEL_MISMATCH",
                    "Milvus embedding identity does not match the configured provider",
                    null);
    }

    private List<Map<String, Object>> queryAll(String filter, List<String> fields) {
        List<Map<String, Object>> result = new ArrayList<>();
        long offset = 0;
        while (true) {
            QueryResp response =
                    client.query(
                            QueryReq.builder()
                                    .databaseName(database)
                                    .collectionName(collection)
                                    .filter(filter == null ? "" : filter)
                                    .outputFields(fields)
                                    .offset(offset)
                                    .limit(QUERY_PAGE_SIZE)
                                    .build());
            List<QueryResp.QueryResult> page =
                    response.getQueryResults() == null ? List.of() : response.getQueryResults();
            if (page.isEmpty()) break;
            page.stream()
                    .map(QueryResp.QueryResult::getEntity)
                    .filter(Objects::nonNull)
                    .forEach(result::add);
            if (page.size() < QUERY_PAGE_SIZE) break;
            offset += page.size();
        }
        return result;
    }

    private void deleteByIds(List<Object> ids) {
        client.delete(
                DeleteReq.builder()
                        .databaseName(database)
                        .collectionName(collection)
                        .ids(ids)
                        .build());
    }

    private void flush() {
        client.flush(
                io.milvus.v2.service.utility.request.FlushReq.builder()
                        .databaseName(database)
                        .collectionNames(List.of(collection))
                        .waitFlushedTimeoutMs(QUERY_TIMEOUT.toMillis())
                        .build());
    }

    private boolean hasCollection() {
        return Boolean.TRUE.equals(
                client.hasCollection(
                        HasCollectionReq.builder()
                                .databaseName(database)
                                .collectionName(collection)
                                .build()));
    }

    private JsonObject row(
            String title, long documentId, String version, String fingerprint, IndexedChunk chunk) {
        JsonObject row = new JsonObject();
        row.addProperty(PRIMARY_FIELD, chunk.embeddingId());
        row.add(VECTOR_FIELD, vector(chunk.vector()));
        row.addProperty("embedding_fingerprint", fingerprint);
        row.addProperty("document_id", Long.toString(documentId));
        row.addProperty("title", title == null || title.isBlank() ? "Knowledge" : title);
        row.addProperty("version", version);
        row.addProperty("section_path", chunk.sectionPath());
        row.addProperty("text", chunk.text());
        row.addProperty("tenant_id", 0);
        row.addProperty("scope", PUBLIC_SCOPE);
        row.addProperty("visibility", "draft");
        row.addProperty("indexed", true);
        row.addProperty("deleted", false);
        row.addProperty("current_version", true);
        return row;
    }

    private JsonObject jsonRow(Map<String, Object> values) {
        JsonObject row = new JsonObject();
        values.forEach((key, value) -> addJsonValue(row, key, value));
        return row;
    }

    private void addJsonValue(JsonObject row, String key, Object value) {
        if (value == null) return;
        if (value instanceof Number number) row.addProperty(key, number);
        else if (value instanceof Boolean bool) row.addProperty(key, bool);
        else if (value instanceof Iterable<?> values) {
            JsonArray array = new JsonArray();
            values.forEach(item -> addJsonValue(array, item));
            row.add(key, array);
        } else row.addProperty(key, value.toString());
    }

    private void addJsonValue(JsonArray array, Object value) {
        if (value == null) array.add(com.google.gson.JsonNull.INSTANCE);
        else if (value instanceof Number number) array.add(number);
        else if (value instanceof Boolean bool) array.add(bool);
        else array.add(value.toString());
    }

    private JsonArray vector(List<Double> values) {
        JsonArray array = new JsonArray();
        values.forEach(array::add);
        return array;
    }

    private float[] toFloatArray(List<Double> values) {
        float[] result = new float[values.size()];
        for (int index = 0; index < values.size(); index++)
            result[index] = values.get(index).floatValue();
        return result;
    }

    private void validateChunk(IndexedChunk chunk) {
        if (chunk == null || chunk.vector().size() != dimensions)
            throw failure(
                    "RAG_EMBEDDING_INVALID_RESPONSE", "embedding dimensions are invalid", null);
    }

    private void validateFingerprint(String value) {
        if (value == null || value.isBlank() || !embeddingFingerprint.equals(value))
            throw failure(
                    "RAG_MILVUS_MODEL_MISMATCH",
                    "Milvus embedding identity does not match the configured provider",
                    null);
    }

    private String documentFilter(long documentId, String version) {
        return "document_id == \""
                + escape(Long.toString(documentId))
                + "\" and version == \""
                + escape(version)
                + "\"";
    }

    private String searchFilter() {
        return "tenant_id == 0 and scope == \""
                + PUBLIC_SCOPE
                + "\" and visibility == \"published\" and indexed == true and deleted == false and current_version == true and embedding_fingerprint == \""
                + escape(embeddingFingerprint)
                + "\"";
    }

    private String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String snippet(String value) {
        String normalized = value == null ? "" : value.replaceAll("\\s+", " ").trim();
        return normalized.substring(0, Math.min(240, normalized.length()));
    }

    private long longValue(Object value) {
        if (value instanceof Number number) return number.longValue();
        try {
            return value == null ? 0 : Long.parseLong(value.toString());
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    private String stringValue(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private String defaultValue(String value, String fallback) {
        return value.isBlank() ? fallback : value;
    }

    private RuntimeException failure(String code, String message, Throwable cause) {
        RuntimeException exception = new RuntimeException(code, message);
        if (cause != null) exception.initCause(cause);
        return exception;
    }

    private String required(String value, String name) {
        if (value == null || value.isBlank())
            throw new IllegalArgumentException(name + " is blank");
        return value.trim();
    }
}
