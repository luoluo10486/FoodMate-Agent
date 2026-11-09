package com.foodmate.application.runtime.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;

/** 固定评估门：没有真实模型时只依据工具结果状态决定正常或降级交付。 */
public final class EvalNode implements RuntimeNode<ObjectNode> {
    @Override
    public NodeResult<ObjectNode> execute(RuntimeExecutionContext context) {
        ObjectNode value = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        boolean success =
                context.results().values().stream()
                        .allMatch(result -> "succeeded".equals(result.status()));
        value.put("eval_result", success ? "pass" : "degrade");
        value.put("eval_reason", success ? "TOOL_RESULT_VALID" : "TOOL_RESULT_FAILED");
        return new NodeResult<>("completed", value, true);
    }
}
