package com.foodmate.application.runtime.engine;

import com.foodmate.shared.runtime.V1IntentTask;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1ToolProposal;
import com.foodmate.shared.runtime.V1ToolResult;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 单次 dispatch 的内存执行上下文；持久化真值通过 Runtime 事件和 checkpoint 保存。 */
public final class RuntimeExecutionContext {
    private final V1RunCommand command;
    private final List<V1IntentTask> tasks = new ArrayList<>();
    private final Map<String, String> taskStates = new LinkedHashMap<>();
    private final Map<String, V1ToolResult> results = new LinkedHashMap<>();
    private final Set<String> completedInvocations = new LinkedHashSet<>();
    private long nextEventSequence;
    private RouterNode.Route route;
    private V1ToolProposal pendingProposal;
    private boolean terminal;

    public RuntimeExecutionContext(V1RunCommand command) {
        this.command = command;
        this.nextEventSequence = 1;
    }

    public V1RunCommand command() {
        return command;
    }

    public RouterNode.Route route() {
        return route;
    }

    public void route(RouterNode.Route value) {
        route = value;
    }

    public List<V1IntentTask> tasks() {
        return List.copyOf(tasks);
    }

    public void replaceTasks(List<V1IntentTask> values) {
        tasks.clear();
        taskStates.clear();
        for (V1IntentTask task : values) {
            tasks.add(task);
            taskStates.put(task.taskId(), "pending");
        }
    }

    public String taskState(String taskId) {
        return taskStates.getOrDefault(taskId, "pending");
    }

    public void taskState(String taskId, String state) {
        if (taskId != null && !taskId.isBlank()) taskStates.put(taskId, state);
    }

    public Map<String, String> taskStates() {
        return Map.copyOf(taskStates);
    }

    public long nextEventSequence() {
        return nextEventSequence++;
    }

    public long lastEventSequence() {
        return nextEventSequence - 1;
    }

    public V1ToolProposal pendingProposal() {
        return pendingProposal;
    }

    public void pendingProposal(V1ToolProposal value) {
        pendingProposal = value;
    }

    public Map<String, V1ToolResult> results() {
        return Map.copyOf(results);
    }

    public void addResult(V1ToolResult result) {
        results.put(result.proposalId(), result);
        if (result.invocationId() != null && !result.invocationId().isBlank())
            completedInvocations.add(result.invocationId());
    }

    public Set<String> completedInvocations() {
        return Set.copyOf(completedInvocations);
    }

    public boolean terminal() {
        return terminal;
    }

    public void terminal(boolean value) {
        terminal = value;
    }
}
