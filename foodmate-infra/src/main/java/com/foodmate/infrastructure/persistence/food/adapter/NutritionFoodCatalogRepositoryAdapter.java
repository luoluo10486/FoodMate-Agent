package com.foodmate.infrastructure.persistence.food.adapter;

import com.foodmate.application.food.port.out.FoodLogRepository.NutritionFoodCandidate;
import com.foodmate.application.food.port.out.NutritionFoodCatalogRepository;
import com.foodmate.application.food.port.out.NutritionFoodCatalogRepository.CatalogFood;
import com.foodmate.infrastructure.persistence.food.FoodLogMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;

/** 营养目录索引和向量候选的 PostgreSQL 权威回源适配器。 */
@Repository
@Profile({"local", "prod"})
public class NutritionFoodCatalogRepositoryAdapter implements NutritionFoodCatalogRepository {
    private final FoodLogMapper mapper;

    public NutritionFoodCatalogRepositoryAdapter(FoodLogMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public List<CatalogFood> findApprovedOfficialFoods() {
        return mapper.findApprovedOfficialNutritionFoods();
    }

    @Override
    public List<NutritionFoodCandidate> findApprovedOfficialCandidatesByIds(
            List<Long> nutritionFoodIds) {
        if (nutritionFoodIds == null || nutritionFoodIds.isEmpty()) return List.of();
        List<NutritionFoodCandidate> rows =
                mapper.findApprovedOfficialNutritionFoodCandidatesByIds(nutritionFoodIds);
        Map<Long, NutritionFoodCandidate> byId = new HashMap<>();
        rows.forEach(candidate -> byId.put(candidate.nutritionFoodId(), candidate));
        List<NutritionFoodCandidate> ordered = new ArrayList<>(nutritionFoodIds.size());
        for (Long nutritionFoodId : nutritionFoodIds) {
            NutritionFoodCandidate candidate = byId.get(nutritionFoodId);
            if (candidate != null) ordered.add(candidate);
        }
        return List.copyOf(ordered);
    }
}
