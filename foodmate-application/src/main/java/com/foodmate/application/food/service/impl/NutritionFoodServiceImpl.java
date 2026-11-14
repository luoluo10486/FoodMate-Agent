package com.foodmate.application.food.service.impl;

import com.foodmate.application.food.port.out.FoodLogRepository;
import com.foodmate.application.food.port.out.FoodLogRepository.NutritionFoodCandidate;
import com.foodmate.application.food.port.out.NutritionFoodCatalogRepository;
import com.foodmate.application.food.port.out.NutritionFoodVectorIndexPort;
import com.foodmate.application.food.service.NutritionFoodService;
import com.foodmate.application.food.service.NutritionNameNormalizer;
import com.foodmate.application.runtime.model.EmbeddingRouteConfiguration;
import com.foodmate.application.runtime.model.ModelBudgetGuard;
import com.foodmate.application.runtime.port.out.EmbeddingPort;
import com.foodmate.application.runtime.service.ModelInvocationService;
import com.foodmate.shared.error.BusinessException;
import com.foodmate.shared.error.ErrorCode;
import com.foodmate.shared.runtime.RuntimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** 营养目录候选应用服务；只返回已审核、未删除的公共目录数据。 */
@Service
@Profile({"local", "prod"})
public class NutritionFoodServiceImpl implements NutritionFoodService {
    private static final int DEFAULT_LIMIT = 8;
    private static final int MAX_LIMIT = 12;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Logger LOGGER = LoggerFactory.getLogger(NutritionFoodServiceImpl.class);

    private final FoodLogRepository store;
    private final NutritionFoodCatalogRepository catalog;
    private final Optional<NutritionFoodVectorIndexPort> vectorIndex;
    private final ModelInvocationService models;
    private final EmbeddingRouteConfiguration embeddingRoute;

    public NutritionFoodServiceImpl(
            FoodLogRepository store,
            NutritionFoodCatalogRepository catalog,
            Optional<NutritionFoodVectorIndexPort> vectorIndex,
            ModelInvocationService models,
            EmbeddingRouteConfiguration embeddingRoute) {
        this.store = store;
        this.catalog = catalog;
        this.vectorIndex = vectorIndex == null ? Optional.empty() : vectorIndex;
        this.models = models;
        this.embeddingRoute = embeddingRoute;
    }

    @Override
    public List<NutritionFoodCandidate> search(String query, Integer limit) {
        String normalized = NutritionNameNormalizer.normalize(query);
        if (normalized.isBlank() || normalized.length() > 80) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "食材查询不能为空且不能超过 80 个字符");
        }
        int boundedLimit = limit == null ? DEFAULT_LIMIT : limit;
        if (boundedLimit < 1 || boundedLimit > MAX_LIMIT) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "食材候选数量必须在 1 到 12 之间");
        }
        List<NutritionFoodCandidate> exactCandidates =
                store.findNutritionFoodCandidates(normalized, boundedLimit);
        if (vectorIndex.isEmpty() || exactCandidates.size() >= boundedLimit) return exactCandidates;
        try {
            List<Double> queryVector = embed(query, normalized);
            List<NutritionFoodVectorIndexPort.Match> matches =
                    vectorIndex.orElseThrow().search(normalized, queryVector, boundedLimit);
            List<Long> ids =
                    matches.stream()
                            .map(NutritionFoodVectorIndexPort.Match::nutritionFoodId)
                            .distinct()
                            .toList();
            if (ids.isEmpty()) return exactCandidates;
            LinkedHashMap<Long, NutritionFoodCandidate> merged = new LinkedHashMap<>();
            exactCandidates.forEach(
                    candidate -> merged.put(candidate.nutritionFoodId(), candidate));
            catalog.findApprovedOfficialCandidatesByIds(ids).stream()
                    .forEach(
                            candidate ->
                                    merged.putIfAbsent(candidate.nutritionFoodId(), candidate));
            return merged.values().stream().limit(boundedLimit).toList();
        } catch (java.lang.RuntimeException exception) {
            LOGGER.warn(
                    "Nutrition semantic search failed; returning PostgreSQL candidates ({})",
                    exception.getClass().getSimpleName());
            return exactCandidates;
        }
    }

    private List<Double> embed(String query, String normalized) {
        EmbeddingPort.EmbeddingRequest request =
                new EmbeddingPort.EmbeddingRequest(
                        "nutrition_food_search",
                        "route",
                        embeddingRoute.modelName(),
                        List.of(query == null || query.isBlank() ? normalized : query.trim()),
                        embeddingRoute.dimensions(),
                        Instant.now().plus(REQUEST_TIMEOUT),
                        REQUEST_TIMEOUT,
                        "nutrition-food-search");
        ModelInvocationService.EmbeddingInvocation invocation =
                models.embed(
                        "nutrition_food_search",
                        "embedding",
                        request,
                        ModelBudgetGuard.Totals.empty());
        if (invocation.policy() == null
                || !embeddingRoute.providerCode().equals(invocation.policy().providerCode())
                || !embeddingRoute.modelName().equals(invocation.policy().modelName()))
            throw new RuntimeException(
                    "RAG_NUTRITION_ROUTE_MISMATCH",
                    "governed embedding route does not match the nutrition index profile");
        List<List<Double>> vectors = invocation.response().vectors();
        if (vectors.size() != 1 || vectors.getFirst().size() != embeddingRoute.dimensions())
            throw new RuntimeException(
                    "RAG_EMBEDDING_INVALID_RESPONSE", "nutrition embedding dimensions are invalid");
        return vectors.getFirst();
    }
}
