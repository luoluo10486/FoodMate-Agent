package com.foodmate.application.runtime.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.shared.runtime.V1ToolResult;
import java.math.BigDecimal;

/** 将工具结果转换为对外答案摘要，不把原始 SQL 或授权上下文写回事件。 */
public final class ComposerNode implements RuntimeNode<ObjectNode> {
    private final ObjectMapper mapper = new ObjectMapper();

    @Override
    public NodeResult<ObjectNode> execute(RuntimeExecutionContext context) {
        V1ToolResult result =
                context.results().values().stream().reduce((first, second) -> second).orElse(null);
        ObjectNode payload = mapper.createObjectNode();
        payload.put(
                "answer",
                PlannerNode.isMealWorkflow(context.command())
                        ? mealWorkflowAnswer(context)
                        : answer(result));
        payload.put("status", "completed");
        payload.put(
                "result_type",
                successful(result == null ? null : result.status()) ? "normal" : "failed");
        return new NodeResult<>("eval", payload, false);
    }

    // 按任务和工具读取事实。营养汇总失败时仍保留已经提交的饮食日志。
    private V1ToolResult successfulTask(
            RuntimeExecutionContext context, String taskId, String tool) {
        return context.results().values().stream()
                .filter(result -> taskId.equals(result.taskId()) && tool.equals(result.toolName()))
                .filter(result -> successful(result.status()))
                .findFirst()
                .orElse(null);
    }

    private String mealWorkflowAnswer(RuntimeExecutionContext context) {
        V1ToolResult saved = successfulTask(context, "task-1", "food_log_writer");
        if (saved == null
                || saved.rows().isEmpty()
                || !saved.rows().getFirst().hasNonNull("food_log_id")) {
            return context.isRejectedTask("task-1")
                    ? "已取消保存。本次没有修改饮食记录。你可以单独查询今天的摄入。"
                    : "本次未能确认保存结果，已暂停摄入查询和晚餐推荐。请先核对饮食记录。";
        }
        V1ToolResult summary = successfulTask(context, "task-2", "database_query");
        if (summary == null || !isDailySummary(summary))
            return "这餐已保存。今日摄入暂时无法查询，可以单独重试「今天一共摄入多少热量？」。";

        V1ToolResult references = successfulTask(context, "task-3", "knowledge_search");
        boolean hasReferences = references != null && !references.rows().isEmpty();
        return "这餐已保存。\n\n"
                + answer(summary)
                + "\n\n"
                + "晚餐可以考虑一份蔬菜、一份全谷物或杂粮，以及一份适合自己的蛋白质食物。"
                + (hasReferences ? "" : "暂未检索到可引用资料，这是通用搭配建议。")
                + calorieBalance(context, summary);
    }

    private String calorieBalance(RuntimeExecutionContext context, V1ToolResult summary) {
        int target =
                context.command()
                        .authorizedContext()
                        .foodLogWriterRequest()
                        .path("daily_target_kcal")
                        .asInt();
        if (target <= 0) return "如果希望按剩余热量安排份量，请补充当天的热量目标。";
        var row = summary.rows().getFirst();
        if (!row.path("calories_kcal").isNumber()
                || row.path("matched_count").asInt() != row.path("item_count").asInt())
            return "还有摄入未能统计，暂不计算剩余热量。";
        BigDecimal remaining =
                BigDecimal.valueOf(target).subtract(row.path("calories_kcal").decimalValue());
        String amount = remaining.abs().stripTrailingZeros().toPlainString();
        return remaining.signum() < 0
                ? "已记录热量比你提供的目标高 " + amount + " 千卡。"
                : "按你提供的当天目标和当前记录，还剩 " + amount + " 千卡。";
    }

    void addMealFacts(RuntimeExecutionContext context, ObjectNode payload) {
        V1ToolResult saved = successfulTask(context, "task-1", "food_log_writer");
        if (saved != null
                && !saved.rows().isEmpty()
                && saved.rows().getFirst().hasNonNull("food_log_id")) {
            payload.put("food_log_id", saved.rows().getFirst().path("food_log_id").asText());
            V1ToolResult summary = successfulTask(context, "task-2", "database_query");
            payload.put("retry_daily_query", summary == null || !isDailySummary(summary));
        }
        V1ToolResult references = successfulTask(context, "task-3", "knowledge_search");
        if (references != null && !references.rows().isEmpty()) {
            var citations = payload.putArray("citations");
            references.rows().forEach(citations::add);
        }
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
