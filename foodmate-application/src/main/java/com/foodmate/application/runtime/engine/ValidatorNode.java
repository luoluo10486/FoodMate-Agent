package com.foodmate.application.runtime.engine;

import com.foodmate.shared.runtime.V1ToolResult;

/** 校验工具结果的最小协议事实，业务权限仍由 Tool Gateway 负责。 */
public final class ValidatorNode implements RuntimeNode<V1ToolResult> {
    @Override
    public NodeResult<V1ToolResult> execute(RuntimeExecutionContext context) {
        V1ToolResult result =
                context.results().values().stream().reduce((first, second) -> second).orElse(null);
        if (result == null) throw new IllegalArgumentException("tool result is required");
        if (result.status() == null || result.status().isBlank())
            throw new IllegalArgumentException("tool result status is required");
        return new NodeResult<>("composer", result, false);
    }
}
