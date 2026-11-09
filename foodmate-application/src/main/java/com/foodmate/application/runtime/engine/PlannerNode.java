package com.foodmate.application.runtime.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.shared.runtime.V1IntentTask;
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
        V1IntentTask.validatePlan(List.of(task));
        return List.of(task);
    }

    private record V1RunCommandView(com.foodmate.shared.runtime.V1RunCommand command) {
        String content() {
            return command.message().content();
        }
    }
}
