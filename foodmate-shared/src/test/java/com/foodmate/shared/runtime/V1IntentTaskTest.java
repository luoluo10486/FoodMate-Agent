package com.foodmate.shared.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class V1IntentTaskTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void deserializesAndValidatesOrderedTaskPlan() throws Exception {
        V1IntentTask first = mapper.readValue(taskJson("task-1", 1, List.of()), V1IntentTask.class);
        V1IntentTask second =
                mapper.readValue(taskJson("task-2", 2, List.of("task-1")), V1IntentTask.class);

        V1IntentTask.validatePlan(List.of(first, second));

        assertEquals("analysis", first.intent());
        assertEquals(List.of("task-1"), second.dependsOn());
    }

    @Test
    void rejectsUnknownDependencyAndCycle() throws Exception {
        V1IntentTask unknown =
                mapper.readValue(taskJson("task-1", 1, List.of("task-2")), V1IntentTask.class);
        assertThrows(
                IllegalArgumentException.class, () -> V1IntentTask.validatePlan(List.of(unknown)));

        V1IntentTask first =
                mapper.readValue(taskJson("task-1", 1, List.of("task-2")), V1IntentTask.class);
        V1IntentTask second =
                mapper.readValue(taskJson("task-2", 2, List.of("task-1")), V1IntentTask.class);
        assertThrows(
                IllegalArgumentException.class,
                () -> V1IntentTask.validatePlan(List.of(first, second)));
    }

    @Test
    void allowsWaitingResultToBeSkipped() {
        assertEquals(
                true,
                V1TaskEvent.canTransition(V1TaskEvent.State.WAITING_RESULT, "run.task_skipped"));
    }

    private String taskJson(String taskId, int order, List<String> dependencies) throws Exception {
        ObjectNode task = mapper.createObjectNode();
        task.put("task_id", taskId);
        task.put("source_order", order);
        task.put("task_text", "分析饮食");
        task.put("intent", "analysis");
        task.put("confidence", 0.95);
        task.set("entities", mapper.createObjectNode());
        task.set("missing_slots", mapper.createArrayNode());
        task.put("risk_level", "low");
        task.set("depends_on", mapper.valueToTree(dependencies));
        return task.toString();
    }
}
