package com.foodmate.application.runtime.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1ToolProposal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExecutionNodeTest {
    private final ExecutionNode execution = new ExecutionNode();
    private final RouterNode.Route calculatorRoute =
            new RouterNode.Route("calculation", "calculator", "tool", false, "low");

    @Test
    void generatedIdsAreStableForRedeliveryAndScopedToOperation() {
        V1RunCommand command = command("run-1", "dispatch-1");
        var original = proposal(command, "task-1");
        var redelivery = proposal(command, "task-1");
        var anotherTask = proposal(command, "task-2");
        var anotherDispatch = proposal(command("run-1", "dispatch-2"), "task-1");
        var anotherRun = proposal(command("run-2", "dispatch-2"), "task-1");

        assertEquals(original.proposalId(), redelivery.proposalId());
        assertEquals(original.payload().invocationId(), redelivery.payload().invocationId());
        assertNotEquals(original.proposalId(), anotherTask.proposalId());
        assertNotEquals(original.payload().invocationId(), anotherTask.payload().invocationId());
        assertNotEquals(original.proposalId(), anotherDispatch.proposalId());
        assertNotEquals(
                original.payload().invocationId(), anotherDispatch.payload().invocationId());
        assertNotEquals(original.proposalId(), anotherRun.proposalId());
        assertNotEquals(original.payload().idempotencyKey(), anotherRun.payload().idempotencyKey());
    }

    private V1RunCommand command(String runId, String dispatchId) {
        return new V1RunCommand(
                "v1",
                runId,
                dispatchId,
                1,
                "request-" + dispatchId,
                "trace-" + dispatchId,
                "sha256:" + "a".repeat(64),
                Instant.now().plusSeconds(60),
                new V1RunCommand.V1Message("message-" + dispatchId, "1 + 1", List.of()),
                new V1RunCommand.AuthorizedContext(
                        "session-" + runId,
                        "Asia/Shanghai",
                        "zh-CN",
                        "v1",
                        List.of(),
                        null,
                        List.of(),
                        null,
                        "private"),
                new V1RunCommand.RuntimeOptions("java-runtime-v1", 1, false, null),
                null);
    }

    private V1ToolProposal proposal(V1RunCommand command, String taskId) {
        return execution.proposal(new RuntimeExecutionContext(command), taskId, calculatorRoute);
    }
}
