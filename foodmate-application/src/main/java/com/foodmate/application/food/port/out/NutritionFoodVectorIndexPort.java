package com.foodmate.application.food.port.out;

import java.util.List;

/** 营养目录语义索引端口；具体 collection 和向量存储由 infrastructure 管理。 */
public interface NutritionFoodVectorIndexPort {
    /** 幂等写入一批当前 PostgreSQL 目录记录及其向量。 */
    void upsert(List<IndexedFood> foods);

    /** 全部目录批次写入后刷新索引，使新增向量可查询。 */
    void flush();

    /** 按精确名称和向量相似度返回有界候选 ID。 */
    List<Match> search(String normalizedQuery, List<Double> queryVector, int limit);

    /** 供索引适配器写入独立 nutrition collection 的字段。 */
    record IndexedFood(
            String embeddingId,
            long nutritionFoodId,
            String standardName,
            String chineseName,
            String foodForm,
            String basisUnit,
            String sourceName,
            String sourceVersion,
            String catalogVersion,
            String canonicalKey,
            String searchText,
            List<Double> vector) {
        public IndexedFood {
            if (embeddingId == null
                    || embeddingId.isBlank()
                    || nutritionFoodId <= 0
                    || searchText == null
                    || searchText.isBlank()
                    || vector == null
                    || vector.isEmpty()
                    || vector.stream().anyMatch(value -> value == null || !Double.isFinite(value)))
                throw new IllegalArgumentException("nutrition index record is invalid");
            vector = List.copyOf(vector);
        }
    }

    /** Milvus 返回的候选标识及相似度；调用方仍需 PostgreSQL 权威回源。 */
    record Match(long nutritionFoodId, double score) {
        public Match {
            if (nutritionFoodId <= 0 || !Double.isFinite(score))
                throw new IllegalArgumentException("nutrition index match is invalid");
        }
    }
}
