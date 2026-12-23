package com.foodmate.application.runtime.engine;

import com.foodmate.shared.runtime.V1IntentTask;
import com.foodmate.shared.runtime.V1RunCommand;
import java.util.Locale;
import java.util.regex.Pattern;

/** 基于授权上下文和确定性规则选择固定 Runtime 路径。 */
public final class RouterNode implements RuntimeNode<RouterNode.Route> {
    private static final Pattern EXPRESSION = Pattern.compile("^[0-9\\s.+\\-*/%()]+$");

    @Override
    public NodeResult<Route> execute(RuntimeExecutionContext context) {
        Route route = route(context.command());
        context.route(route);
        return new NodeResult<>("planner", route, false);
    }

    public Route route(V1RunCommand command) {
        String content = command.message().content().trim();
        V1RunCommand.AuthorizedContext authorized = command.authorizedContext();
        // 授权只限定可以执行的操作，用户本轮请求才决定是否选择写工具。
        if (authorized.calculatorRequest() != null || EXPRESSION.matcher(content).matches())
            return new Route("calculation", "calculator", "tool", false, "low");
        if (authorized.foodLogWriterRequest() != null && authorized.foodLogWriterAuthorized())
            return new Route("record", "food_log_writer", "tool", true, risk(content));
        if (authorized.mealPlanWriterRequest() != null && authorized.mealPlanWriterAuthorized())
            return new Route("planning", "meal_plan.save_plan", "tool", true, risk(content));
        if (authorized.planValidatorRequest() != null)
            return new Route("planning", "plan_validator", "tool", false, risk(content));
        if (authorized.sqlReadRequest() != null)
            return new Route("analysis", "database_query", "sql_read", false, risk(content));
        return new Route(null, null, null, false, risk(content));
    }

    /** 根据恢复后的任务意图选择固定工具边，不允许任务计划动态增加节点。 */
    public Route route(V1RunCommand command, V1IntentTask task) {
        if (task == null) return route(command);
        String riskLevel = task.riskLevel();
        return switch (task.intent()) {
            case "calculation" -> new Route(task.intent(), "calculator", "tool", false, riskLevel);
            case "analysis" ->
                    new Route(task.intent(), "database_query", "sql_read", false, riskLevel);
            case "record" -> new Route(task.intent(), "food_log_writer", "tool", true, riskLevel);
            case "planning" -> planningRoute(command, task, riskLevel);
            case "knowledge_qna" ->
                    PlannerNode.isMealWorkflow(command)
                            ? new Route(task.intent(), "knowledge_search", "tool", false, riskLevel)
                            : new Route(task.intent(), null, null, false, riskLevel);
            default -> throw new IllegalArgumentException("unsupported task intent");
        };
    }

    private Route planningRoute(V1RunCommand command, V1IntentTask task, String riskLevel) {
        if (command.authorizedContext().planValidatorRequest() != null)
            return new Route(task.intent(), "plan_validator", "tool", false, riskLevel);
        return new Route(task.intent(), "meal_plan.save_plan", "tool", true, riskLevel);
    }

    private static String risk(String value) {
        String content = value.toLowerCase(Locale.ROOT);
        return content.contains("疾病")
                        || content.contains("处方")
                        || content.contains("过敏")
                        || content.contains("孕")
                        || content.contains("糖尿病")
                ? "high"
                : "low";
    }

    /** 固定路由事实，不允许模型动态添加节点。 */
    public record Route(
            String intent,
            String toolName,
            String proposalType,
            boolean requiresConfirmation,
            String riskLevel) {
        public boolean requiresTool() {
            return toolName != null;
        }
    }
}
