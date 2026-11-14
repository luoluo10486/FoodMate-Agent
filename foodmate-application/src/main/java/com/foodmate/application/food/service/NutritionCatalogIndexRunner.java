package com.foodmate.application.food.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 仅在显式命令参数下运行的一次性营养目录索引入口。 */
@Component
@Profile({"local", "prod"})
public final class NutritionCatalogIndexRunner implements ApplicationRunner {
    private static final Logger LOGGER = LoggerFactory.getLogger(NutritionCatalogIndexRunner.class);
    private final NutritionCatalogIndexService indexService;

    public NutritionCatalogIndexRunner(NutritionCatalogIndexService indexService) {
        this.indexService = indexService;
    }

    @Override
    public void run(ApplicationArguments arguments) {
        if (!arguments.containsOption("nutrition-index-rebuild")) return;
        NutritionCatalogIndexService.IndexResult result = indexService.rebuild();
        LOGGER.info(
                "Nutrition index rebuilt: indexed={}, batches={}, input_tokens={}, cost_cny={}, model={}",
                result.indexedCount(),
                result.batchCount(),
                result.inputTokens(),
                result.costCny(),
                result.model());
    }
}
