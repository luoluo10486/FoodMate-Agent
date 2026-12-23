package com.foodmate.application.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.runtime.engine.RuntimeModelNodeService;
import com.foodmate.application.runtime.engine.RuntimeStateMachine;
import com.foodmate.application.runtime.model.DeterministicChatModelPort;
import com.foodmate.application.runtime.model.ModelBudgetGuard;
import com.foodmate.application.runtime.port.out.ChatModelPort;
import com.foodmate.application.runtime.port.out.MessagePublisherPort;
import com.foodmate.application.runtime.port.out.ModelProviderException;
import com.foodmate.application.runtime.port.out.ModelUsage;
import com.foodmate.application.runtime.service.ModelGovernanceService;
import com.foodmate.application.runtime.service.ModelInvocationService;
import com.foodmate.application.runtime.service.impl.JavaRuntimeCommandServiceImpl;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1RunEvent;
import com.foodmate.shared.runtime.V1SkipCommand;
import com.foodmate.shared.runtime.V1ToolProposal;
import com.foodmate.shared.runtime.V1ToolResult;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
    void permissionAloneDoesNotWriteAndMissingAmountPausesBeforeCallingTools() throws Exception {
        ObjectNode body = mapper.valueToTree(command("早餐吃了燕麦", null));
        ObjectNode auth = (ObjectNode) body.path("authorized_context");
        auth.put("food_log_writer_authorized", true).put("meal_plan_writer_authorized", true);
        assertEquals(
                "completed",
                service.dispatch(mapper.treeToValue(body, V1RunCommand.class)).status());
        body.put("run_id", "1002");
        auth.putObject("food_log_writer_request").put("clarification_question", "吃了多少克？");
        assertEquals(
                "waiting_user",
                service.dispatch(mapper.treeToValue(body, V1RunCommand.class)).status());
        assertEquals(
                "吃了多少克？",
                mapper.readTree(published.getLast().body())
                        .at("/payload/clarification_question")
                        .asText());
        assertTrue(
                published.stream().noneMatch(message -> "proposal-topic".equals(message.topic())));
    }

    @Test
    void forwardsTheGatewayPreviewAndWaitsForExplicitApproval() throws Exception {
        ObjectNode body = mapper.valueToTree(command("早餐吃了燕麦100克", null));
        ObjectNode auth = (ObjectNode) body.path("authorized_context");
        var input =
                auth.put("food_log_writer_authorized", true)
                        .putObject("food_log_writer_request")
                        .putObject("input")
                        .put("meal_type", "breakfast");
        input.putArray("items").addObject().put("name", "燕麦").put("amount", 100).put("unit", "g");
        assertEquals(
                "waiting_result",
                service.dispatch(mapper.treeToValue(body, V1RunCommand.class)).status());
        var proposal = proposal();
        assertEquals(input, proposal.input());
        var preview = input.deepCopy().put("resource_type", "food_log").put("operation", "create");
        var result =
                new V1ToolResult(
                        "v1",
                        proposal.proposalId(),
                        proposal.requestHash(),
                        proposal.runId(),
                        proposal.payload().invocationId(),
                        "confirmation_required",
                        "TOOL_CONFIRMATION_REQUIRED",
                        List.of(preview),
                        null,
                        proposal.toolName(),
                        "42",
                        proposal.taskId(),
                        false);
        assertEquals("waiting_confirmation", service.applyToolResult(result).status());
        var event = mapper.readTree(published.getLast().body()).path("payload");
        assertEquals("42", event.path("approval_request_id").asText());
        assertEquals(preview, event.path("details"));
        assertEquals("direct", event.path("execution_mode").asText());
    }

    @Test
    void dailyCaloriesRemainReadOnlyAndReportUnmatchedItems() throws Exception {
        ObjectNode body = mapper.valueToTree(command("今天一共摄入多少热量？", null));
        ObjectNode auth = (ObjectNode) body.path("authorized_context");
        auth.put("food_log_writer_authorized", true)
                .putObject("sql_read_request")
                .put("statement", "SELECT 1")
                .put("requires_confirmation", false);
        assertEquals(
                "waiting_result",
                service.dispatch(mapper.treeToValue(body, V1RunCommand.class)).status());
        var proposal = proposal();
        assertEquals("database_query", proposal.toolName());
        assertEquals("sql_read", proposal.proposalType());
        var row =
                mapper.createObjectNode()
                        .put("calories_kcal", 320)
                        .put("item_count", 3)
                        .put("matched_count", 2);
        var result =
                new V1ToolResult(
                        "v1",
                        proposal.proposalId(),
                        proposal.requestHash(),
                        proposal.runId(),
                        proposal.payload().invocationId(),
                        "succeeded",
                        null,
                        List.of(row),
                        "1",
                        proposal.toolName(),
                        null,
                        proposal.taskId(),
                        false);
        assertEquals("completed", service.applyToolResult(result).status());
        String answer = mapper.readTree(published.getLast().body()).at("/payload/answer").asText();
        assertTrue(answer.contains("320 千卡"));
        assertTrue(answer.contains("1 项未匹配"));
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
                        "run.answer_stream",
                        "run.completed"),
                eventTypes());
        assertEquals("计算结果：22.0", completed().path("payload").path("answer").asText());
        assertEquals("计算结果：22.0", eventPayload("run.answer_stream").path("text").asText());
        JsonNode eval = eventPayload("run.eval_decided");
        assertTrue(eval.path("latency_ms").isIntegralNumber());
        assertEquals("prompt-v1", eval.path("prompt_version").asText());
        assertEquals("foodmate-eval-rubric-v1", eval.path("rubric_version").asText());
        assertEquals(
                eval.path("eval_id").asText(),
                completed().path("payload").path("eval_id").asText());
    }

    @Test
    void answerChunksRespectUtf8ByteLimitWithoutSplittingCodePoints() {
        List<String> chunks = RuntimeStateMachine.splitAnswer("营养".repeat(10), 8);

        assertTrue(
                chunks.stream()
                        .allMatch(chunk -> chunk.getBytes(StandardCharsets.UTF_8).length <= 8));
        assertEquals("营养", chunks.getFirst());
        assertEquals("营养", chunks.getLast());
        assertEquals("营养".repeat(10), String.join("", chunks));
    }

    @Test
    void answerStreamConfigurationRejectsUnsafeValues() {
        assertThrows(
                IllegalArgumentException.class, () -> RuntimeStateMachine.splitAnswer("answer", 3));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new RuntimeStateMachine(
                                provider(null),
                                provider(null),
                                "event-topic",
                                "proposal-topic",
                                null,
                                false,
                                2048,
                                -1));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new RuntimeStateMachine(
                                provider(null),
                                provider(null),
                                "event-topic",
                                "proposal-topic",
                                null,
                                false,
                                2048,
                                150,
                                " "));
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

    @ParameterizedTest
    @ValueSource(strings = {"completed", "rejected", "query_failed"})
    void mealWorkflowContinuesOnlyAfterSavedResult(String outcome) throws Exception {
        ObjectNode body = mapper.valueToTree(command("记录早餐燕麦100克，再查询今天摄入，再推荐晚餐", null));
        ObjectNode auth = (ObjectNode) body.path("authorized_context");
        auth.put("food_log_writer_authorized", true);
        auth.putObject("sql_read_request").put("statement", "SELECT 1");
        auth.putObject("food_log_writer_request")
                .put("recommend_dinner", true)
                .put("daily_target_kcal", 1800)
                .putObject("input")
                .put("meal_type", "breakfast");

        var initial = mapper.treeToValue(body, V1RunCommand.class);
        assertEquals("waiting_result", service.dispatch(initial).status());
        var preview = proposal();
        var details =
                mapper.createObjectNode()
                        .put("resource_type", "food_log")
                        .put("operation", "create")
                        .put("nutrition_preview_key", "preview-42");
        var previewResult = workflowResult(preview, "confirmation_required", details, "42");
        assertEquals("waiting_confirmation", service.applyToolResult(previewResult).status());
        assertEquals(1, proposals().size());
        assertEquals(
                "resume",
                mapper.readTree(published.getLast().body()).at("/payload/execution_mode").asText());

        ObjectNode replay = mapper.valueToTree(preview);
        replay.put("confirmation_ref", "42");
        ((ObjectNode) replay.path("input")).put("nutrition_preview_key", "preview-42");
        JsonNode plan =
                published.stream()
                        .filter(row -> row.body().contains("\"event_type\":\"run.tasks_planned\""))
                        .map(row -> readEvent(row.body()).path("payload"))
                        .findFirst()
                        .orElseThrow();

        body.put("dispatch_id", "dsp_recovered").put("attempt", 2);
        ObjectNode recovery =
                body.putObject("recovery_context")
                        .put("previous_dispatch_id", initial.dispatchId())
                        .put("previous_attempt", 1)
                        .put("checkpoint_version", 1)
                        .put("budget_revision", 1);
        recovery.set("task_plan", plan);
        recovery.putArray("completed_tool_results").add(mapper.valueToTree(previewResult));
        if ("rejected".equals(outcome)) {
            recovery.putArray("rejected_approval_request_ids").add("42");
            assertEquals(
                    "completed",
                    service.dispatch(mapper.treeToValue(body, V1RunCommand.class)).status());
            assertEquals(1, proposals().size());
            var rejected = readEvent(published.getLast().body()).path("payload");
            assertEquals(3, rejected.at("/task_summary/skipped").asInt());
            assertEquals(0, rejected.at("/task_summary/failed").asInt());
            assertEquals("partial", rejected.path("result_type").asText());
            assertTrue(rejected.path("answer").asText().contains("已取消保存"));
            return;
        }
        recovery.putArray("confirmed_approval_request_ids").add("42");
        recovery.putArray("confirmed_tool_proposals").add(replay);
        assertEquals(
                "waiting_result",
                service.dispatch(mapper.treeToValue(body, V1RunCommand.class)).status());
        var write = proposals().get(1);
        assertEquals(preview.proposalId() + "_confirmed", write.proposalId());
        assertEquals(preview.payload().idempotencyKey(), write.payload().idempotencyKey());
        assertEquals("preview-42", write.input().path("nutrition_preview_key").asText());
        assertEquals(
                "waiting_result",
                service.applyToolResult(
                                workflowResult(
                                        write,
                                        "success",
                                        mapper.createObjectNode().put("food_log_id", "101"),
                                        null))
                        .status());
        var query = proposals().get(2);
        assertEquals("database_query", query.toolName());
        if ("query_failed".equals(outcome)) {
            assertEquals(
                    "completed",
                    service.applyToolResult(
                                    workflowResult(
                                            query, "failed", mapper.createObjectNode(), null))
                            .status());
            assertEquals(3, proposals().size());
            var partial = readEvent(published.getLast().body()).path("payload");
            assertEquals("101", partial.path("food_log_id").asText());
            assertEquals("partial", partial.path("result_type").asText());
            assertTrue(partial.path("retry_daily_query").asBoolean());
            return;
        }
        assertEquals(
                "waiting_result",
                service.applyToolResult(
                                workflowResult(
                                        query,
                                        "succeeded",
                                        mapper.createObjectNode()
                                                .put("calories_kcal", 320)
                                                .put("item_count", 2)
                                                .put("matched_count", 2),
                                        null))
                        .status());
        var search = proposals().get(3);
        assertEquals("knowledge_search", search.toolName());
        assertEquals(
                "completed",
                service.applyToolResult(
                                workflowResult(
                                        search,
                                        "succeeded",
                                        mapper.createObjectNode().put("citation_id", "citation-1"),
                                        null))
                        .status());
        var completed = readEvent(published.getLast().body()).path("payload");
        assertEquals("101", completed.path("food_log_id").asText());
        assertEquals(3, completed.at("/task_summary/completed").asInt());
        assertTrue(completed.path("answer").asText().contains("320 千卡"));
        assertTrue(completed.path("answer").asText().contains("晚餐"));
        assertTrue(completed.path("answer").asText().contains("1480 千卡"));
    }

    private JsonNode readEvent(String body) {
        try {
            return mapper.readTree(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new AssertionError(error);
        }
    }

    private V1ToolResult workflowResult(
            V1ToolProposal proposal, String status, JsonNode row, String approval) {
        return new V1ToolResult(
                "v1",
                proposal.proposalId(),
                proposal.requestHash(),
                proposal.runId(),
                proposal.payload().invocationId(),
                status,
                null,
                List.of(row),
                null,
                proposal.toolName(),
                approval,
                proposal.taskId(),
                false);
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
        V1RunCommand command =
                withModelSnapshot(command("20 * 1.1", calculatorRequest("20 * 1.1")));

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
        assertEquals("prompt-v1", usage.path("payload").path("prompt_version").asText());
        assertEquals("route-v1", usage.path("payload").path("route_version").asText());
        assertEquals("price-v1", usage.path("payload").path("price_version").asText());
        assertEquals("stub-chat-v1", usage.path("payload").path("model_name").asText());
        assertTrue(!usage.path("payload").has("prompt"));
        assertEquals("已完成请求处理。", completed().path("payload").path("answer").asText());
    }

    @Test
    void modelNodeUsesBudgetSnapshotAsIndependentDeadline() {
        CapturingChatModelPort port = new CapturingChatModelPort(false);
        ModelInvocationService models = modelService(port);
        RuntimeModelNodeService nodes = new RuntimeModelNodeService(models);
        V1RunCommand command = command("hello", null, 1);

        RuntimeModelNodeService.ModelResult<String> result =
                nodes.compose(command, "fallback", List.of(), ModelBudgetGuard.Totals.empty());

        assertEquals("ok", result.value());
        ChatModelPort.ChatRequest request = port.requests.getFirst();
        assertTrue(request.timeout().compareTo(Duration.ofSeconds(1)) <= 0);
        assertTrue(request.deadlineAt().isBefore(command.deadlineAt()));
    }

    @Test
    void modelNodeTimeoutPublishesFailureUsageBeforeRunFailure() throws Exception {
        CapturingChatModelPort port = new CapturingChatModelPort(true);
        ModelInvocationService models = modelService(port);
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

        assertEquals(
                "failed", modeled.dispatch(withModelSnapshot(command("hello", null, 1))).status());
        assertEquals(List.of("run.accepted", "run.model_usage", "run.failed"), eventTypes());
        JsonNode usage = eventPayload("run.model_usage");
        assertEquals("timeout", usage.path("status").asText());
        assertEquals("MODEL_TIMEOUT", usage.path("error_code").asText());
        assertEquals("prompt-v1", usage.path("prompt_version").asText());
        assertEquals("route-v1", usage.path("route_version").asText());
        assertEquals("price-v1", usage.path("price_version").asText());
        assertEquals("stub-chat-v1", usage.path("model_name").asText());
        assertTrue(usage.path("cost").path("amount").isNull());
        assertTrue(usage.path("cost").path("currency").isNull());
        JsonNode failed = eventPayload("run.failed");
        assertEquals("MODEL_TIMEOUT", failed.path("error_code").asText());
        assertFalse(failed.path("retryable").asBoolean());
    }

    @Test
    void retryableModelProviderFailurePublishesRetryableRunFailure() throws Exception {
        CapturingChatModelPort port =
                new CapturingChatModelPort(true, "MODEL_PROVIDER_UNAVAILABLE", true);
        ModelInvocationService models = modelService(port);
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

        assertEquals(
                "failed", modeled.dispatch(withModelSnapshot(command("hello", null, 1))).status());
        assertEquals(List.of("run.accepted", "run.model_usage", "run.failed"), eventTypes());
        JsonNode usage = eventPayload("run.model_usage");
        assertEquals("failed", usage.path("status").asText());
        assertEquals("prompt-v1", usage.path("prompt_version").asText());
        assertEquals("route-v1", usage.path("route_version").asText());
        assertEquals("price-v1", usage.path("price_version").asText());
        assertEquals("stub-chat-v1", usage.path("model_name").asText());
        assertTrue(eventPayload("run.failed").path("retryable").asBoolean());
    }

    private V1RunCommand command(String content, JsonNode calculatorRequest) {
        return command(content, calculatorRequest, null, 30);
    }

    private V1RunCommand command(
            String content,
            JsonNode calculatorRequest,
            V1RunCommand.RecoveryContext recoveryContext) {
        return command(content, calculatorRequest, recoveryContext, 30);
    }

    private V1RunCommand command(
            String content, JsonNode calculatorRequest, int nodeTimeoutSeconds) {
        return command(content, calculatorRequest, null, nodeTimeoutSeconds);
    }

    private V1RunCommand command(
            String content,
            JsonNode calculatorRequest,
            V1RunCommand.RecoveryContext recoveryContext,
            int nodeTimeoutSeconds) {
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
                                nodeTimeoutSeconds,
                                900,
                                1,
                                "fixture-v1")),
                recoveryContext);
    }

    private ModelInvocationService modelService(CapturingChatModelPort port) {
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
        return new ModelInvocationService(governance, List.of(port), List.of());
    }

    private V1RunCommand withModelSnapshot(V1RunCommand command) {
        V1RunCommand.RuntimeOptions options = command.runtimeOptions();
        return new V1RunCommand(
                command.schemaVersion(),
                command.runId(),
                command.dispatchId(),
                command.attempt(),
                command.requestId(),
                command.traceId(),
                command.requestHash(),
                command.deadlineAt(),
                command.message(),
                command.authorizedContext(),
                new V1RunCommand.RuntimeOptions(
                        options.promptSetVersion(),
                        options.maxSteps(),
                        options.streamAnswer(),
                        options.budgetSnapshot(),
                        new V1RunCommand.ModelSnapshot(
                                "agent_run",
                                "chat",
                                "route-v1",
                                "deterministic",
                                "stub-chat-v1",
                                null,
                                null,
                                "price-v1",
                                BigDecimal.ZERO,
                                BigDecimal.ZERO,
                                "budget-v1",
                                1000)),
                command.recoveryContext());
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

    private static final class CapturingChatModelPort implements ChatModelPort {
        private final boolean fail;
        private final String failureCode;
        private final boolean failureRetryable;
        private final List<ChatRequest> requests = new ArrayList<>();

        private CapturingChatModelPort(boolean fail) {
            this(fail, "MODEL_TIMEOUT", false);
        }

        private CapturingChatModelPort(boolean fail, String failureCode, boolean failureRetryable) {
            this.fail = fail;
            this.failureCode = failureCode;
            this.failureRetryable = failureRetryable;
        }

        @Override
        public boolean supports(String providerCode) {
            return "deterministic".equals(providerCode);
        }

        @Override
        public ChatResponse complete(ChatRequest request) {
            requests.add(request);
            if (fail)
                throw new ModelProviderException(failureCode, "model failed", failureRetryable);
            return new ChatResponse(
                    "{\"answer\":\"ok\"}", new ModelUsage(1, 1, 0), "test-provider-request");
        }
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
