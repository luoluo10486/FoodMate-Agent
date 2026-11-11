package com.foodmate.application.food;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.foodmate.application.food.port.out.NutritionFoodCatalogRepository;
import com.foodmate.application.food.port.out.NutritionFoodCatalogRepository.CatalogFood;
import com.foodmate.application.food.port.out.NutritionFoodVectorIndexPort;
import com.foodmate.application.food.port.out.NutritionFoodVectorIndexPort.IndexedFood;
import com.foodmate.application.food.service.NutritionCatalogIndexService;
import com.foodmate.application.runtime.model.EmbeddingRouteConfiguration;
import com.foodmate.application.runtime.model.ModelBudgetGuard;
import com.foodmate.application.runtime.port.out.EmbeddingPort;
import com.foodmate.application.runtime.port.out.ModelGovernanceRepository.ModelGovernanceSnapshot;
import com.foodmate.application.runtime.port.out.ModelUsage;
import com.foodmate.application.runtime.service.ModelInvocationService;
import com.foodmate.shared.runtime.RuntimeException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 营养目录索引重建的分批、预算和幂等契约测试。 */
class NutritionCatalogIndexServiceTest {
    private static final String EMBEDDING_MODEL = "embedding-v1";

    @Test
    void rebuildsInBatchesWithStableIdsAndSanitizedSummary() {
        NutritionFoodCatalogRepository catalog = mock(NutritionFoodCatalogRepository.class);
        NutritionFoodVectorIndexPort index = mock(NutritionFoodVectorIndexPort.class);
        ModelInvocationService models = mock(ModelInvocationService.class);
        List<CatalogFood> foods = List.of(food(1L), food(2L), food(3L));
        List<List<IndexedFood>> writes = new ArrayList<>();
        when(catalog.findApprovedOfficialFoods()).thenReturn(foods);
        when(models.embed(
                        eq("nutrition_catalog_index"),
                        eq("embedding"),
                        any(EmbeddingPort.EmbeddingRequest.class),
                        any(ModelBudgetGuard.Totals.class)))
                .thenAnswer(
                        invocation -> {
                            EmbeddingPort.EmbeddingRequest request = invocation.getArgument(2);
                            List<List<Double>> vectors =
                                    request.texts().stream()
                                            .map(ignored -> List.of(0.25, 0.75))
                                            .toList();
                            return embeddingInvocation(
                                    vectors, request.texts().size(), new BigDecimal("0.02"));
                        });
        doAnswer(
                        invocation -> {
                            List<?> batch = invocation.getArgument(0);
                            @SuppressWarnings("unchecked")
                            List<IndexedFood> indexedFoods = (List<IndexedFood>) batch;
                            writes.add(indexedFoods);
                            return null;
                        })
                .when(index)
                .upsert(anyList());
        NutritionCatalogIndexService service =
                service(catalog, Optional.of(index), models, 1000, new BigDecimal("1.00"));

        NutritionCatalogIndexService.IndexResult first = service.rebuild();
        NutritionCatalogIndexService.IndexResult replay = service.rebuild();

        assertEquals(3, first.indexedCount());
        assertEquals(2, first.batchCount());
        assertEquals(3, first.inputTokens());
        assertEquals(new BigDecimal("0.04"), first.costCny());
        assertEquals(EMBEDDING_MODEL, first.model());
        assertEquals(first, replay);
        assertEquals(List.of(2, 1, 2, 1), writes.stream().map(List::size).toList());
        assertEquals(
                writes.get(0).stream().map(IndexedFood::embeddingId).toList(),
                writes.get(2).stream().map(IndexedFood::embeddingId).toList());
        assertTrue(writes.get(0).getFirst().embeddingId().matches("nutr_[0-9a-f]{32}"));
        assertTrue(writes.get(0).getFirst().searchText().contains("别名: rolled oats"));
        verify(index, times(2)).flush();
        verify(models, times(4))
                .embed(
                        eq("nutrition_catalog_index"),
                        eq("embedding"),
                        any(EmbeddingPort.EmbeddingRequest.class),
                        any(ModelBudgetGuard.Totals.class));
    }

    @Test
    void rejectsBatchThatExceedsIndexTokenLimitBeforeUpsert() {
        NutritionFoodCatalogRepository catalog = mock(NutritionFoodCatalogRepository.class);
        NutritionFoodVectorIndexPort index = mock(NutritionFoodVectorIndexPort.class);
        ModelInvocationService models = mock(ModelInvocationService.class);
        when(catalog.findApprovedOfficialFoods()).thenReturn(List.of(food(1L)));
        when(models.embed(
                        eq("nutrition_catalog_index"),
                        eq("embedding"),
                        any(EmbeddingPort.EmbeddingRequest.class),
                        any(ModelBudgetGuard.Totals.class)))
                .thenReturn(embeddingInvocation(List.of(List.of(0.25, 0.75)), 2, BigDecimal.ZERO));
        NutritionCatalogIndexService service =
                service(catalog, Optional.of(index), models, 1, BigDecimal.ONE);

        RuntimeException exception = assertThrows(RuntimeException.class, service::rebuild);

        assertEquals("RAG_NUTRITION_INDEX_TOKEN_LIMIT_EXCEEDED", exception.code());
        verify(index, never()).upsert(anyList());
    }

    @Test
    void rejectsGovernedEmbeddingRouteThatDoesNotMatchTheIndexProfile() {
        NutritionFoodCatalogRepository catalog = mock(NutritionFoodCatalogRepository.class);
        NutritionFoodVectorIndexPort index = mock(NutritionFoodVectorIndexPort.class);
        ModelInvocationService models = mock(ModelInvocationService.class);
        when(catalog.findApprovedOfficialFoods()).thenReturn(List.of(food(1L)));
        when(models.embed(
                        eq("nutrition_catalog_index"),
                        eq("embedding"),
                        any(EmbeddingPort.EmbeddingRequest.class),
                        any(ModelBudgetGuard.Totals.class)))
                .thenReturn(
                        embeddingInvocation(
                                "cloud_primary",
                                EMBEDDING_MODEL,
                                List.of(List.of(0.25, 0.75)),
                                2,
                                BigDecimal.ZERO));
        NutritionCatalogIndexService service =
                service(catalog, Optional.of(index), models, 1000, BigDecimal.ONE);

        RuntimeException exception = assertThrows(RuntimeException.class, service::rebuild);

        assertEquals("RAG_NUTRITION_ROUTE_MISMATCH", exception.code());
        verify(index, never()).upsert(anyList());
        verify(index, never()).flush();
    }

    @Test
    void returnsEmptySummaryWithoutCallingModelsForEmptyCatalog() {
        NutritionFoodCatalogRepository catalog = mock(NutritionFoodCatalogRepository.class);
        NutritionFoodVectorIndexPort index = mock(NutritionFoodVectorIndexPort.class);
        ModelInvocationService models = mock(ModelInvocationService.class);
        when(catalog.findApprovedOfficialFoods()).thenReturn(List.of());
        NutritionCatalogIndexService service =
                service(catalog, Optional.of(index), models, 100, BigDecimal.ONE);

        NutritionCatalogIndexService.IndexResult result = service.rebuild();

        assertEquals(0, result.indexedCount());
        assertEquals(0, result.batchCount());
        assertEquals(0, result.inputTokens());
        assertEquals(BigDecimal.ZERO, result.costCny());
        verify(models, never()).embed(any(), any(), any(), any());
        verify(index, never()).upsert(anyList());
        verify(index, never()).flush();
    }

    @Test
    void failsClearlyWhenVectorBackendIsDisabled() {
        NutritionCatalogIndexService service =
                service(
                        mock(NutritionFoodCatalogRepository.class),
                        Optional.empty(),
                        mock(ModelInvocationService.class),
                        100,
                        BigDecimal.ONE);

        RuntimeException exception = assertThrows(RuntimeException.class, service::rebuild);

        assertEquals("RAG_NUTRITION_INDEX_DISABLED", exception.code());
    }

    private NutritionCatalogIndexService service(
            NutritionFoodCatalogRepository catalog,
            Optional<NutritionFoodVectorIndexPort> index,
            ModelInvocationService models,
            long maxTokens,
            BigDecimal maxCost) {
        return new NutritionCatalogIndexService(
                catalog,
                index,
                models,
                new EmbeddingRouteConfiguration(
                        "local",
                        "deterministic",
                        "deterministic",
                        "cloud_primary",
                        "",
                        EMBEDDING_MODEL,
                        2),
                2,
                maxTokens,
                maxCost);
    }

    private ModelInvocationService.EmbeddingInvocation embeddingInvocation(
            List<List<Double>> vectors, int inputTokens, BigDecimal cost) {
        return embeddingInvocation("deterministic", EMBEDDING_MODEL, vectors, inputTokens, cost);
    }

    private ModelInvocationService.EmbeddingInvocation embeddingInvocation(
            String providerCode,
            String modelName,
            List<List<Double>> vectors,
            int inputTokens,
            BigDecimal cost) {
        ModelGovernanceSnapshot policy =
                new ModelGovernanceSnapshot(
                        "nutrition_catalog_index",
                        "embedding",
                        "route-v1",
                        providerCode,
                        modelName,
                        null,
                        null,
                        "price-v1",
                        BigDecimal.ZERO,
                        BigDecimal.ZERO,
                        "budget-v1",
                        1000,
                        BigDecimal.ONE,
                        100,
                        0,
                        1000,
                        Instant.EPOCH);
        return new ModelInvocationService.EmbeddingInvocation(
                policy,
                new EmbeddingPort.EmbeddingResponse(
                        vectors, new ModelUsage(inputTokens, 0, 0), "provider-request"),
                cost,
                ModelBudgetGuard.Totals.empty(),
                List.of());
    }

    private CatalogFood food(long id) {
        return new CatalogFood(
                id,
                "Oats",
                "燕麦",
                "rolled oats",
                "dry",
                "g",
                new BigDecimal("380.0000"),
                new BigDecimal("13.1500"),
                new BigDecimal("6.5200"),
                new BigDecimal("67.7000"),
                "USDA FoodData Central",
                "USDA-v1",
                "catalog-v1",
                "oats-dry");
    }
}
