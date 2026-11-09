package com.foodmate.application.runtime.engine;

import com.foodmate.application.runtime.model.ModelBudgetGuard;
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
    private final Map<String, RouterNode.Route> taskRoutes = new LinkedHashMap<>();
    private final Map<String, V1ToolResult> results = new LinkedHashMap<>();
    private final Set<String> completedInvocations = new LinkedHashSet<>();
    private final Map<String, V1ToolProposal> recoveredProposals = new LinkedHashMap<>();
    private final Map<String, String> confirmationRefs = new LinkedHashMap<>();
    private final Set<String> rejectedTasks = new LinkedHashSet<>();
    private long nextEventSequence;
    private RouterNode.Route route;
    private V1ToolProposal pendingProposal;
    private String currentTaskId;
    private boolean terminal;
    private ModelBudgetGuard.Totals modelTotals = ModelBudgetGuard.Totals.empty();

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
        taskRoutes.clear();
        for (V1IntentTask task : values) {
            tasks.add(task);
            taskStates.put(task.taskId(), "pending");
        }
    }

    public void routeForTask(String taskId, RouterNode.Route value) {
        if (taskId != null && !taskId.isBlank() && value != null) taskRoutes.put(taskId, value);
    }

    public RouterNode.Route routeForTask(String taskId) {
        return taskRoutes.get(taskId);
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

    public void currentTaskId(String value) {
        currentTaskId = value;
    }

    public String currentTaskId() {
        return currentTaskId;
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

    public V1ToolResult resultForTask(String taskId) {
        return results.values().stream()
                .filter(result -> taskId != null && taskId.equals(result.taskId()))
                .reduce((first, second) -> second)
                .orElse(null);
    }

    public void recoveredProposal(String taskId, V1ToolProposal proposal) {
        if (taskId != null && !taskId.isBlank() && proposal != null)
            recoveredProposals.put(taskId, proposal);
    }

    public V1ToolProposal recoveredProposal(String taskId) {
        return recoveredProposals.get(taskId);
    }

    public void confirmationRef(String taskId, String value) {
        if (taskId != null && !taskId.isBlank() && value != null && !value.isBlank())
            confirmationRefs.put(taskId, value);
    }

    public String confirmationRef(String taskId) {
        return confirmationRefs.get(taskId);
    }

    public void rejectTask(String taskId) {
        if (taskId != null && !taskId.isBlank()) rejectedTasks.add(taskId);
    }

    public boolean isRejectedTask(String taskId) {
        return rejectedTasks.contains(taskId);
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

    public ModelBudgetGuard.Totals modelTotals() {
        return modelTotals;
    }

    public void modelTotals(ModelBudgetGuard.Totals value) {
        if (value == null) throw new IllegalArgumentException("model totals is null");
        modelTotals = value;
    }
}
