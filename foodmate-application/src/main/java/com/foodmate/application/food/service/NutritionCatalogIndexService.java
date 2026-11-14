package com.foodmate.application.food.service;

import com.foodmate.application.food.port.out.NutritionFoodCatalogRepository;
import com.foodmate.application.food.port.out.NutritionFoodCatalogRepository.CatalogFood;
import com.foodmate.application.food.port.out.NutritionFoodVectorIndexPort;
import com.foodmate.application.food.port.out.NutritionFoodVectorIndexPort.IndexedFood;
import com.foodmate.application.runtime.model.EmbeddingRouteConfiguration;
import com.foodmate.application.runtime.model.ModelBudgetGuard;
import com.foodmate.application.runtime.port.out.EmbeddingPort;
import com.foodmate.application.runtime.service.ModelInvocationService;
import com.foodmate.shared.runtime.RuntimeException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** 读取 PostgreSQL 权威目录并以受治理 Embedding 重建独立营养向量索引。 */
@Service
@Profile({"local", "prod"})
public final class NutritionCatalogIndexService {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_BATCH_SIZE = 128;

    private final NutritionFoodCatalogRepository catalog;
    private final Optional<NutritionFoodVectorIndexPort> index;
    private final ModelInvocationService models;
    private final EmbeddingRouteConfiguration embeddingRoute;
    private final int batchSize;
    private final long maxTotalTokens;
    private final BigDecimal maxTotalCostCny;

    public NutritionCatalogIndexService(
            NutritionFoodCatalogRepository catalog,
            Optional<NutritionFoodVectorIndexPort> index,
            ModelInvocationService models,
            EmbeddingRouteConfiguration embeddingRoute,
            @Value("${foodmate.rag.embedding-batch-size:32}") int batchSize,
            @Value("${foodmate.rag.nutrition-index.max-total-tokens:200000}") long maxTotalTokens,
            @Value("${foodmate.rag.nutrition-index.max-total-cost-cny:1.00}")
                    BigDecimal maxTotalCostCny) {
        this.catalog = catalog;
        this.index = index == null ? Optional.empty() : index;
        this.models = models;
        this.embeddingRoute = Objects.requireNonNull(embeddingRoute, "embeddingRoute");
        if (batchSize <= 0
                || batchSize > MAX_BATCH_SIZE
                || maxTotalTokens <= 0
                || maxTotalCostCny == null
                || maxTotalCostCny.signum() < 0)
            throw new IllegalArgumentException("nutrition indexing limits are invalid");
        this.batchSize = batchSize;
        this.maxTotalTokens = maxTotalTokens;
        this.maxTotalCostCny = maxTotalCostCny;
    }

    /** 对当前 approved/official 目录执行可重放的批量 upsert。 */
    public IndexResult rebuild() {
        NutritionFoodVectorIndexPort vectorIndex =
                index.orElseThrow(
                        () ->
                                failure(
                                        "RAG_NUTRITION_INDEX_DISABLED",
                                        "nutrition Milvus index backend is not enabled"));
        List<CatalogFood> foods = catalog.findApprovedOfficialFoods();
        if (foods.isEmpty())
            return new IndexResult(0, 0, 0, BigDecimal.ZERO, embeddingRoute.modelName());

        int batches = 0;
        long totalTokens = 0;
        BigDecimal totalCost = BigDecimal.ZERO;
        for (int offset = 0; offset < foods.size(); offset += batchSize) {
            List<CatalogFood> batch =
                    foods.subList(offset, Math.min(foods.size(), offset + batchSize));
            EmbeddingPort.EmbeddingRequest request =
                    new EmbeddingPort.EmbeddingRequest(
                            "nutrition_catalog_index",
                            "route",
                            embeddingRoute.modelName(),
                            batch.stream().map(NutritionCatalogIndexService::searchText).toList(),
                            embeddingRoute.dimensions(),
                            Instant.now().plus(REQUEST_TIMEOUT),
                            REQUEST_TIMEOUT,
                            "nutrition-catalog-index");
            ModelInvocationService.EmbeddingInvocation invocation =
                    models.embed(
                            "nutrition_catalog_index",
                            "embedding",
                            request,
                            ModelBudgetGuard.Totals.empty());
            validateModel(invocation);
            List<List<Double>> vectors = invocation.response().vectors();
            if (vectors.size() != batch.size()
                    || vectors.stream()
                            .anyMatch(vector -> vector.size() != embeddingRoute.dimensions()))
                throw failure(
                        "RAG_EMBEDDING_INVALID_RESPONSE",
                        "nutrition embedding dimensions are invalid");
            totalTokens += invocation.response().usage().inputTokens();
            totalCost = totalCost.add(invocation.costCny());
            if (totalTokens > maxTotalTokens)
                throw failure(
                        "RAG_NUTRITION_INDEX_TOKEN_LIMIT_EXCEEDED",
                        "nutrition index token limit exceeded");
            if (totalCost.compareTo(maxTotalCostCny) > 0)
                throw failure(
                        "RAG_NUTRITION_INDEX_COST_LIMIT_EXCEEDED",
                        "nutrition index cost limit exceeded");

            List<IndexedFood> entries = new ArrayList<>(batch.size());
            for (int itemIndex = 0; itemIndex < batch.size(); itemIndex++)
                entries.add(indexedFood(batch.get(itemIndex), vectors.get(itemIndex)));
            vectorIndex.upsert(List.copyOf(entries));
            batches++;
        }
        vectorIndex.flush();
        return new IndexResult(
                foods.size(), batches, totalTokens, totalCost, embeddingRoute.modelName());
    }

    private void validateModel(ModelInvocationService.EmbeddingInvocation invocation) {
        if (invocation.policy() == null
                || !embeddingRoute.providerCode().equals(invocation.policy().providerCode())
                || !embeddingRoute.modelName().equals(invocation.policy().modelName()))
            throw failure(
                    "RAG_NUTRITION_ROUTE_MISMATCH",
                    "governed embedding route does not match the nutrition index profile");
    }

    private IndexedFood indexedFood(CatalogFood food, List<Double> vector) {
        return new IndexedFood(
                embeddingId(food),
                food.nutritionFoodId(),
                defaultValue(food.standardName(), ""),
                defaultValue(food.chineseName(), ""),
                defaultValue(food.foodForm(), ""),
                defaultValue(food.basisUnit(), "g"),
                defaultValue(food.sourceName(), ""),
                defaultValue(food.sourceVersion(), ""),
                defaultValue(food.catalogVersion(), ""),
                defaultValue(food.canonicalKey(), ""),
                searchText(food),
                vector);
    }

    private String embeddingId(CatalogFood food) {
        String identity = food.catalogVersion() + ":" + food.nutritionFoodId();
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(identity.getBytes(StandardCharsets.UTF_8));
            return "nutr_" + HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static String searchText(CatalogFood food) {
        String unit = defaultValue(food.basisUnit(), "g");
        return "标准名称: "
                + defaultValue(food.standardName(), "")
                + "\n中文名称: "
                + defaultValue(food.chineseName(), "")
                + "\n别名: "
                + defaultValue(food.aliasesText(), "")
                + "\n食物形态: "
                + defaultValue(food.foodForm(), "")
                + "\n基准单位: "
                + unit
                + "\n每100"
                + unit
                + "热量: "
                + decimal(food.caloriesKcalPer100())
                + " 千卡\n蛋白质: "
                + decimal(food.proteinGPer100())
                + " 克\n脂肪: "
                + decimal(food.fatGPer100())
                + " 克\n碳水化合物: "
                + decimal(food.carbsGPer100())
                + " 克";
    }

    private static String decimal(BigDecimal value) {
        return value == null ? "0" : value.toPlainString();
    }

    private static String defaultValue(String value, String fallback) {
        return value == null ? fallback : value;
    }

    private RuntimeException failure(String code, String message) {
        return new RuntimeException(code, message);
    }

    /** 本次重建的安全摘要，不包含目录正文或向量。 */
    public record IndexResult(
            int indexedCount, int batchCount, long inputTokens, BigDecimal costCny, String model) {}
}
