package com.foodmate.application.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.runtime.port.out.RuntimeEventRepository;
import com.foodmate.application.runtime.service.V1RuntimeEventService;
import com.foodmate.application.runtime.service.impl.V1RuntimeEventServiceImpl;
import com.foodmate.shared.runtime.V1RunEvent;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/** 任务事件必须沿着 Java 认可的任务计划和状态机推进。 */
class V1TaskEventRuntimeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void acceptsTaskEventChainForTheAcknowledgedPlan() {
        RuntimeEventRepository store = store();
        V1RuntimeEventServiceImpl service = service(store);

        accept(service, store, event(1, "run.routed", routedPayload()), 0, null);
        accept(service, store, event(2, "run.tasks_planned", plannedPayload()), 1, null);
        accept(service, store, event(3, "run.task_started", taskPayload()), 2, null);
        accept(
                service,
                store,
                event(4, "run.task_waiting_result", waitingResultPayload()),
                3,
                "run.task_started");
        var result =
                accept(
                        service,
                        store,
                        event(5, "run.task_completed", taskPayload()),
                        4,
                        "run.task_waiting_result");

        assertEquals("unchanged", result.status());
    }

    @Test
    void acceptsAndPersistsMultiTaskCompletionSummaryForSse() throws Exception {
        RuntimeEventRepository store = store();
        V1RuntimeEventServiceImpl service = service(store);

        accept(service, store, event(1, "run.routed", routedPayload()), 0, null);
        accept(service, store, event(2, "run.tasks_planned", plannedPayload()), 1, null);
        var result =
                accept(
                        service,
                        store,
                        event(3, "run.completed", completedSummaryPayload()),
                        2,
                        null);

        assertEquals("completed", result.status());
        ArgumentCaptor<String> persistedPayload = ArgumentCaptor.forClass(String.class);
        verify(store, atLeastOnce())
                .insertEvent(anyLong(), anyLong(), any(), persistedPayload.capture());
        assertEquals(
                1,
                MAPPER.readTree(
                                persistedPayload
                                        .getAllValues()
                                        .get(persistedPayload.getAllValues().size() - 1))
                        .path("task_summary")
                        .path("total")
                        .asInt());
    }

    @Test
    void rejectsInconsistentMultiTaskCompletionSummary() {
        RuntimeEventRepository store = store();
        V1RuntimeEventServiceImpl service = service(store);

        accept(service, store, event(1, "run.routed", routedPayload()), 0, null);
        accept(service, store, event(2, "run.tasks_planned", plannedPayload()), 1, null);
        ObjectNode payload = completedSummaryPayload();
        payload.with("task_summary").put("completed", 1);

        var exception =
                assertThrows(
                        com.foodmate.shared.runtime.RuntimeException.class,
                        () -> accept(service, store, event(3, "run.completed", payload), 2, null));
        assertEquals("RUNTIME_CONTRACT_INVALID", exception.code());
    }

    @Test
    void rejectsTaskOutsideTheAcknowledgedPlan() {
        RuntimeEventRepository store = store();
        V1RuntimeEventServiceImpl service = service(store);
        accept(service, store, event(1, "run.routed", routedPayload()), 0, null);
        accept(service, store, event(2, "run.tasks_planned", plannedPayload()), 1, null);

        ObjectNode payload = taskPayload();
        payload.put("task_id", "task-9");
        prepare(store, 2, null);

        var exception =
                assertThrows(
                        com.foodmate.shared.runtime.RuntimeException.class,
                        () -> service.accept(event(3, "run.task_started", payload)));
        assertEquals("RUNTIME_STATE_CONFLICT", exception.code());
    }

    @Test
    void rejectsIllegalTaskStateTransition() {
        RuntimeEventRepository store = store();
        V1RuntimeEventServiceImpl service = service(store);
        accept(service, store, event(1, "run.routed", routedPayload()), 0, null);
        accept(service, store, event(2, "run.tasks_planned", plannedPayload()), 1, null);
        prepare(store, 2, null);

        var exception =
                assertThrows(
                        com.foodmate.shared.runtime.RuntimeException.class,
                        () -> service.accept(event(3, "run.task_completed", taskPayload())));
        assertEquals("RUNTIME_STATE_CONFLICT", exception.code());
    }

    @Test
    void rejectsInconsistentCheckpointTaskSummary() {
        RuntimeEventRepository store = store();
        V1RuntimeEventServiceImpl service = service(store);
        accept(service, store, event(1, "run.routed", routedPayload()), 0, null);
        accept(service, store, event(2, "run.tasks_planned", plannedPayload()), 1, null);
        prepare(store, 2, null);

        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("task_plan_version", "task-plan-v1");
        payload.putArray("completed_task_ids");
        payload.putArray("failed_task_ids");
        payload.putArray("skipped_task_ids");
        payload.putArray("pending_task_ids").add("task-2");

        var exception =
                assertThrows(
                        com.foodmate.shared.runtime.RuntimeException.class,
                        () -> service.accept(event(3, "run.checkpoint_saved", payload)));
        assertEquals("RUNTIME_CONTRACT_INVALID", exception.code());
    }

    private static V1RuntimeEventServiceImpl service(RuntimeEventRepository store) {
        return new V1RuntimeEventServiceImpl(
                provider(store),
                () -> 100L,
                emptyProvider(),
                emptyProvider(),
                emptyProvider(),
                emptyProvider());
    }

    private static RuntimeEventRepository store() {
        RuntimeEventRepository store = mock(RuntimeEventRepository.class);
        when(store.runExists(7L)).thenReturn(true);
        when(store.eventHash(anyLong(), any())).thenReturn(null);
        when(store.taskPlanJson(7L, "dispatch-1")).thenReturn(planJson());
        return store;
    }

    private static void prepare(
            RuntimeEventRepository store, long lastSequence, String previousTaskEvent) {
        when(store.dispatch(7L, "dispatch-1"))
                .thenReturn(new RuntimeEventRepository.DispatchRow(1L, lastSequence, "active", 1));
        when(store.latestTaskEventType(7L, "dispatch-1", "task-1")).thenReturn(previousTaskEvent);
    }

    private static V1RuntimeEventService.EventResult accept(
            V1RuntimeEventServiceImpl service,
            RuntimeEventRepository store,
            V1RunEvent event,
            long lastSequence,
            String previousTaskEvent) {
        prepare(store, lastSequence, previousTaskEvent);
        return service.accept(event);
    }

    private static V1RunEvent event(long sequence, String type, JsonNode payload) {
        return new V1RunEvent(
                "v1",
                "7",
                "dispatch-1",
                1,
                "event-" + sequence,
                sequence,
                "request-1",
                "trace-1",
                "sha256:event-" + sequence,
                Instant.parse("2026-08-23T00:00:00Z"),
                type,
                payload);
    }

    private static ObjectNode routedPayload() {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.set("intent_tasks", tasks());
        return payload;
    }

    private static ObjectNode plannedPayload() {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("task_plan_version", "task-plan-v1");
        payload.set("tasks", tasks());
        return payload;
    }

    private static ArrayNode tasks() {
        ArrayNode tasks = MAPPER.createArrayNode();
        ObjectNode task = tasks.addObject();
        task.put("task_id", "task-1");
        task.put("source_order", 1);
        task.put("task_text", "查询本周热量");
        task.put("intent", "analysis");
        task.put("confidence", 0.9);
        task.putObject("entities");
        task.putArray("missing_slots");
        task.put("risk_level", "low");
        task.putArray("depends_on");
        return tasks;
    }

    private static ObjectNode taskPayload() {
        return MAPPER.createObjectNode()
                .put("task_id", "task-1")
                .put("source_order", 1)
                .put("intent", "analysis");
    }

    private static ObjectNode waitingResultPayload() {
        return taskPayload().put("proposal_id", "proposal-1").put("invocation_id", "inv-1");
    }

    private static ObjectNode completedSummaryPayload() {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("status", "completed");
        payload.put("result_type", "failed");
        ObjectNode summary = payload.putObject("task_summary");
        summary.put("total", 1);
        summary.put("completed", 0);
        summary.put("failed", 1);
        summary.put("skipped", 0);
        summary.put("waiting_confirmation", 0);
        payload.putArray("skipped_reasons");
        payload.putArray("confirmation_results");
        payload.putArray("failure_reasons")
                .addObject()
                .put("task_id", "task-1")
                .put("reason", "TASK_FAILED");
        return payload;
    }

    private static String planJson() {
        try {
            return MAPPER.writeValueAsString(tasks());
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    private static <T> ObjectProvider<T> emptyProvider() {
        return provider(null);
    }
}
