package com.foodmate.application.food.port.out;

import com.foodmate.application.food.port.out.FoodLogRepository.NutritionFoodCandidate;
import java.math.BigDecimal;
import java.util.List;

/** 营养目录只读端口；索引数据与权威候选均来自 PostgreSQL。 */
public interface NutritionFoodCatalogRepository {
    /** 返回当前已审核的官方目录记录，用于幂等重建语义索引。 */
    List<CatalogFood> findApprovedOfficialFoods();

    /** 按输入 ID 顺序回查仍有效的官方候选；向量 metadata 不作为业务事实。 */
    List<NutritionFoodCandidate> findApprovedOfficialCandidatesByIds(List<Long> nutritionFoodIds);

    /** 用于生成向量搜索文本的 PostgreSQL 目录快照。 */
    record CatalogFood(
            long nutritionFoodId,
            String standardName,
            String chineseName,
            String aliasesText,
            String foodForm,
            String basisUnit,
            BigDecimal caloriesKcalPer100,
            BigDecimal proteinGPer100,
            BigDecimal fatGPer100,
            BigDecimal carbsGPer100,
            String sourceName,
            String sourceVersion,
            String catalogVersion,
            String canonicalKey) {}
}
