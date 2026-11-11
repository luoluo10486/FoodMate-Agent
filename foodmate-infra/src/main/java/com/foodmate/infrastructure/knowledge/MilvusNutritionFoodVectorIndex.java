package com.foodmate.infrastructure.knowledge;

import com.foodmate.application.food.port.out.NutritionFoodVectorIndexPort;
import com.foodmate.application.food.port.out.NutritionFoodVectorIndexPort.IndexedFood;
import com.foodmate.application.food.port.out.NutritionFoodVectorIndexPort.Match;
import com.foodmate.application.runtime.model.EmbeddingRouteConfiguration;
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
import io.milvus.v2.service.vector.request.QueryReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.UpsertReq;
import io.milvus.v2.service.vector.request.data.FloatVec;
import io.milvus.v2.service.vector.response.QueryResp;
import io.milvus.v2.service.vector.response.SearchResp;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 独立营养目录 Milvus collection；营养候选最终由 PostgreSQL 回源确认。 */
@Component
@ConditionalOnProperty(name = "foodmate.rag.nutrition-index.backend", havingValue = "milvus")
public final class MilvusNutritionFoodVectorIndex implements NutritionFoodVectorIndexPort {
    private static final String PRIMARY_FIELD = "embedding_id";
    private static final String VECTOR_FIELD = "vector";
    private static final int MAX_SEARCH_LIMIT = 50;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final List<String> OUTPUT_FIELDS =
            List.of(
                    "nutrition_food_id",
                    "standard_name",
                    "chinese_name",
                    "food_form",
                    "basis_unit",
                    "source_name",
                    "source_version",
                    "catalog_version",
                    "search_text");

    private final MilvusClientV2 client;
    private final String database;
    private final String collection;
    private final String knowledgeCollection;
    private final String embeddingFingerprint;
    private final int dimensions;
    private final AtomicBoolean prepared = new AtomicBoolean();

    public MilvusNutritionFoodVectorIndex(
            MilvusClientV2 client,
            @Value("${foodmate.rag.milvus.database:default}") String database,
            @Value(
                            "${foodmate.rag.nutrition-index.collection:${FOODMATE_RAG_NUTRITION_MILVUS_COLLECTION:foodmate_nutrition_foods}}")
                    String collection,
            @Value("${foodmate.rag.milvus.collection:foodmate_knowledge_chunks}")
                    String knowledgeCollection,
            EmbeddingRouteConfiguration embeddingRoute) {
        this.client = Objects.requireNonNull(client, "client");
        this.database = required(database, "database");
        this.collection = required(collection, "collection");
        this.knowledgeCollection = required(knowledgeCollection, "knowledgeCollection");
        String normalizedMode =
                required(embeddingRoute.mode(), "mode").toLowerCase(java.util.Locale.ROOT);
        String normalizedProvider =
                required(embeddingRoute.providerType(), "provider")
                        .toLowerCase(java.util.Locale.ROOT);
        String normalizedProfile = embeddingRoute.profile();
        String normalizedModel = required(embeddingRoute.modelName(), "model");
        if (!"local".equals(normalizedMode))
            throw new IllegalArgumentException("nutrition Milvus index requires local RAG mode");
        if (!List.of("deterministic", "openai-compatible").contains(normalizedProvider))
            throw new IllegalArgumentException("nutrition embedding provider is invalid");
        if (!collection.matches("[A-Za-z_][A-Za-z0-9_]{0,254}"))
            throw new IllegalArgumentException("nutrition collection name is invalid");
        if (collection.equals(knowledgeCollection))
            throw new IllegalArgumentException("nutrition and knowledge collections must differ");
        this.embeddingFingerprint =
                fingerprint(normalizedMode, normalizedProvider, normalizedProfile, normalizedModel);
        this.dimensions = embeddingRoute.dimensions();
    }

    @Override
    public void upsert(List<IndexedFood> foods) {
        if (foods == null || foods.isEmpty())
            throw new IllegalArgumentException("nutrition index batch is empty");
        foods.forEach(this::validateFood);
        prepare();
        try {
            List<JsonObject> rows = foods.stream().map(this::row).toList();
            client.upsert(
                    UpsertReq.builder()
                            .databaseName(database)
                            .collectionName(collection)
                            .data(rows)
                            .build());
        } catch (RuntimeException exception) {
            throw exception;
        } catch (java.lang.RuntimeException exception) {
            throw failure(
                    "RAG_NUTRITION_WRITE_FAILED", "nutrition vector upsert failed", exception);
        }
    }

    @Override
    public void flush() {
        prepare();
        try {
            client.flush(
                    io.milvus.v2.service.utility.request.FlushReq.builder()
                            .databaseName(database)
                            .collectionNames(List.of(collection))
                            .waitFlushedTimeoutMs(REQUEST_TIMEOUT.toMillis())
                            .build());
        } catch (RuntimeException exception) {
            throw exception;
        } catch (java.lang.RuntimeException exception) {
            throw failure(
                    "RAG_NUTRITION_INDEX_FLUSH_FAILED",
                    "nutrition vector index flush failed",
                    exception);
        }
    }

    @Override
    public List<Match> search(String normalizedQuery, List<Double> queryVector, int limit) {
        if (normalizedQuery == null || normalizedQuery.isBlank())
            throw new IllegalArgumentException("nutrition query is blank");
        if (queryVector == null || queryVector.size() != dimensions)
            throw failure(
                    "RAG_EMBEDDING_INVALID_RESPONSE", "nutrition query vector is invalid", null);
        if (limit <= 0 || limit > MAX_SEARCH_LIMIT)
            throw new IllegalArgumentException("nutrition search limit is invalid");
        prepare();
        try {
            String baseFilter = searchFilter();
            List<Match> exact = exactMatches(normalizedQuery, limit, baseFilter);
            SearchResp response =
                    client.search(
                            SearchReq.builder()
                                    .databaseName(database)
                                    .collectionName(collection)
                                    .annsField(VECTOR_FIELD)
                                    .metricType(IndexParam.MetricType.COSINE)
                                    .topK(limit)
                                    .filter(baseFilter)
                                    .outputFields(OUTPUT_FIELDS)
                                    .data(List.of(new FloatVec(toFloatArray(queryVector))))
                                    .build());
            List<SearchResp.SearchResult> hits =
                    response.getSearchResults() == null || response.getSearchResults().isEmpty()
                            ? List.of()
                            : response.getSearchResults().getFirst();
            LinkedHashMap<Long, Match> matches = new LinkedHashMap<>();
            exact.forEach(match -> matches.put(match.nutritionFoodId(), match));
            for (SearchResp.SearchResult hit : hits) {
                Map<String, Object> entity = hit.getEntity() == null ? Map.of() : hit.getEntity();
                long nutritionFoodId = longValue(entity.get("nutrition_food_id"));
                if (nutritionFoodId <= 0) continue;
                Float score = hit.getScore();
                matches.putIfAbsent(
                        nutritionFoodId,
                        new Match(nutritionFoodId, score == null ? 0 : score.doubleValue()));
                if (matches.size() >= limit) break;
            }
            return matches.values().stream().limit(limit).toList();
        } catch (RuntimeException exception) {
            throw exception;
        } catch (java.lang.RuntimeException exception) {
            throw failure(
                    "RAG_NUTRITION_SEARCH_FAILED", "nutrition vector search failed", exception);
        }
    }

    private List<Match> exactMatches(String query, int limit, String baseFilter) {
        String escaped = escape(query.trim());
        String exactFilter =
                baseFilter
                        + " and (chinese_name == \""
                        + escaped
                        + "\" or standard_name == \""
                        + escaped
                        + "\")";
        QueryResp response =
                client.query(
                        QueryReq.builder()
                                .databaseName(database)
                                .collectionName(collection)
                                .filter(exactFilter)
                                .outputFields(List.of("nutrition_food_id"))
                                .limit(limit)
                                .build());
        List<QueryResp.QueryResult> rows =
                response.getQueryResults() == null ? List.of() : response.getQueryResults();
        List<Match> matches = new ArrayList<>(rows.size());
        for (QueryResp.QueryResult row : rows) {
            Map<String, Object> entity = row.getEntity() == null ? Map.of() : row.getEntity();
            long nutritionFoodId = longValue(entity.get("nutrition_food_id"));
            if (nutritionFoodId > 0) matches.add(new Match(nutritionFoodId, 1.0));
        }
        return matches;
    }

    private void prepare() {
        if (prepared.get()) return;
        synchronized (prepared) {
            if (prepared.get()) return;
            try {
                if (!hasCollection()) createCollection();
                else {
                    verifySchema();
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
                        "RAG_MILVUS_UNAVAILABLE", "nutrition collection is unavailable", exception);
            }
        }
    }

    private void createCollection() {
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
    }

    private void verifySchema() {
        var description =
                client.describeCollection(
                        DescribeCollectionReq.builder()
                                .databaseName(database)
                                .collectionName(collection)
                                .build());
        var schema = description.getCollectionSchema();
        FieldSchema primary = schema == null ? null : schema.getField(PRIMARY_FIELD);
        FieldSchema vector = schema == null ? null : schema.getField(VECTOR_FIELD);
        if (primary == null
                || !DataType.VarChar.equals(primary.getDataType())
                || vector == null
                || !DataType.FloatVector.equals(vector.getDataType()))
            throw failure(
                    "RAG_NUTRITION_SCHEMA_INVALID", "nutrition collection schema is invalid", null);
        if (vector.getDimension() != null && vector.getDimension() != dimensions)
            throw failure(
                    "RAG_NUTRITION_DIMENSION_MISMATCH",
                    "nutrition collection dimension does not match embedding model",
                    null);
    }

    private void verifyIdentity() {
        QueryResp response =
                client.query(
                        QueryReq.builder()
                                .databaseName(database)
                                .collectionName(collection)
                                .filter("")
                                .outputFields(List.of(PRIMARY_FIELD, "embedding_fingerprint"))
                                .limit(1)
                                .build());
        List<QueryResp.QueryResult> rows =
                response.getQueryResults() == null ? List.of() : response.getQueryResults();
        if (rows.isEmpty()) return;
        Map<String, Object> entity = rows.getFirst().getEntity();
        String actual = entity == null ? "" : stringValue(entity.get("embedding_fingerprint"));
        if (!embeddingFingerprint.equals(actual))
            throw failure(
                    "RAG_NUTRITION_MODEL_MISMATCH",
                    "nutrition collection embedding identity does not match",
                    null);
    }

    private JsonObject row(IndexedFood food) {
        JsonObject row = new JsonObject();
        row.addProperty(PRIMARY_FIELD, food.embeddingId());
        row.add(VECTOR_FIELD, vector(food.vector()));
        row.addProperty("embedding_fingerprint", embeddingFingerprint);
        row.addProperty("source_type", "nutrition_catalog");
        row.addProperty("nutrition_food_id", Long.toString(food.nutritionFoodId()));
        row.addProperty("standard_name", food.standardName());
        row.addProperty("chinese_name", food.chineseName());
        row.addProperty("food_form", food.foodForm());
        row.addProperty("basis_unit", food.basisUnit());
        row.addProperty("source_name", food.sourceName());
        row.addProperty("source_version", food.sourceVersion());
        row.addProperty("catalog_version", food.catalogVersion());
        row.addProperty("canonical_key", food.canonicalKey());
        row.addProperty("search_text", food.searchText());
        row.addProperty("review_status", "approved");
        row.addProperty("is_deleted", false);
        row.addProperty("tenant_id", 0);
        row.addProperty("scope", "public_published");
        row.addProperty("visibility", "published");
        row.addProperty("indexed", true);
        row.addProperty("deleted", false);
        row.addProperty("current_version", true);
        return row;
    }

    private String searchFilter() {
        return "source_type == \"nutrition_catalog\" and tenant_id == 0 and scope == \"public_published\""
                + " and visibility == \"published\" and indexed == true and deleted == false"
                + " and is_deleted == false and review_status == \"approved\""
                + " and current_version == true and embedding_fingerprint == \""
                + escape(embeddingFingerprint)
                + "\"";
    }

    private boolean hasCollection() {
        return Boolean.TRUE.equals(
                client.hasCollection(
                        HasCollectionReq.builder()
                                .databaseName(database)
                                .collectionName(collection)
                                .build()));
    }

    private void validateFood(IndexedFood food) {
        if (food == null || food.vector().size() != dimensions)
            throw failure(
                    "RAG_EMBEDDING_INVALID_RESPONSE",
                    "nutrition vector dimension is invalid",
                    null);
    }

    private float[] toFloatArray(List<Double> values) {
        float[] result = new float[values.size()];
        for (int index = 0; index < values.size(); index++)
            result[index] = values.get(index).floatValue();
        return result;
    }

    private JsonArray vector(List<Double> values) {
        JsonArray result = new JsonArray();
        values.forEach(result::add);
        return result;
    }

    private String fingerprint(String mode, String provider, String profile, String model) {
        String identity = String.join("\u001f", mode, provider, profile, model);
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(identity.getBytes(StandardCharsets.UTF_8));
            return "rag_" + HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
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
