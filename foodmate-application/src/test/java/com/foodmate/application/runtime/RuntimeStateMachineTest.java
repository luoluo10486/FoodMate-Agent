package com.foodmate.application.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.runtime.port.out.MessagePublisherPort;
import com.foodmate.application.runtime.service.impl.JavaRuntimeCommandServiceImpl;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1RunEvent;
import com.foodmate.shared.runtime.V1SkipCommand;
import com.foodmate.shared.runtime.V1ToolProposal;
import com.foodmate.shared.runtime.V1ToolResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/** Phase 2 固定状态机的工具等待、结果回环和跳过语义测试。 */
class RuntimeStateMachineTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final List<MessagePublisherPort.PublishRequest> published = new ArrayList<>();
    private JavaRuntimeCommandServiceImpl service;

    @BeforeEach
    void setUp() {
        MessagePublisherPort publisher = mock(MessagePublisherPort.class);
        when(publisher.publish(any()))
                .thenAnswer(
                        invocation -> {
                            published.add(invocation.getArgument(0));
                            return new MessagePublisherPort.PublishResult("message-1");
                        });
        service =
                new JavaRuntimeCommandServiceImpl(
                        provider(publisher), provider(null), "event-topic", "proposal-topic");
    }

    @Test
    void calculatorProposalWaitsForResultThenCompletesTask() throws Exception {
        var command = command("20 * 1.1", calculatorRequest("20 * 1.1"));

        assertEquals("waiting_result", service.dispatch(command).status());
        V1ToolProposal proposal = proposal();
        assertEquals("calculator", proposal.toolName());
        assertEquals("task-1", proposal.taskId());

        ObjectNode row = mapper.createObjectNode().put("result", "22.0");
        assertEquals(
                "completed",
                service.applyToolResult(
                                new V1ToolResult(
                                        "v1",
                                        proposal.proposalId(),
                                        command.requestHash(),
                                        command.runId(),
                                        proposal.payload().invocationId(),
                                        "succeeded",
                                        null,
                                        List.of(row),
                                        null,
                                        "calculator",
                                        null,
                                        proposal.taskId(),
                                        true))
                        .status());
        assertEquals(
                List.of(
                        "run.accepted",
                        "run.routed",
                        "run.tasks_planned",
                        "run.context_assembled",
                        "run.task_started",
                        "run.checkpoint_saved",
                        "run.task_waiting_result",
                        "run.tool_started",
                        "run.tool_finished",
                        "run.task_completed",
                        "run.eval_decided",
                        "run.completed"),
                eventTypes());
        assertEquals("计算结果：22.0", completed().path("payload").path("answer").asText());
    }

    @Test
    void pendingProposalCanBeSkippedAndProducesPartialCompletion() throws Exception {
        var command = command("20 * 1.1", calculatorRequest("20 * 1.1"));
        service.dispatch(command);
        V1ToolProposal proposal = proposal();

        assertEquals(
                "completed",
                service.skip(
                                new V1SkipCommand(
                                        "v1",
                                        command.runId(),
                                        command.dispatchId(),
                                        command.attempt(),
                                        "skip-1",
                                        proposal.proposalId(),
                                        proposal.payload().invocationId(),
                                        proposal.toolName(),
                                        "skip-request",
                                        command.traceId(),
                                        command.requestHash(),
                                        proposal.requestHash(),
                                        command.deadlineAt(),
                                        "用户跳过",
                                        Instant.now()))
                        .status());
        assertTrue(eventTypes().contains("run.task_skipped"));
        assertEquals("partial", completed().path("payload").path("result_type").asText());
    }

    private V1RunCommand command(String content, JsonNode calculatorRequest) {
        return new V1RunCommand(
                "v1",
                "1001",
                "dispatch-1",
                1,
                "request-1",
                "trace-1",
                "sha256:request",
                Instant.now().plusSeconds(60),
                new V1RunCommand.V1Message("message-1", content, List.of()),
                new V1RunCommand.AuthorizedContext(
                        "session-1",
                        "Asia/Shanghai",
                        "zh-CN",
                        "v1",
                        List.of(),
                        null,
                        List.of(),
                        null,
                        "private",
                        false,
                        false,
                        calculatorRequest,
                        null,
                        null,
                        null,
                        List.of()),
                new V1RunCommand.RuntimeOptions(
                        "prompt-v1",
                        12,
                        true,
                        new V1RunCommand.BudgetSnapshot(
                                12000,
                                new BigDecimal("5"),
                                2,
                                1,
                                1,
                                12,
                                12,
                                30,
                                120,
                                30,
                                900,
                                1,
                                "fixture-v1")),
                null);
    }

    private JsonNode calculatorRequest(String expression) {
        return mapper.createObjectNode()
                .put("expression", expression)
                .put("invocation_id", "calc-1");
    }

    private V1ToolProposal proposal() throws Exception {
        for (MessagePublisherPort.PublishRequest request : published) {
            if (!"proposal-topic".equals(request.topic())) continue;
            return mapper.readValue(request.body(), V1ToolProposal.class);
        }
        throw new AssertionError("proposal was not published");
    }

    private List<String> eventTypes() throws Exception {
        return published.stream()
                .filter(request -> "event-topic".equals(request.topic()))
                .map(
                        request -> {
                            try {
                                return mapper.readValue(request.body(), V1RunEvent.class)
                                        .eventType();
                            } catch (Exception exception) {
                                throw new AssertionError(exception);
                            }
                        })
                .toList();
    }

    private JsonNode completed() throws Exception {
        return published.stream()
                .filter(request -> "event-topic".equals(request.topic()))
                .map(
                        request -> {
                            try {
                                return mapper.readTree(request.body());
                            } catch (Exception exception) {
                                throw new AssertionError(exception);
                            }
                        })
                .filter(node -> "run.completed".equals(node.path("event_type").asText()))
                .findFirst()
                .orElseThrow();
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
