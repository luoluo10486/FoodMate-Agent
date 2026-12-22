package com.foodmate.application.runtime.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.shared.runtime.V1ToolResult;

/** 将工具结果转换为对外答案摘要，不把原始 SQL 或授权上下文写回事件。 */
public final class ComposerNode implements RuntimeNode<ObjectNode> {
    private final ObjectMapper mapper = new ObjectMapper();

    @Override
    public NodeResult<ObjectNode> execute(RuntimeExecutionContext context) {
        V1ToolResult result =
                context.results().values().stream().reduce((first, second) -> second).orElse(null);
        ObjectNode payload = mapper.createObjectNode();
        payload.put("answer", answer(result));
        payload.put("status", "completed");
        payload.put(
                "result_type",
                successful(result == null ? null : result.status()) ? "normal" : "failed");
        return new NodeResult<>("eval", payload, false);
    }

    private String answer(V1ToolResult result) {
        if (result == null) return "当前请求未得到工具结果。";
        if (!successful(result.status())) return "当前请求未能完成工具处理，请稍后重试。";
        if ("calculator".equals(result.toolName()) && !result.rows().isEmpty())
            return "计算结果：" + result.rows().getFirst().path("result").asText();
        if (isDailySummary(result)) {
            var row = result.rows().getFirst();
            int total = row.path("item_count").asInt();
            int matched = row.path("matched_count").asInt();
            if (total == 0) return "今天还没有饮食记录。";
            if (matched == 0) return "今天的 " + total + " 项食物均未匹配热量，暂时无法统计。";
            String summary =
                    "今天已统计 " + matched + " 项食物，共 " + row.path("calories_kcal").asText() + " 千卡。";
            return matched == total
                    ? summary
                    : summary + "另有 " + (total - matched) + " 项未匹配，未计入合计。";
        }
        if ("database_query".equals(result.toolName()))
            return "已完成数据查询，共返回 " + result.rows().size() + " 条记录。";
        return "已完成请求处理。";
    }

    static boolean isDailySummary(V1ToolResult result) {
        if (!"database_query".equals(result.toolName()) || result.rows().size() != 1) return false;
        var row = result.rows().getFirst();
        return row.has("item_count") && row.has("matched_count") && row.has("calories_kcal");
    }

    private boolean successful(String status) {
        return "succeeded".equals(status) || "success".equals(status);
    }
}
