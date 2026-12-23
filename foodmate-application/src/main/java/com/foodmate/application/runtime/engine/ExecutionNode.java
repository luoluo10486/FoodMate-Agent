package com.foodmate.application.runtime.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.shared.runtime.V1IntentTask;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1ToolProposal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** 把固定路由转换为 Java Tool Gateway 可接受的 V1 提案。 */
public final class ExecutionNode implements RuntimeNode<V1ToolProposal> {
    private final ObjectMapper mapper = new ObjectMapper();

    @Override
    public NodeResult<V1ToolProposal> execute(RuntimeExecutionContext context) {
        V1ToolProposal proposal =
                proposal(
                        context,
                        context.currentTaskId(),
                        context.routeForTask(context.currentTaskId()));
        context.pendingProposal(proposal);
        return new NodeResult<>("tool_wait", proposal, false);
    }

    public V1ToolProposal proposal(RuntimeExecutionContext context) {
        return proposal(context, context.currentTaskId(), context.route());
    }

    public V1ToolProposal proposal(
            RuntimeExecutionContext context, String taskId, RouterNode.Route route) {
        if (route == null || !route.requiresTool())
            throw new IllegalArgumentException("tool route is required");
        V1RunCommand command = context.command();
        V1IntentTask task =
                context.tasks().stream()
                        .filter(item -> item.taskId().equals(taskId))
                        .findFirst()
                        .orElse(null);
        JsonNode authorized = mapper.valueToTree(command.authorizedContext());
        JsonNode request = authorized.get(requestField(route.toolName()));
        String invocationId = text(request, "invocation_id");
        if (invocationId == null)
            invocationId =
                    route.toolName()
                            + "_"
                            + digest(
                                    operationIdentity(
                                            command, taskId, command.message().content()));
        String operationDigest = digest(operationIdentity(command, taskId, invocationId));
        String statement = text(request, "statement");
        if (statement == null) statement = "";
        JsonNode input = input(route, command, request, statement);
        String idempotencyKey = text(request, "idempotency_key");
        if (idempotencyKey == null) idempotencyKey = route.toolName() + "_" + operationDigest;
        String confirmationRef = text(request, "confirmation_ref");
        return new V1ToolProposal(
                "v1",
                "prop_" + operationDigest,
                command.requestHash(),
                command.runId(),
                route.proposalType(),
                route.requiresConfirmation(),
                route.toolName(),
                confirmationRef,
                input,
                new V1ToolProposal.Payload(statement, invocationId, idempotencyKey),
                command.dispatchId(),
                command.attempt(),
                task == null ? null : task.taskId());
    }

    private String operationIdentity(V1RunCommand command, String taskId, String invocationId) {
        return command.runId()
                + ":"
                + command.dispatchId()
                + ":"
                + (taskId == null ? "" : taskId)
                + ":"
                + invocationId;
    }

    /** 将已确认的饮食提案接回新 dispatch，执行与预览各有收件记录，业务幂等键相同。 */
    public V1ToolProposal confirmedMeal(V1RunCommand command, V1ToolProposal original) {
        return new V1ToolProposal(
                "v1",
                original.proposalId() + "_confirmed",
                command.requestHash(),
                command.runId(),
                original.proposalType(),
                false,
                original.toolName(),
                original.confirmationRef(),
                original.input(),
                original.payload(),
                command.dispatchId(),
                command.attempt(),
                original.taskId());
    }

    /** 将已确认的原始 Proposal 接回新 dispatch，保留其幂等键和 request hash。 */
    public V1ToolProposal replay(V1RunCommand command, V1ToolProposal original, String taskId) {
        return new V1ToolProposal(
                original.schemaVersion(),
                original.proposalId(),
                original.requestHash(),
                command.runId(),
                original.proposalType(),
                false,
                original.toolName(),
                original.confirmationRef(),
                original.input(),
                original.payload(),
                command.dispatchId(),
                command.attempt(),
                taskId == null ? original.taskId() : taskId);
    }

    private JsonNode input(
            RouterNode.Route route, V1RunCommand command, JsonNode request, String statement) {
        if (request != null && request.has("input")) return request.get("input");
        if ("knowledge_search".equals(route.toolName()))
            return mapper.createObjectNode().put("query", "均衡饮食 晚餐 蔬菜 全谷物 蛋白质").put("limit", 3);
        if ("calculator".equals(route.toolName())) {
            String expression = text(request, "expression");
            if (expression == null) expression = command.message().content();
            return mapper.createObjectNode().put("expression", expression);
        }
        if ("database_query".equals(route.toolName()))
            return mapper.createObjectNode().put("candidate_sql", statement);
        if ("plan_validator".equals(route.toolName()) && request != null && request.has("plan"))
            return mapper.createObjectNode().set("plan", request.get("plan"));
        return request == null ? mapper.createObjectNode() : request;
    }

    private String requestField(String toolName) {
        return switch (toolName) {
            case "calculator" -> "calculator_request";
            case "database_query" -> "sql_read_request";
            case "food_log_writer" -> "food_log_writer_request";
            case "meal_plan.save_plan" -> "meal_plan_writer_request";
            case "plan_validator" -> "plan_validator_request";
            default -> "tool_request";
        };
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.isObject()) return null;
        String value = node.path(field).asText(null);
        return value == null || value.isBlank() ? null : value;
    }

    private static String digest(String value) {
        try {
            return HexFormatHolder.HEX
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)))
                    .substring(0, 24);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 不可用", exception);
        }
    }

    private static final class HexFormatHolder {
        private static final java.util.HexFormat HEX = java.util.HexFormat.of();
    }
}
