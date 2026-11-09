package com.foodmate.api.response.runtime;

/** Java Runtime 健康检查响应。 */
public record JavaRuntimeHealthResponse(String status, String runtime, String phase) {}
