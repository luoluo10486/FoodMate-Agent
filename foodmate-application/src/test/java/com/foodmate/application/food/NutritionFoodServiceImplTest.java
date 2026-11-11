package com.foodmate.application.food;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.foodmate.application.food.port.out.FoodLogRepository;
import com.foodmate.application.food.port.out.NutritionFoodCatalogRepository;
import com.foodmate.application.food.port.out.NutritionFoodVectorIndexPort;
import com.foodmate.application.food.service.NutritionFoodService;
import com.foodmate.application.food.service.impl.NutritionFoodServiceImpl;
import com.foodmate.application.runtime.model.EmbeddingRouteConfiguration;
import com.foodmate.application.runtime.model.ModelBudgetGuard;
import com.foodmate.application.runtime.port.out.EmbeddingPort;
import com.foodmate.application.runtime.port.out.ModelGovernanceRepository.ModelGovernanceSnapshot;
import com.foodmate.application.runtime.port.out.ModelProviderException;
import com.foodmate.application.runtime.port.out.ModelUsage;
import com.foodmate.application.runtime.service.ModelInvocationService;
import com.foodmate.shared.error.BusinessException;
import com.foodmate.shared.error.ErrorCode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 营养目录候选查询的输入边界、语义补充和降级契约测试。 */
class NutritionFoodServiceImplTest {
    private static final String EMBEDDING_MODEL = "embedding-v1";

    @Test
    void normalizesCookingPrefixBeforeSearchingApprovedCandidates() {
        FoodLogRepository repository = mock(FoodLogRepository.class);
        NutritionFoodCatalogRepository catalog = mock(NutritionFoodCatalogRepository.class);
        ModelInvocationService models = mock(ModelInvocationService.class);
        FoodLogRepository.NutritionFoodCandidate candidate = candidate(171477L, 0);
        when(repository.findNutritionFoodCandidates("鸡胸肉", 8)).thenReturn(List.of(candidate));
        NutritionFoodService service = service(repository, catalog, null, models);

        List<FoodLogRepository.NutritionFoodCandidate> result = service.search("煮 鸡胸肉", 8);

        assertEquals(List.of(candidate), result);
        verify(repository).findNutritionFoodCandidates("鸡胸肉", 8);
        verify(models, never()).embed(any(), any(), any(), any());
    }

    @Test
    void removesCompoundCookingPrefixBeforeSearching() {
        FoodLogRepository repository = mock(FoodLogRepository.class);
        NutritionFoodCatalogRepository catalog = mock(NutritionFoodCatalogRepository.class);
        ModelInvocationService models = mock(ModelInvocationService.class);
        when(repository.findNutritionFoodCandidates("鸡胸肉", 8)).thenReturn(List.of());
        NutritionFoodService service = service(repository, catalog, null, models);

        service.search("煮熟 鸡胸肉", 8);

        verify(repository).findNutritionFoodCandidates("鸡胸肉", 8);
    }

    @Test
    void mergesPostgresVerifiedSemanticCandidatesAfterExactCandidates() {
        FoodLogRepository repository = mock(FoodLogRepository.class);
        NutritionFoodCatalogRepository catalog = mock(NutritionFoodCatalogRepository.class);
        NutritionFoodVectorIndexPort index = mock(NutritionFoodVectorIndexPort.class);
        ModelInvocationService models = mock(ModelInvocationService.class);
        FoodLogRepository.NutritionFoodCandidate exact = candidate(1L, 0);
        FoodLogRepository.NutritionFoodCandidate semanticFirst = candidate(2L, 4);
        FoodLogRepository.NutritionFoodCandidate semanticSecond = candidate(3L, 4);
        when(repository.findNutritionFoodCandidates("燕麦", 3)).thenReturn(List.of(exact));
        when(index.search("燕麦", List.of(0.1, 0.2), 3))
                .thenReturn(
                        List.of(
                                new NutritionFoodVectorIndexPort.Match(2L, 0.94),
                                new NutritionFoodVectorIndexPort.Match(1L, 0.91),
                                new NutritionFoodVectorIndexPort.Match(3L, 0.87)));
        when(catalog.findApprovedOfficialCandidatesByIds(List.of(2L, 1L, 3L)))
                .thenReturn(List.of(semanticFirst, semanticSecond));
        when(models.embed(
                        eq("nutrition_food_search"),
                        eq("embedding"),
                        any(EmbeddingPort.EmbeddingRequest.class),
                        any(ModelBudgetGuard.Totals.class)))
                .thenReturn(embeddingInvocation(List.of(List.of(0.1, 0.2))));
        NutritionFoodService service = service(repository, catalog, index, models);

        List<FoodLogRepository.NutritionFoodCandidate> result = service.search("燕麦", 3);

        assertEquals(List.of(exact, semanticFirst, semanticSecond), result);
        verify(catalog).findApprovedOfficialCandidatesByIds(List.of(2L, 1L, 3L));
        verify(index).search("燕麦", List.of(0.1, 0.2), 3);
    }

    @Test
    void fallsBackToExactCandidatesWhenEmbeddingProviderFails() {
        FoodLogRepository repository = mock(FoodLogRepository.class);
        NutritionFoodCatalogRepository catalog = mock(NutritionFoodCatalogRepository.class);
        NutritionFoodVectorIndexPort index = mock(NutritionFoodVectorIndexPort.class);
        ModelInvocationService models = mock(ModelInvocationService.class);
        FoodLogRepository.NutritionFoodCandidate exact = candidate(1L, 0);
        when(repository.findNutritionFoodCandidates("燕麦", 8)).thenReturn(List.of(exact));
        when(models.embed(
                        eq("nutrition_food_search"),
                        eq("embedding"),
                        any(EmbeddingPort.EmbeddingRequest.class),
                        any(ModelBudgetGuard.Totals.class)))
                .thenThrow(
                        new ModelProviderException(
                                "MODEL_PROVIDER_UNAVAILABLE", "provider unavailable", true));
        NutritionFoodService service = service(repository, catalog, index, models);

        assertEquals(List.of(exact), service.search("燕麦", 8));

        verify(index, never()).search(any(), any(), anyInt());
        verify(catalog, never()).findApprovedOfficialCandidatesByIds(any());
    }

    @Test
    void fallsBackToExactCandidatesWhenVectorSearchFailsUnexpectedly() {
        FoodLogRepository repository = mock(FoodLogRepository.class);
        NutritionFoodCatalogRepository catalog = mock(NutritionFoodCatalogRepository.class);
        NutritionFoodVectorIndexPort index = mock(NutritionFoodVectorIndexPort.class);
        ModelInvocationService models = mock(ModelInvocationService.class);
        FoodLogRepository.NutritionFoodCandidate exact = candidate(1L, 0);
        when(repository.findNutritionFoodCandidates("燕麦", 8)).thenReturn(List.of(exact));
        when(models.embed(
                        eq("nutrition_food_search"),
                        eq("embedding"),
                        any(EmbeddingPort.EmbeddingRequest.class),
                        any(ModelBudgetGuard.Totals.class)))
                .thenReturn(embeddingInvocation(List.of(List.of(0.1, 0.2))));
        when(index.search("燕麦", List.of(0.1, 0.2), 8))
                .thenThrow(new IllegalStateException("temporary index failure"));
        NutritionFoodService service = service(repository, catalog, index, models);

        assertEquals(List.of(exact), service.search("燕麦", 8));

        verify(catalog, never()).findApprovedOfficialCandidatesByIds(any());
    }

    @Test
    void rejectsBlankOrOutOfRangeSearch() {
        NutritionFoodService service =
                service(
                        mock(FoodLogRepository.class),
                        mock(NutritionFoodCatalogRepository.class),
                        null,
                        mock(ModelInvocationService.class));

        BusinessException blank =
                assertThrows(BusinessException.class, () -> service.search(" ", 8));
        BusinessException limit =
                assertThrows(BusinessException.class, () -> service.search("燕麦", 13));

        assertEquals(ErrorCode.INVALID_ARGUMENT, blank.errorCode());
        assertEquals(ErrorCode.INVALID_ARGUMENT, limit.errorCode());
    }

    private NutritionFoodService service(
            FoodLogRepository repository,
            NutritionFoodCatalogRepository catalog,
            NutritionFoodVectorIndexPort index,
            ModelInvocationService models) {
        return new NutritionFoodServiceImpl(
                repository,
                catalog,
                Optional.ofNullable(index),
                models,
                new EmbeddingRouteConfiguration(
                        "local",
                        "deterministic",
                        "deterministic",
                        "cloud_primary",
                        "",
                        EMBEDDING_MODEL,
                        2));
    }

    private ModelInvocationService.EmbeddingInvocation embeddingInvocation(
            List<List<Double>> vectors) {
        ModelGovernanceSnapshot policy =
                new ModelGovernanceSnapshot(
                        "nutrition_food_search",
                        "embedding",
                        "route-v1",
                        "deterministic",
                        EMBEDDING_MODEL,
                        null,
                        null,
                        "price-v1",
                        BigDecimal.ZERO,
                        BigDecimal.ZERO,
                        "budget-v1",
                        100,
                        BigDecimal.ONE,
                        10,
                        0,
                        1000,
                        Instant.EPOCH);
        return new ModelInvocationService.EmbeddingInvocation(
                policy,
                new EmbeddingPort.EmbeddingResponse(
                        vectors, new ModelUsage(vectors.size(), 0, 0), "provider-request"),
                BigDecimal.ZERO,
                ModelBudgetGuard.Totals.empty(),
                List.of());
    }

    private FoodLogRepository.NutritionFoodCandidate candidate(long id, int rank) {
        return new FoodLogRepository.NutritionFoodCandidate(
                id,
                "Chicken, cooked, roasted",
                "鸡胸肉",
                "meat",
                "cooked",
                "g",
                new BigDecimal("165.0000"),
                new BigDecimal("31.0200"),
                new BigDecimal("3.5700"),
                BigDecimal.ZERO,
                "USDA FoodData Central",
                "USDA-v1",
                rank);
    }
}
