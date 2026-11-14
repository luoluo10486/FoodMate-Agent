package com.foodmate.shared.runtime;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * V1 RunEvent 中的多意图任务契约。
 *
 * <p>该类型只描述 Java Runtime planner 生成的语义任务，不代表用户授权或工具批准。Java 控制面在接收 {@code run.routed}
 * 时重新校验任务图，避免不合法的模型结果进入后续执行链路。
 */
public record V1IntentTask(
        @JsonProperty("task_id") String taskId,
        @JsonProperty("source_order") int sourceOrder,
        @JsonProperty("task_text") String taskText,
        String intent,
        double confidence,
        JsonNode entities,
        @JsonProperty("missing_slots") List<String> missingSlots,
        @JsonProperty("risk_level") String riskLevel,
        @JsonProperty("depends_on") List<String> dependsOn) {
    private static final Pattern TASK_ID = Pattern.compile("^task-[1-9][0-9]{0,2}$");
    private static final Set<String> INTENTS =
            Set.of("calculation", "analysis", "planning", "record", "knowledge_qna");
    private static final Set<String> RISK_LEVELS = Set.of("low", "high");
    private static final Set<String> SLOTS =
            Set.of(
                    "intent",
                    "time_range",
                    "food_name",
                    "meal_type",
                    "amount",
                    "unit",
                    "days",
                    "details");

    public V1IntentTask {
        require(taskId, "taskId");
        require(taskText, "taskText");
        require(intent, "intent");
        require(riskLevel, "riskLevel");
        if (!TASK_ID.matcher(taskId).matches()) throw invalid("taskId");
        if (taskText.length() > 1_000) throw invalid("taskText");
        if (!INTENTS.contains(intent)) throw invalid("intent");
        if (!Double.isFinite(confidence) || confidence < 0 || confidence > 1)
            throw invalid("confidence");
        if (!RISK_LEVELS.contains(riskLevel)) throw invalid("riskLevel");
        if (sourceOrder < 1) throw invalid("sourceOrder");
        if (entities == null || !entities.isObject()) throw invalid("entities");
        missingSlots = missingSlots == null ? List.of() : List.copyOf(missingSlots);
        dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
        if (missingSlots.stream().anyMatch(slot -> !SLOTS.contains(slot)))
            throw invalid("missingSlots");
        if (dependsOn.stream().anyMatch(dependency -> !TASK_ID.matcher(dependency).matches()))
            throw invalid("dependsOn");
        if (dependsOn.contains(taskId) || new HashSet<>(dependsOn).size() != dependsOn.size())
            throw invalid("dependsOn");
    }

    /** 校验任务顺序、ID 引用和依赖图，防止模型输出绕过调度器。 */
    public static void validatePlan(List<V1IntentTask> tasks) {
        if (tasks == null || tasks.isEmpty() || tasks.size() > 5) throw invalid("tasks");
        Set<String> ids = new HashSet<>();
        Map<Integer, String> orders = new HashMap<>();
        Map<String, Set<String>> dependencies = new HashMap<>();
        for (V1IntentTask task : tasks) {
            if (!ids.add(task.taskId()) || orders.put(task.sourceOrder(), task.taskId()) != null)
                throw invalid("task identity");
            dependencies.put(task.taskId(), new HashSet<>(task.dependsOn()));
        }
        for (V1IntentTask task : tasks) {
            if (task.dependsOn().stream().anyMatch(dependency -> !ids.contains(dependency)))
                throw invalid("dependency reference");
        }
        for (int order = 1; order <= tasks.size(); order++) {
            if (!orders.containsKey(order)) throw invalid("sourceOrder");
        }
        Set<String> visiting = new HashSet<>();
        Set<String> visited = new HashSet<>();
        for (String taskId : ids) {
            if (hasCycle(taskId, dependencies, visiting, visited))
                throw invalid("dependency cycle");
        }
    }

    private static boolean hasCycle(
            String taskId,
            Map<String, Set<String>> dependencies,
            Set<String> visiting,
            Set<String> visited) {
        if (visiting.contains(taskId)) return true;
        if (visited.contains(taskId)) return false;
        visiting.add(taskId);
        for (String dependency : dependencies.getOrDefault(taskId, Set.of())) {
            if (hasCycle(dependency, dependencies, visiting, visited)) return true;
        }
        visiting.remove(taskId);
        visited.add(taskId);
        return false;
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank()) throw invalid(name);
    }

    private static IllegalArgumentException invalid(String field) {
        return new IllegalArgumentException("invalid intent task field: " + field);
    }
}
