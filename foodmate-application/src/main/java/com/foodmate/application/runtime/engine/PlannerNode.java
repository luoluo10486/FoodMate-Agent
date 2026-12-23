package com.foodmate.application.runtime.engine;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.shared.runtime.V1IntentTask;
import com.foodmate.shared.runtime.V1RunCommand;
import java.util.List;

/** 将路由事实转换为可被 Java 事件投影校验的任务计划。 */
public final class PlannerNode implements RuntimeNode<List<V1IntentTask>> {
    private final ObjectMapper mapper = new ObjectMapper();

    @Override
    public NodeResult<List<V1IntentTask>> execute(RuntimeExecutionContext context) {
        List<V1IntentTask> plan = plan(context);
        context.replaceTasks(plan);
        return new NodeResult<>("context_assembler", plan, false);
    }

    public List<V1IntentTask> plan(RuntimeExecutionContext context) {
        List<V1IntentTask> recovered = recoveredPlan(context.command().recoveryContext());
        if (!recovered.isEmpty()) return recovered;
        RouterNode.Route route = context.route();
        if (route == null || !route.requiresTool()) return List.of();
        V1RunCommandView view = new V1RunCommandView(context.command());
        V1IntentTask task =
                new V1IntentTask(
                        "task-1",
                        1,
                        view.content(),
                        route.intent(),
                        1.0,
                        mapper.createObjectNode(),
                        List.of(),
                        route.riskLevel(),
                        List.of());
        List<V1IntentTask> tasks = List.of(task);
        if (isMealWorkflow(context.command())) {
            tasks =
                    List.of(
                            task,
                            new V1IntentTask(
                                    "task-2",
                                    2,
                                    "查询当天摄入",
                                    "analysis",
                                    1.0,
                                    mapper.createObjectNode(),
                                    List.of(),
                                    "low",
                                    List.of("task-1")),
                            new V1IntentTask(
                                    "task-3",
                                    3,
                                    "推荐晚餐",
                                    "knowledge_qna",
                                    1.0,
                                    mapper.createObjectNode(),
                                    List.of(),
                                    "low",
                                    List.of("task-2")));
        }
        V1IntentTask.validatePlan(tasks);
        return tasks;
    }

    /** 只有服务端解析并授权了写入和查询，才允许进入固定的组合计划。 */
    static boolean isMealWorkflow(V1RunCommand command) {
        var authorized = command.authorizedContext();
        JsonNode writer = authorized.foodLogWriterRequest();
        return authorized.foodLogWriterAuthorized()
                && authorized.sqlReadRequest() != null
                && writer != null
                && writer.path("recommend_dinner").asBoolean(false);
    }

    private List<V1IntentTask> recoveredPlan(V1RunCommand.RecoveryContext recovery) {
        if (recovery == null || recovery.taskPlan() == null || !recovery.taskPlan().isObject())
            return List.of();
        String version = recovery.taskPlan().path("task_plan_version").asText("");
        JsonNode rawTasks = recovery.taskPlan().path("tasks");
        if (!"task-plan-v1".equals(version) || !rawTasks.isArray())
            throw new IllegalArgumentException("recovery task plan is invalid");
        ObjectMapper reader =
                mapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        List<V1IntentTask> tasks =
                java.util.stream.StreamSupport.stream(rawTasks.spliterator(), false)
                        .map(
                                raw -> {
                                    try {
                                        return reader.treeToValue(raw, V1IntentTask.class);
                                    } catch (java.io.IOException exception) {
                                        throw new IllegalArgumentException(
                                                "recovery task is invalid", exception);
                                    }
                                })
                        .toList();
        V1IntentTask.validatePlan(tasks);
        return tasks;
    }

    private record V1RunCommandView(com.foodmate.shared.runtime.V1RunCommand command) {
        String content() {
            return command.message().content();
        }
    }
}
