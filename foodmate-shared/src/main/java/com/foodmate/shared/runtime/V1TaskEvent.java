package com.foodmate.shared.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.Set;

/**
 * V1 多意图任务事件的协议约束。
 *
 * <p>任务事件只描述 Java Runtime 编排器观察到的进度，不能替代 Java 控制面对授权、确认和业务写入的裁决。
 */
public final class V1TaskEvent {
    private static final Map<String, State> EVENT_STATES =
            Map.of(
                    "run.task_started", State.STARTED,
                    "run.task_waiting_result", State.WAITING_RESULT,
                    "run.task_waiting_confirmation", State.WAITING_CONFIRMATION,
                    "run.task_completed", State.COMPLETED,
                    "run.task_failed", State.FAILED,
                    "run.task_skipped", State.SKIPPED);

    private V1TaskEvent() {}

    /** 任务事件的 Java 侧状态。{@link State#PLANNED} 表示已在任务计划中出现。 */
    public enum State {
        PLANNED,
        STARTED,
        WAITING_RESULT,
        WAITING_CONFIRMATION,
        COMPLETED,
        FAILED,
        SKIPPED
    }

    /** 返回当前事件对应的任务状态；非任务事件返回 {@code null}。 */
    public static State stateOf(String eventType) {
        if (eventType == null) return null;
        return EVENT_STATES.get(eventType);
    }

    /** 判断事件是否属于任务状态轨迹。 */
    public static boolean isTaskEvent(String eventType) {
        return EVENT_STATES.containsKey(eventType);
    }

    /** 返回所有需要 task_id 的事件类型，供协议测试和日志校验使用。 */
    public static Set<String> eventTypes() {
        return EVENT_STATES.keySet();
    }

    /**
     * 校验同一个 dispatch 内的任务状态迁移。
     *
     * <p>新 dispatch 会从任务计划重新建立 {@code PLANNED} 基线；旧 dispatch 的迟到事件会先被 active dispatch fencing 拒绝。
     */
    public static boolean canTransition(State current, String eventType) {
        State target = stateOf(eventType);
        if (target == null) return false;
        State from = current == null ? State.PLANNED : current;
        return switch (from) {
            case PLANNED -> target == State.STARTED || target == State.SKIPPED;
            case STARTED ->
                    target == State.WAITING_RESULT
                            || target == State.COMPLETED
                            || target == State.FAILED
                            || target == State.SKIPPED;
            case WAITING_RESULT ->
                    target == State.WAITING_CONFIRMATION
                            || target == State.COMPLETED
                            || target == State.FAILED
                            || target == State.SKIPPED;
            case WAITING_CONFIRMATION -> false;
            case COMPLETED, FAILED, SKIPPED -> false;
        };
    }

    /** 从事件 payload 读取并校验任务标识，避免空标识进入状态投影。 */
    public static String requireTaskId(JsonNode payload) {
        if (payload == null || !payload.isObject())
            throw new IllegalArgumentException("task event payload must be an object");
        String taskId = payload.path("task_id").asText("");
        if (!taskId.matches("^task-[1-9][0-9]{0,2}$"))
            throw new IllegalArgumentException("task_id is invalid");
        return taskId;
    }
}
