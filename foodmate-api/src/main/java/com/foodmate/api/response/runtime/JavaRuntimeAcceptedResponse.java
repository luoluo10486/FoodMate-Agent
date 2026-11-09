package com.foodmate.api.response.runtime;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.foodmate.application.runtime.service.JavaRuntimeCommandService;

/** Java Runtime 内部命令接收响应。 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record JavaRuntimeAcceptedResponse(
        String runId, String dispatchId, int attempt, String status) {
    public static JavaRuntimeAcceptedResponse from(JavaRuntimeCommandService.Result result) {
        return new JavaRuntimeAcceptedResponse(
                result.runId(), result.dispatchId(), result.attempt(), result.status());
    }
}
