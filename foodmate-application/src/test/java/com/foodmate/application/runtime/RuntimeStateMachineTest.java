package com.foodmate.application.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.runtime.model.DeterministicChatModelPort;
import com.foodmate.application.runtime.port.out.MessagePublisherPort;
import com.foodmate.application.runtime.service.ModelGovernanceService;
import com.foodmate.application.runtime.service.ModelInvocationService;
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
    void generatedEventIdsFitDatabaseColumnAndRemainStableOnRedelivery() throws Exception {
        var command = command("20 * 1.1", calculatorRequest("20 * 1.1"));

        assertEquals("waiting_result", service.dispatch(command).status());
        List<String> originalIds = eventIds();

        assertTrue(originalIds.stream().allMatch(eventId -> eventId.length() <= 64));
        assertEquals(originalIds.size(), originalIds.stream().distinct().count());

        assertEquals("waiting_result", service.dispatch(command).status());
        List<String> allIds = eventIds();
        assertEquals(originalIds, allIds.subList(originalIds.size(), allIds.size()));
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

    @Test
    void recoveryPlanResumesTasksInDependencyOrder() throws Exception {
        JsonNode taskPlan =
                mapper.createObjectNode()
                        .put("task_plan_version", "task-plan-v1")
                        .set(
                                "tasks",
                                mapper.createArrayNode()
                                        .add(task("task-1", 1, "calculation", List.of(), "pending"))
                                        .add(
                                                task(
                                                        "task-2",
                                                        2,
                                                        "analysis",
                                                        List.of("task-1"),
                                                        "pending")));
        V1RunCommand command =
                command(
                        "恢复多任务",
                        calculatorRequest("20 * 1.1"),
                        new V1RunCommand.RecoveryContext(
                                "dispatch-old",
                                1,
                                4,
                                "sha256:checkpoint",
                                1,
                                List.of(),
                                List.of(),
                                taskPlan,
                                List.of(),
                                List.of(),
                                List.of(),
                                new V1RunCommand.ModelTotals(3, 99, new BigDecimal("0.12"))));

        assertEquals("waiting_result", service.dispatch(command).status());
        assertEquals(
                3,
                eventPayload("run.checkpoint_saved")
                        .path("model_totals")
                        .path("model_calls")
                        .asInt());
        assertEquals(
                99,
                eventPayload("run.checkpoint_saved")
                        .path("model_totals")
                        .path("total_tokens")
                        .asInt());
        V1ToolProposal first = proposals().getFirst();
        assertEquals("task-1", first.taskId());

        assertEquals("waiting_result", service.applyToolResult(success(first)).status());
        assertEquals(2, proposals().size());
        V1ToolProposal second = proposals().get(1);
        assertEquals("task-2", second.taskId());
        assertEquals("database_query", second.toolName());

        assertEquals("completed", service.applyToolResult(success(second)).status());
        assertEquals(
                List.of("task-1", "task-2"),
                published.stream()
                        .filter(request -> "proposal-topic".equals(request.topic()))
                        .map(
                                request -> {
                                    try {
                                        return mapper.readValue(
                                                        request.body(), V1ToolProposal.class)
                                                .taskId();
                                    } catch (Exception exception) {
                                        throw new AssertionError(exception);
                                    }
                                })
                        .toList());
    }

    @Test
    void recoveryConfirmedProposalIsReplayedOnNewDispatch() throws Exception {
        JsonNode taskPlan =
                mapper.createObjectNode()
                        .put("task_plan_version", "task-plan-v1")
                        .set(
                                "tasks",
                                mapper.createArrayNode()
                                        .add(
                                                task(
                                                                "task-1",
                                                                1,
                                                                "record",
                                                                List.of(),
                                                                "waiting_confirmation")
                                                        .set(
                                                                "preview",
                                                                mapper.createObjectNode()
                                                                        .put(
                                                                                "confirmation_ref",
                                                                                "approval-1"))));
        V1ToolProposal original =
                new V1ToolProposal(
                        "v1",
                        "proposal-confirmed",
                        "sha256:old-request",
                        "1001",
                        "tool",
                        true,
                        "food_log_writer",
                        "approval-1",
                        mapper.createObjectNode().put("food_name", "apple"),
                        new V1ToolProposal.Payload("", "food-log-1", "food-log-1"),
                        "dispatch-old",
                        1,
                        "task-1");
        V1RunCommand command =
                command(
                        "记录苹果",
                        null,
                        new V1RunCommand.RecoveryContext(
                                "dispatch-old",
                                1,
                                4,
                                "sha256:checkpoint",
                                1,
                                List.of(),
                                List.of(),
                                taskPlan,
                                List.of("approval-1"),
                                List.of(),
                                List.of(mapper.valueToTree(original))));

        assertEquals("waiting_result", service.dispatch(command).status());
        V1ToolProposal replayed = proposals().getFirst();
        assertEquals("proposal-confirmed", replayed.proposalId());
        assertEquals(command.dispatchId(), replayed.dispatchId());
        assertEquals("sha256:old-request", replayed.requestHash());
        assertEquals(false, replayed.requiresConfirmation());
        assertEquals("completed", service.applyToolResult(success(replayed)).status());
    }

    @Test
    void recoveryRejectedConfirmationFailsOnlyTheRejectedTask() throws Exception {
        JsonNode taskPlan =
                mapper.createObjectNode()
                        .put("task_plan_version", "task-plan-v1")
                        .set(
                                "tasks",
                                mapper.createArrayNode()
                                        .add(
                                                task(
                                                                "task-1",
                                                                1,
                                                                "record",
                                                                List.of(),
                                                                "waiting_confirmation")
                                                        .set(
                                                                "preview",
                                                                mapper.createObjectNode()
                                                                        .put(
                                                                                "confirmation_ref",
                                                                                "approval-1"))));
        V1RunCommand command =
                command(
                        "记录苹果",
                        null,
                        new V1RunCommand.RecoveryContext(
                                "dispatch-old",
                                1,
                                4,
                                "sha256:checkpoint",
                                1,
                                List.of(),
                                List.of(),
                                taskPlan,
                                List.of(),
                                List.of("approval-1"),
                                List.of()));

        assertEquals("completed", service.dispatch(command).status());
        assertTrue(eventTypes().contains("run.task_failed"));
        assertEquals("failed", completed().path("payload").path("result_type").asText());
    }

    @Test
    void enabledModelNodesPublishUsageAndKeepValidatedDeterministicFallback() throws Exception {
        ModelGovernanceService governance =
                new ModelGovernanceService(
                        null,
                        "deterministic",
                        "stub-chat-v1",
                        "route-v1",
                        "price-v1",
                        "budget-v1",
                        1000,
                        new BigDecimal("0.50"),
                        8,
                        1,
                        1000,
                        BigDecimal.ZERO,
                        BigDecimal.ZERO);
        ModelInvocationService models =
                new ModelInvocationService(
                        governance, List.of(new DeterministicChatModelPort()), List.of());
        MessagePublisherPort publisher = mock(MessagePublisherPort.class);
        when(publisher.publish(any()))
                .thenAnswer(
                        invocation -> {
                            published.add(invocation.getArgument(0));
                            return new MessagePublisherPort.PublishResult("message-1");
                        });
        JavaRuntimeCommandServiceImpl modeled =
                new JavaRuntimeCommandServiceImpl(
                        provider(publisher),
                        provider(null),
                        "event-topic",
                        "proposal-topic",
                        provider(models),
                        true);
        V1RunCommand command = command("20 * 1.1", calculatorRequest("20 * 1.1"));

        assertEquals("waiting_result", modeled.dispatch(command).status());
        V1ToolProposal proposal = proposals().getFirst();
        assertEquals("completed", modeled.applyToolResult(success(proposal)).status());
        assertEquals(3, eventTypes().stream().filter("run.model_usage"::equals).count());
        JsonNode usage =
                published.stream()
                        .filter(request -> "event-topic".equals(request.topic()))
                        .map(
                                request -> {
                                    try {
                                        return mapper.readTree(request.body());
                                    } catch (Exception exception) {
                                        throw new AssertionError(exception);
                                    }
                                })
                        .filter(node -> "run.model_usage".equals(node.path("event_type").asText()))
                        .findFirst()
                        .orElseThrow();
        assertEquals("planner", usage.path("payload").path("node").asText());
        assertTrue(!usage.path("payload").has("prompt"));
        assertEquals("已完成请求处理。", completed().path("payload").path("answer").asText());
    }

    private V1RunCommand command(String content, JsonNode calculatorRequest) {
        return command(content, calculatorRequest, null);
    }

    private V1RunCommand command(
            String content,
            JsonNode calculatorRequest,
            V1RunCommand.RecoveryContext recoveryContext) {
        return new V1RunCommand(
                "v1",
                "1001",
                "dsp_0123456789abcdef0123456789abcdef",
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
                recoveryContext);
    }

    private ObjectNode task(
            String taskId, int sourceOrder, String intent, List<String> dependsOn, String status) {
        ObjectNode task =
                mapper.createObjectNode()
                        .put("task_id", taskId)
                        .put("source_order", sourceOrder)
                        .put("task_text", intent)
                        .put("intent", intent)
                        .put("confidence", 1.0)
                        .put("risk_level", "low")
                        .put("status", status);
        task.set("entities", mapper.createObjectNode());
        task.set("missing_slots", mapper.createArrayNode());
        task.set("depends_on", mapper.valueToTree(dependsOn));
        return task;
    }

    private JsonNode calculatorRequest(String expression) {
        return mapper.createObjectNode()
                .put("expression", expression)
                .put("invocation_id", "calc-1");
    }

    private V1ToolProposal proposal() throws Exception {
        return proposals().getFirst();
    }

    private List<V1ToolProposal> proposals() {
        for (MessagePublisherPort.PublishRequest request : published) {
            if (!"proposal-topic".equals(request.topic())) continue;
            try {
                return published.stream()
                        .filter(item -> "proposal-topic".equals(item.topic()))
                        .map(
                                item -> {
                                    try {
                                        return mapper.readValue(item.body(), V1ToolProposal.class);
                                    } catch (Exception exception) {
                                        throw new AssertionError(exception);
                                    }
                                })
                        .toList();
            } catch (AssertionError error) {
                throw error;
            }
        }
        throw new AssertionError("proposal was not published");
    }

    private V1ToolResult success(V1ToolProposal proposal) {
        return new V1ToolResult(
                "v1",
                proposal.proposalId(),
                proposal.requestHash(),
                proposal.runId(),
                proposal.payload().invocationId(),
                "succeeded",
                null,
                List.of(),
                null,
                proposal.toolName(),
                null,
                proposal.taskId(),
                true);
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

    private List<String> eventIds() throws Exception {
        return published.stream()
                .filter(request -> "event-topic".equals(request.topic()))
                .map(
                        request -> {
                            try {
                                return mapper.readValue(request.body(), V1RunEvent.class).eventId();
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

    private JsonNode eventPayload(String eventType) throws Exception {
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
                .filter(node -> eventType.equals(node.path("event_type").asText()))
                .map(node -> node.path("payload"))
                .findFirst()
                .orElseThrow();
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
