package com.foodmate.application.runtime.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.runtime.messaging.MessageProperties;
import com.foodmate.application.runtime.model.ModelBudgetGuard;
import com.foodmate.application.runtime.port.out.MessagePublisherPort;
import com.foodmate.application.runtime.port.out.ModelUsage;
import com.foodmate.application.runtime.service.JavaRuntimeCommandService;
import com.foodmate.application.runtime.service.ModelInvocationService;
import com.foodmate.application.runtime.service.V1RuntimeEventService;
import com.foodmate.shared.runtime.RuntimeException;
import com.foodmate.shared.runtime.V1CancelCommand;
import com.foodmate.shared.runtime.V1IntentTask;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1RunEvent;
import com.foodmate.shared.runtime.V1SkipCommand;
import com.foodmate.shared.runtime.V1ToolProposal;
import com.foodmate.shared.runtime.V1ToolResult;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Java Runtime 的固定状态机。
 *
 * <p>路由和任务计划只来自确定性节点；工具结果通过 {@link #applyToolResult(V1ToolResult)} 回到同一个 dispatch，上下文不把业务写入和权限判断下沉到
 * Runtime。
 */
public final class RuntimeStateMachine {
    private static final String SCHEMA_VERSION = "v1";
    private static final String SIMPLE_ANSWER = "已收到请求，Java Runtime 已完成基础处理。";
    private static final int DEFAULT_STREAM_CHUNK_MAX_BYTES = 2048;
    private static final long DEFAULT_STREAM_CHUNK_INTERVAL_MS = 150;
    private static final int MIN_STREAM_CHUNK_MAX_BYTES = 4;
    private static final int MAX_STREAM_CHUNK_MAX_BYTES = 262_144;
    private static final long MAX_STREAM_CHUNK_INTERVAL_MS = 10_000;
    private static final String DEFAULT_EVAL_RUBRIC_VERSION = "foodmate-eval-rubric-v1";

    private final MessagePublisherPort publisher;
    private final V1RuntimeEventService eventService;
    private final String eventTopic;
    private final String proposalTopic;
    private final ObjectMapper mapper;
    private final int streamChunkMaxBytes;
    private final long streamChunkIntervalMs;
    private final String evalRubricVersion;
    private final RouterNode router = new RouterNode();
    private final PlannerNode planner = new PlannerNode();
    private final ContextAssemblerNode contextAssembler = new ContextAssemblerNode();
    private final ExecutionNode execution = new ExecutionNode();
    private final ComposerNode composer = new ComposerNode();
    private final RuntimeModelNodeService modelNodes;
    private final ConcurrentMap<String, RuntimeExecutionContext> contexts =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<String, V1ToolResult> processedResults = new ConcurrentHashMap<>();

    public RuntimeStateMachine(
            ObjectProvider<MessagePublisherPort> publisherProvider,
            ObjectProvider<V1RuntimeEventService> eventProvider,
            String eventTopic,
            String proposalTopic) {
        this(
                publisherProvider,
                eventProvider,
                eventTopic,
                proposalTopic,
                null,
                false,
                DEFAULT_STREAM_CHUNK_MAX_BYTES,
                DEFAULT_STREAM_CHUNK_INTERVAL_MS,
                DEFAULT_EVAL_RUBRIC_VERSION);
    }

    public RuntimeStateMachine(
            ObjectProvider<MessagePublisherPort> publisherProvider,
            ObjectProvider<V1RuntimeEventService> eventProvider,
            String eventTopic,
            String proposalTopic,
            ObjectProvider<ModelInvocationService> modelProvider,
            boolean modelEnabled) {
        this(
                publisherProvider,
                eventProvider,
                eventTopic,
                proposalTopic,
                modelProvider,
                modelEnabled,
                DEFAULT_STREAM_CHUNK_MAX_BYTES,
                DEFAULT_STREAM_CHUNK_INTERVAL_MS,
                DEFAULT_EVAL_RUBRIC_VERSION);
    }

    public RuntimeStateMachine(
            ObjectProvider<MessagePublisherPort> publisherProvider,
            ObjectProvider<V1RuntimeEventService> eventProvider,
            String eventTopic,
            String proposalTopic,
            ObjectProvider<ModelInvocationService> modelProvider,
            boolean modelEnabled,
            int streamChunkMaxBytes,
            long streamChunkIntervalMs) {
        this(
                publisherProvider,
                eventProvider,
                eventTopic,
                proposalTopic,
                modelProvider,
                modelEnabled,
                streamChunkMaxBytes,
                streamChunkIntervalMs,
                DEFAULT_EVAL_RUBRIC_VERSION);
    }

    public RuntimeStateMachine(
            ObjectProvider<MessagePublisherPort> publisherProvider,
            ObjectProvider<V1RuntimeEventService> eventProvider,
            String eventTopic,
            String proposalTopic,
            ObjectProvider<ModelInvocationService> modelProvider,
            boolean modelEnabled,
            int streamChunkMaxBytes,
            long streamChunkIntervalMs,
            String evalRubricVersion) {
        this.publisher = publisherProvider == null ? null : publisherProvider.getIfAvailable();
        this.eventService = eventProvider == null ? null : eventProvider.getIfAvailable();
        this.eventTopic = eventTopic;
        this.proposalTopic = proposalTopic;
        this.mapper = new ObjectMapper().findAndRegisterModules();
        validateStreamConfiguration(streamChunkMaxBytes, streamChunkIntervalMs);
        this.streamChunkMaxBytes = streamChunkMaxBytes;
        this.streamChunkIntervalMs = streamChunkIntervalMs;
        this.evalRubricVersion = requiredVersion(evalRubricVersion, "eval rubric version");
        ModelInvocationService models =
                modelEnabled && modelProvider != null ? modelProvider.getIfAvailable() : null;
        this.modelNodes = models == null ? null : new RuntimeModelNodeService(models);
    }

    /** 接收一条 RunCommand，执行到工具等待点或终态。 */
    public synchronized JavaRuntimeCommandService.Result dispatch(V1RunCommand command) {
        RuntimeExecutionContext context = new RuntimeExecutionContext(command);
        contexts.put(key(command.runId(), command.dispatchId()), context);
        emit(context, "run.accepted", object().put("status", "queued"));
        if (!Instant.now().isBefore(command.deadlineAt())) {
            emit(
                    context,
                    "run.failed",
                    object().put("code", "RUNTIME_DEADLINE_EXCEEDED").put("retryable", false));
            return finish(context, "failed");
        }

        router.execute(context);
        JsonNode writer = command.authorizedContext().foodLogWriterRequest();
        // 缺少份量时只发送追问。补充消息沿用已有的父子 Run 接续机制。
        if (!hasRecoveredPlan(command)
                && "record".equals(context.route().intent())
                && writer instanceof ObjectNode draft
                && draft.hasNonNull("clarification_question")) {
            emit(context, "run.routed", object().put("intent", "record"));
            emit(context, "run.clarification_requested", foodClarification(context, draft));
            return finish(context, "waiting_user");
        }
        planner.execute(context);
        restoreRecovery(context);
        try {
            applyModelPlan(context);
        } catch (RuntimeModelNodeService.NodeInvocationException failure) {
            return failModelNode(context, failure);
        }
        prepareTaskRoutes(context);
        if (context.tasks().isEmpty() && !context.route().requiresTool())
            return finishSimple(context);

        emit(context, "run.routed", routedPayload(context));
        emit(context, "run.tasks_planned", plannedPayload(context));
        emit(context, "run.context_assembled", contextAssembler.execute(context).value());
        return advance(context);
    }

    /** 将工具网关结果应用到等待中的 dispatch，并继续到终态。 */
    public synchronized JavaRuntimeCommandService.Result applyToolResult(V1ToolResult result) {
        validateResult(result);
        V1ToolResult old = processedResults.get(result.proposalId());
        if (old != null)
            return new JavaRuntimeCommandService.Result(result.runId(), "", 1, old.status());
        RuntimeExecutionContext context = findContext(result);
        if (context == null)
            throw new RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "tool result has no active dispatch");
        V1ToolProposal proposal = context.pendingProposal();
        if (proposal == null || !proposal.proposalId().equals(result.proposalId()))
            throw new RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "tool result proposal is not pending");
        if (!context.command().requestHash().equals(result.requestHash())
                && !proposal.requestHash().equals(result.requestHash()))
            throw new RuntimeException(
                    "RUNTIME_EVENT_IDEMPOTENCY_CONFLICT", "tool result hash conflicts");

        context.addResult(result);
        context.pendingProposal(null);
        String taskId = proposal.taskId();
        emit(
                context,
                "run.tool_finished",
                taskPayload(context, taskId)
                        .put("proposal_id", result.proposalId())
                        .put("invocation_id", result.invocationId())
                        .put("tool_name", result.toolName())
                        .put("status", result.status())
                        .put("error_code", result.errorCode() == null ? "" : result.errorCode()));
        if ("clarification_required".equals(result.status())
                && "food_log_writer".equals(proposal.toolName())
                && !result.rows().isEmpty()
                && result.rows().getFirst() instanceof ObjectNode clarification) {
            emit(
                    context,
                    "run.clarification_requested",
                    foodClarification(context, clarification).put("task_id", taskId));
            processedResults.put(result.proposalId(), result);
            return finish(context, "waiting_user");
        }
        if ("confirmation_required".equals(result.status()) && proposal.confirmationRef() == null) {
            context.taskState(taskId, "waiting_confirmation");
            emit(
                    context,
                    "run.task_waiting_confirmation",
                    taskPayload(context, taskId)
                            .put(
                                    "confirmation_ref",
                                    text(result.confirmationRef(), "confirmation_ref")));
            emit(context, "run.checkpoint_saved", checkpointPayload(context, taskId));
            ObjectNode confirmation =
                    object().put("reason", "TOOL_CONFIRMATION_REQUIRED")
                            .put("tool_name", proposal.toolName())
                            .put("approval_request_id", result.confirmationRef())
                            .put("task_id", taskId);
            // 只转发网关裁剪过的预览，原始提案还包含内部工具参数。
            if (!result.rows().isEmpty()) {
                JsonNode preview = result.rows().getFirst();
                confirmation.put("resource_type", preview.path("resource_type").asText());
                confirmation.put("operation", preview.path("operation").asText());
                confirmation.set("details", preview);
                if ("food_log_writer".equals(proposal.toolName())) {
                    String mode =
                            PlannerNode.isMealWorkflow(context.command())
                                    ? "resume"
                                    : context.tasks().size() == 1 ? "direct" : null;
                    if (mode != null) confirmation.put("execution_mode", mode);
                    if ("resume".equals(mode) && preview instanceof ObjectNode details)
                        confirmation.set("details", copyMealGoal(context, details.deepCopy()));
                }
            }
            emit(context, "run.clarification_requested", confirmation);
            if (confirmation.has("execution_mode")) {
                processedResults.put(result.proposalId(), result);
                return finish(context, "waiting_confirmation");
            }
            return result(context, "waiting_confirmation");
        }
        if (successful(result.status())) {
            context.taskState(taskId, "completed");
            emit(context, "run.task_completed", taskPayload(context, taskId));
        } else if ("skipped".equals(result.status())) {
            context.taskState(taskId, "skipped");
            emit(
                    context,
                    "run.task_skipped",
                    taskPayload(context, taskId)
                            .put(
                                    "error_code",
                                    result.errorCode() == null
                                            ? "TOOL_STEP_SKIPPED"
                                            : result.errorCode()));
        } else {
            context.taskState(taskId, "failed");
            emit(
                    context,
                    "run.task_failed",
                    taskPayload(context, taskId)
                            .put(
                                    "error_code",
                                    result.errorCode() == null
                                            ? "TOOL_EXECUTION_FAILED"
                                            : result.errorCode()));
        }
        processedResults.put(result.proposalId(), result);
        return advance(context);
    }

    /** 在工具等待或确认阶段跳过当前步骤。 */
    public synchronized JavaRuntimeCommandService.Result skip(V1SkipCommand command) {
        RuntimeExecutionContext context = contexts.get(key(command.runId(), command.dispatchId()));
        if (context == null || context.pendingProposal() == null)
            throw new RuntimeException("RUNTIME_STATE_CONFLICT", "no skippable tool is pending");
        V1ToolProposal proposal = context.pendingProposal();
        if (!proposal.proposalId().equals(command.proposalId())
                || !proposal.payload().invocationId().equals(command.invocationId())
                || !proposal.requestHash().equals(command.proposalRequestHash()))
            throw new RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "skip command does not match proposal");
        context.pendingProposal(null);
        String taskId = proposal.taskId();
        context.taskState(taskId, "skipped");
        emit(
                context,
                "run.task_skipped",
                taskPayload(context, taskId)
                        .put("error_code", "TOOL_STEP_SKIPPED")
                        .put("reason", command.reason()));
        return advance(context);
    }

    /** 取消当前 dispatch；事件序号从已有 Runtime 轨迹继续。 */
    public synchronized JavaRuntimeCommandService.Result cancel(V1CancelCommand command) {
        RuntimeExecutionContext context = contexts.get(key(command.runId(), command.dispatchId()));
        if (context == null) {
            V1RunCommand synthetic = syntheticCommand(command);
            context = new RuntimeExecutionContext(synthetic);
            if (eventService != null) {
                long lastSequence =
                        eventService.events(command.runId()).stream()
                                .filter(event -> command.dispatchId().equals(event.dispatchId()))
                                .mapToLong(V1RunEvent::eventSeq)
                                .max()
                                .orElse(0);
                for (long index = 0; index < lastSequence; index++) context.nextEventSequence();
            }
        }
        emit(context, "run.cancel_acknowledged", object().put("reason", command.reason()));
        emit(context, "run.cancelled", object().put("reason", command.reason()));
        contexts.remove(key(command.runId(), command.dispatchId()));
        return new JavaRuntimeCommandService.Result(
                command.runId(), command.dispatchId(), command.attempt(), "cancelled");
    }

    private ObjectNode foodClarification(RuntimeExecutionContext context, ObjectNode question) {
        ObjectNode payload = question.deepCopy().put("resource_type", "food_log");
        if (PlannerNode.isMealWorkflow(context.command())
                && payload.get("details") instanceof ObjectNode draft) copyMealGoal(context, draft);

        return payload;
    }

    private ObjectNode copyMealGoal(RuntimeExecutionContext context, ObjectNode draft) {
        draft.put("recommend_dinner", true);
        int target =
                context.command()
                        .authorizedContext()
                        .foodLogWriterRequest()
                        .path("daily_target_kcal")
                        .asInt();
        if (target > 0) draft.put("daily_target_kcal", target);
        return draft;
    }

    private void restoreRecovery(RuntimeExecutionContext context) {
        V1RunCommand.RecoveryContext recovery = context.command().recoveryContext();
        if (recovery == null) return;
        if (recovery.modelTotals() != null) {
            try {
                V1RunCommand.ModelTotals totals = recovery.modelTotals();
                context.modelTotals(
                        new ModelBudgetGuard.Totals(
                                totals.modelCalls(), totals.totalTokens(), totals.costCny()));
            } catch (IllegalArgumentException exception) {
                throw new RuntimeException(
                        "RECOVERY_CONTEXT_INVALID", "recovered model totals are invalid");
            }
        }
        JsonNode taskPlan = recovery.taskPlan();
        if (taskPlan != null && taskPlan.isObject()) {
            for (JsonNode rawTask : taskPlan.path("tasks")) {
                String taskId = rawTask.path("task_id").asText("");
                if (taskId.isBlank()) continue;
                String state = rawTask.path("status").asText("pending");
                if (Set.of(
                                "started",
                                "waiting_result",
                                "waiting_confirmation",
                                "completed",
                                "failed",
                                "skipped")
                        .contains(state)) context.taskState(taskId, state);
                String confirmationRef =
                        rawTask.path("preview").path("confirmation_ref").asText("");
                if (confirmationRef.isBlank())
                    confirmationRef = rawTask.path("confirmation_ref").asText("");
                context.confirmationRef(taskId, confirmationRef);
                if (recovery.rejectedApprovalRequestIds().contains(confirmationRef))
                    context.rejectTask(taskId);
            }
        }
        for (V1ToolResult result : recovery.completedToolResults()) {
            validateResult(result);
            if ("confirmation_required".equals(result.status())) {
                // 预览是等待点。恢复后只能由已确认提案执行，或由拒绝事实终止依赖任务。
                if (result.taskId() != null
                        && result.confirmationRef() != null
                        && !"completed".equals(context.taskState(result.taskId()))) {
                    context.taskState(result.taskId(), "waiting_confirmation");
                    context.confirmationRef(result.taskId(), result.confirmationRef());
                    if (recovery.rejectedApprovalRequestIds().contains(result.confirmationRef()))
                        context.rejectTask(result.taskId());
                }
                continue;
            }
            context.addResult(result);
            if (result.taskId() != null && !result.taskId().isBlank())
                context.taskState(result.taskId(), terminalState(result.status()));
        }
        for (JsonNode rawProposal : recovery.confirmedToolProposals()) {
            try {
                V1ToolProposal original = mapper.treeToValue(rawProposal, V1ToolProposal.class);
                String taskId = original.taskId();
                if (taskId == null || taskId.isBlank())
                    throw new IllegalArgumentException("confirmed proposal task is missing");
                if (!recovery.confirmedApprovalRequestIds().contains(original.confirmationRef()))
                    throw new IllegalArgumentException("confirmed proposal is not approved");
                context.recoveredProposal(
                        taskId,
                        PlannerNode.isMealWorkflow(context.command())
                                ? execution.confirmedMeal(context.command(), original)
                                : execution.replay(context.command(), original, taskId));
            } catch (JsonProcessingException | IllegalArgumentException exception) {
                throw new RuntimeException(
                        "RECOVERY_CONTEXT_INVALID", "confirmed tool proposal is invalid");
            }
        }
    }

    private void applyModelPlan(RuntimeExecutionContext context) {
        // 保留固定依赖关系，模型不得改写写入与查询的先后顺序。
        if (modelNodes == null
                || hasRecoveredPlan(context.command())
                || PlannerNode.isMealWorkflow(context.command())) return;
        RuntimeModelNodeService.ModelResult<List<V1IntentTask>> result =
                modelNodes.plan(context.command(), context.tasks(), context.modelTotals());
        context.modelTotals(result.invocation().totals());
        emitModelUsage(context, result.invocation(), "planner");
        if (!result.applied()) return;
        // 保留模型拆解普通问答的能力。涉及饮食读写时，任务必须与已解析的工具请求一致。
        var intents = result.value().stream().map(V1IntentTask::intent).toList();
        var original = context.tasks().stream().map(V1IntentTask::intent).toList();
        if (intents.equals(original)
                || (original.isEmpty() && intents.stream().allMatch("knowledge_qna"::equals)))
            context.replaceTasks(result.value());
    }

    private boolean hasRecoveredPlan(V1RunCommand command) {
        return command.recoveryContext() != null
                && command.recoveryContext().taskPlan() != null
                && command.recoveryContext().taskPlan().isObject();
    }

    private void prepareTaskRoutes(RuntimeExecutionContext context) {
        for (V1IntentTask task : context.tasks())
            context.routeForTask(task.taskId(), router.route(context.command(), task));
        if (!context.tasks().isEmpty()) {
            RouterNode.Route first = context.routeForTask(context.tasks().getFirst().taskId());
            if (first != null) context.route(first);
        }
    }

    private JavaRuntimeCommandService.Result advance(RuntimeExecutionContext context) {
        while (true) {
            String rejectedTask = rejectedTask(context);
            if (rejectedTask != null) {
                context.currentTaskId(rejectedTask);
                context.taskState(rejectedTask, "started");
                emit(context, "run.task_started", taskPayload(context, rejectedTask));
                // 用户拒绝写入后，记录和依赖任务均跳过，保留明确的取消原因。
                context.taskState(rejectedTask, "skipped");
                emit(
                        context,
                        "run.task_skipped",
                        taskPayload(context, rejectedTask)
                                .put("error_code", "TOOL_CONFIRMATION_REJECTED"));
                continue;
            }

            String waitingConfirmation = waitingConfirmationTask(context);
            if (waitingConfirmation != null) {
                String confirmationRef = context.confirmationRef(waitingConfirmation);
                if (confirmationRef == null || confirmationRef.isBlank()) {
                    context.taskState(waitingConfirmation, "failed");
                    emit(
                            context,
                            "run.task_failed",
                            taskPayload(context, waitingConfirmation)
                                    .put("error_code", "RECOVERY_CONFIRMATION_NOT_REPLAYABLE"));
                    continue;
                }
                emit(
                        context,
                        "run.task_waiting_confirmation",
                        taskPayload(context, waitingConfirmation)
                                .put("confirmation_ref", confirmationRef));
                emit(
                        context,
                        "run.checkpoint_saved",
                        checkpointPayload(context, waitingConfirmation));
                emit(
                        context,
                        "run.clarification_requested",
                        object().put("reason", "TOOL_CONFIRMATION_REQUIRED")
                                .put("approval_request_id", confirmationRef)
                                .put("task_id", waitingConfirmation));
                return result(context, "waiting_confirmation");
            }

            String taskId = nextReadyTask(context);
            if (taskId == null) {
                if (context.taskStates().values().stream()
                        .anyMatch(
                                state -> !Set.of("completed", "failed", "skipped").contains(state)))
                    throw new RuntimeException(
                            "RUNTIME_STATE_CONFLICT", "task dependencies cannot be scheduled");
                return finishCompleted(context);
            }
            if (dependencyFailed(context, taskId)) {
                context.taskState(taskId, "skipped");
                emit(
                        context,
                        "run.task_skipped",
                        taskPayload(context, taskId).put("error_code", "TASK_DEPENDENCY_FAILED"));
                continue;
            }

            context.currentTaskId(taskId);
            RouterNode.Route route = context.routeForTask(taskId);
            if (route == null)
                throw new RuntimeException("RUNTIME_STATE_CONFLICT", "task route missing");
            context.route(route);
            context.taskState(taskId, "started");
            emit(context, "run.task_started", taskPayload(context, taskId));
            if (!route.requiresTool()) {
                context.taskState(taskId, "completed");
                emit(context, "run.task_completed", taskPayload(context, taskId));
                continue;
            }

            V1ToolProposal proposal = context.recoveredProposal(taskId);
            if (proposal == null) proposal = execution.proposal(context, taskId, route);
            context.pendingProposal(proposal);
            emit(context, "run.checkpoint_saved", checkpointPayload(context, taskId));
            context.taskState(taskId, "waiting_result");
            emit(
                    context,
                    "run.task_waiting_result",
                    taskPayload(context, taskId)
                            .put("proposal_id", proposal.proposalId())
                            .put("invocation_id", proposal.payload().invocationId()));
            emit(
                    context,
                    "run.tool_started",
                    taskPayload(context, taskId)
                            .put("proposal_id", proposal.proposalId())
                            .put("invocation_id", proposal.payload().invocationId())
                            .put("tool_name", proposal.toolName()));
            publishProposal(proposal);
            return result(context, "waiting_result");
        }
    }

    private JavaRuntimeCommandService.Result finishCompleted(RuntimeExecutionContext context) {
        try {
            String answer = answer(context, null);
            ObjectNode evaluation = evalPayload(context);
            emit(context, "run.eval_decided", evaluation);
            if ("pass".equals(evaluation.path("eval_result").asText()))
                emitAnswerStream(context, answer);
            emit(context, "run.completed", completedPayload(context, null, answer));
            return finish(context, "completed");
        } catch (RuntimeModelNodeService.NodeInvocationException failure) {
            return failModelNode(context, failure);
        }
    }

    private String nextReadyTask(RuntimeExecutionContext context) {
        for (V1IntentTask task : context.tasks()) {
            String state = context.taskState(task.taskId());
            if (!("pending".equals(state)
                    || "waiting_result".equals(state)
                    || ("waiting_confirmation".equals(state)
                            && context.recoveredProposal(task.taskId()) != null))) continue;
            if (task.dependsOn().stream()
                    .allMatch(
                            dependency ->
                                    Set.of("completed", "failed", "skipped")
                                            .contains(context.taskState(dependency))))
                return task.taskId();
        }
        return null;
    }

    private String waitingConfirmationTask(RuntimeExecutionContext context) {
        return context.tasks().stream()
                .map(V1IntentTask::taskId)
                .filter(taskId -> "waiting_confirmation".equals(context.taskState(taskId)))
                .filter(taskId -> context.recoveredProposal(taskId) == null)
                .findFirst()
                .orElse(null);
    }

    private String rejectedTask(RuntimeExecutionContext context) {
        return context.tasks().stream()
                .map(V1IntentTask::taskId)
                .filter(context::isRejectedTask)
                .filter(taskId -> "waiting_confirmation".equals(context.taskState(taskId)))
                .findFirst()
                .orElse(null);
    }

    private boolean dependencyFailed(RuntimeExecutionContext context, String taskId) {
        return context.tasks().stream()
                .filter(task -> task.taskId().equals(taskId))
                .findFirst()
                .map(
                        task ->
                                task.dependsOn().stream()
                                        .anyMatch(
                                                dependency ->
                                                        Set.of("failed", "skipped")
                                                                .contains(
                                                                        context.taskState(
                                                                                dependency))))
                .orElse(false);
    }

    private String terminalState(String status) {
        if (successful(status)) return "completed";
        if ("skipped".equals(status)) return "skipped";
        return "failed";
    }

    private boolean successful(String status) {
        return "succeeded".equals(status) || "success".equals(status);
    }

    private JavaRuntimeCommandService.Result finishSimple(RuntimeExecutionContext context) {
        try {
            String answer = answer(context, null);
            emit(context, "run.routed", object().put("route", "deterministic-java-runtime"));
            emit(context, "run.context_assembled", contextAssembler.execute(context).value());
            ObjectNode evaluation = evalPayload(context);
            emit(context, "run.eval_decided", evaluation);
            if ("pass".equals(evaluation.path("eval_result").asText()))
                emitAnswerStream(context, answer);
            ObjectNode completed =
                    object().put("answer", answer)
                            .put("status", "completed")
                            .put("result_type", "normal");
            evaluationVersionPayload(completed, context);
            emit(context, "run.completed", completed);
            return finish(context, "completed");
        } catch (RuntimeModelNodeService.NodeInvocationException failure) {
            return failModelNode(context, failure);
        }
    }

    private void emitAnswerStream(RuntimeExecutionContext context, String answer) {
        List<String> chunks = splitAnswer(answer, streamChunkMaxBytes);
        for (int index = 0; index < chunks.size(); index++) {
            emit(
                    context,
                    "run.answer_stream",
                    object().put("text", chunks.get(index)).put("status", "validating"));
            if (index + 1 < chunks.size() && streamChunkIntervalMs > 0) sleepBetweenChunks();
        }
    }

    private void sleepBetweenChunks() {
        try {
            Thread.sleep(streamChunkIntervalMs);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(
                    "RUNTIME_CANCELLED", "answer stream interrupted while awaiting next chunk");
        }
    }

    /** 按 UTF-8 字节上限切分回答，保证不会拆分 Unicode code point。 */
    public static List<String> splitAnswer(String answer, int maxBytes) {
        validateStreamMaxBytes(maxBytes);
        if (answer == null || answer.isEmpty()) return List.of();
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int currentBytes = 0;
        for (int offset = 0; offset < answer.length(); ) {
            int codePoint = answer.codePointAt(offset);
            int codePointBytes =
                    new String(Character.toChars(codePoint))
                            .getBytes(StandardCharsets.UTF_8)
                            .length;
            if (currentBytes > 0 && currentBytes + codePointBytes > maxBytes) {
                chunks.add(current.toString());
                current.setLength(0);
                currentBytes = 0;
            }
            current.appendCodePoint(codePoint);
            currentBytes += codePointBytes;
            offset += Character.charCount(codePoint);
        }
        if (current.length() > 0) chunks.add(current.toString());
        return List.copyOf(chunks);
    }

    private static void validateStreamConfiguration(int maxBytes, long intervalMs) {
        validateStreamMaxBytes(maxBytes);
        if (intervalMs < 0 || intervalMs > MAX_STREAM_CHUNK_INTERVAL_MS)
            throw new IllegalArgumentException("invalid answer stream chunk interval");
    }

    private static void validateStreamMaxBytes(int maxBytes) {
        if (maxBytes < MIN_STREAM_CHUNK_MAX_BYTES || maxBytes > MAX_STREAM_CHUNK_MAX_BYTES)
            throw new IllegalArgumentException("invalid answer stream chunk size");
    }

    private JavaRuntimeCommandService.Result failModelNode(
            RuntimeExecutionContext context,
            RuntimeModelNodeService.NodeInvocationException failure) {
        emitModelFailure(context, failure);
        emit(
                context,
                "run.failed",
                object().put("status", "failed")
                        .put("result_type", "failed")
                        .put("error_code", failure.code())
                        .put("node", failure.node())
                        .put("retryable", failure.retryable()));
        return finish(context, "failed");
    }

    private void emitModelFailure(
            RuntimeExecutionContext context,
            RuntimeModelNodeService.NodeInvocationException failure) {
        String modelCallId =
                "model-" + context.command().dispatchId() + "-" + (context.lastEventSequence() + 1);
        ObjectNode payload = object();
        payload.put("model_call_id", modelCallId);
        payload.put("scene", "agent_run");
        payload.put("node", failure.node());
        payload.put("provider_code", modelProvider(context, failure));
        payload.put("model_name", modelName(context, failure));
        payload.put("status", "MODEL_TIMEOUT".equals(failure.code()) ? "timeout" : "failed");
        payload.put("error_code", failure.code());
        payload.put("latency_ms", latency(failure));
        payload.put("started_at", failure.startedAt().toString());
        payload.put("finished_at", failure.finishedAt().toString());
        modelVersionPayload(payload, context, failure.node());
        payload.putNull("provider_request_id");
        if (failure.attempts().size() == 1)
            payload.put("provider_attempt_id", modelCallId + "-attempt-1");
        else payload.putNull("provider_attempt_id");
        emitFailureUsage(payload, failure);
        ArrayNode attempts = payload.putArray("provider_attempts");
        for (int index = 0; index < failure.attempts().size(); index++) {
            var attempt = failure.attempts().get(index);
            ObjectNode value = attempts.addObject();
            value.put("provider_attempt_id", modelCallId + "-attempt-" + (index + 1));
            value.put("provider_code", attempt.providerCode());
            value.put("model_name", attempt.modelName());
            value.put("status", attempt.status());
            value.put("latency_ms", attempt.latencyMs());
            value.put("error_code", attempt.errorCode());
            if (attempt.providerRequestId() != null)
                value.put("provider_request_id", attempt.providerRequestId());
        }
        emit(context, "run.model_usage", payload);
    }

    private void emitFailureUsage(
            ObjectNode payload, RuntimeModelNodeService.NodeInvocationException failure) {
        long inputTokens = 0;
        long outputTokens = 0;
        long cachedInputTokens = 0;
        long totalTokens = 0;
        boolean tokensKnown = false;
        BigDecimal cost = BigDecimal.ZERO;
        boolean costKnown = false;
        for (var attempt : failure.attempts()) {
            ModelUsage usage = attempt.usage();
            if (usage != null) {
                inputTokens += usage.inputTokens();
                outputTokens += usage.outputTokens();
                cachedInputTokens += usage.cachedInputTokens();
                totalTokens += usage.totalTokens();
                tokensKnown = true;
            }
            if (attempt.costCny() != null) {
                cost = cost.add(attempt.costCny());
                costKnown = true;
            }
        }
        ObjectNode usage = payload.putObject("usage");
        putNullableTokens(usage, "input_tokens", inputTokens, tokensKnown);
        putNullableTokens(usage, "output_tokens", outputTokens, tokensKnown);
        putNullableTokens(usage, "cached_input_tokens", cachedInputTokens, tokensKnown);
        putNullableTokens(usage, "total_tokens", totalTokens, tokensKnown);
        ObjectNode costPayload = payload.putObject("cost");
        if (costKnown) {
            costPayload.put("amount", cost);
            costPayload.put("currency", "CNY");
        } else {
            costPayload.putNull("amount");
            costPayload.putNull("currency");
        }
    }

    private void putNullableTokens(ObjectNode payload, String field, long value, boolean known) {
        if (known) payload.put(field, Math.min(Integer.MAX_VALUE, value));
        else payload.putNull(field);
    }

    private String modelProvider(
            RuntimeExecutionContext context,
            RuntimeModelNodeService.NodeInvocationException failure) {
        if (!failure.attempts().isEmpty()) return failure.attempts().getFirst().providerCode();
        V1RunCommand.ModelSnapshot snapshot = context.command().runtimeOptions().modelSnapshot();
        return snapshot == null || snapshot.providerCode() == null
                ? "unknown"
                : snapshot.providerCode();
    }

    private String modelName(
            RuntimeExecutionContext context,
            RuntimeModelNodeService.NodeInvocationException failure) {
        if (!failure.attempts().isEmpty()) return failure.attempts().getFirst().modelName();
        V1RunCommand.ModelSnapshot snapshot = context.command().runtimeOptions().modelSnapshot();
        return snapshot == null || snapshot.modelName() == null ? "unknown" : snapshot.modelName();
    }

    private int latency(RuntimeModelNodeService.NodeInvocationException failure) {
        long attempts = failure.attempts().stream().mapToLong(item -> item.latencyMs()).sum();
        long elapsed = Duration.between(failure.startedAt(), failure.finishedAt()).toMillis();
        long value = Math.max(attempts, elapsed);
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0, value));
    }

    private JavaRuntimeCommandService.Result finish(
            RuntimeExecutionContext context, String status) {
        context.terminal(true);
        contexts.remove(key(context.command().runId(), context.command().dispatchId()));
        return result(context, status);
    }

    private JavaRuntimeCommandService.Result result(
            RuntimeExecutionContext context, String status) {
        return new JavaRuntimeCommandService.Result(
                context.command().runId(),
                context.command().dispatchId(),
                context.command().attempt(),
                status);
    }

    private RuntimeExecutionContext findContext(V1ToolResult result) {
        if (result.runId() == null) return null;
        return contexts.values().stream()
                .filter(item -> item.command().runId().equals(result.runId()))
                .filter(item -> item.pendingProposal() != null)
                .filter(item -> item.pendingProposal().proposalId().equals(result.proposalId()))
                .findFirst()
                .orElse(null);
    }

    private void validateResult(V1ToolResult result) {
        if (result == null
                || blank(result.proposalId())
                || blank(result.requestHash())
                || blank(result.runId())
                || blank(result.invocationId())
                || blank(result.status()))
            throw new RuntimeException("RUNTIME_CONTRACT_INVALID", "tool result is invalid");
    }

    private void publishProposal(V1ToolProposal proposal) {
        try {
            String body = mapper.writeValueAsString(proposal);
            if (publisher == null)
                throw new RuntimeException(
                        "RUNTIME_UNAVAILABLE", "proposal publisher is not configured");
            publisher.publish(
                    new MessagePublisherPort.PublishRequest(
                            proposalTopic,
                            proposal.runId(),
                            body,
                            MessageProperties.of(
                                    new MessageProperties.Property(
                                            "foodmate_message_type", "ToolProposal"),
                                    new MessageProperties.Property(
                                            "foodmate_proposal_id", proposal.proposalId()))));
        } catch (JsonProcessingException exception) {
            throw new RuntimeException("RUNTIME_CONTRACT_INVALID", "tool proposal is not JSON");
        }
    }

    private void emit(RuntimeExecutionContext context, String type, JsonNode payload) {
        V1RunCommand command = context.command();
        long eventSequence = context.nextEventSequence();
        String eventId =
                digest(command.dispatchId() + ":" + eventSequence).substring("sha256:".length());
        V1RunEvent event =
                new V1RunEvent(
                        SCHEMA_VERSION,
                        command.runId(),
                        command.dispatchId(),
                        command.attempt(),
                        eventId,
                        eventSequence,
                        command.requestId(),
                        command.traceId(),
                        command.requestHash(),
                        Instant.now(),
                        type,
                        payload);
        publishEvent(event);
    }

    private void emitModelUsage(
            RuntimeExecutionContext context,
            ModelInvocationService.ChatInvocation invocation,
            String node) {
        ObjectNode payload = object();
        payload.put(
                "model_call_id",
                "model-" + context.command().dispatchId() + "-" + context.lastEventSequence());
        payload.put("scene", invocation.policy().scene());
        payload.put("provider_code", invocation.policy().providerCode());
        payload.put("model_name", invocation.policy().modelName());
        payload.put("node", node);
        payload.put("status", "success");
        modelVersionPayload(payload, context, node);
        payload.put("route_version", invocation.policy().routeVersion());
        payload.put("price_version", invocation.policy().priceVersion());
        payload.put("budget_policy_version", invocation.policy().budgetPolicyVersion());
        payload.put("latency_ms", latency(invocation));
        payload.put("provider_request_id", invocation.response().providerRequestId());
        ObjectNode usage = payload.putObject("usage");
        usage.put("input_tokens", invocation.response().usage().inputTokens());
        usage.put("output_tokens", invocation.response().usage().outputTokens());
        usage.put("cached_input_tokens", invocation.response().usage().cachedInputTokens());
        usage.put("total_tokens", invocation.response().usage().totalTokens());
        ObjectNode cost = payload.putObject("cost");
        cost.put("amount", invocation.costCny());
        cost.put("currency", "CNY");
        ArrayNode attempts = payload.putArray("provider_attempts");
        invocation
                .attempts()
                .forEach(
                        attempt -> {
                            ObjectNode value = attempts.addObject();
                            value.put("provider_code", attempt.providerCode());
                            value.put("model_name", attempt.modelName());
                            value.put("status", attempt.status());
                            value.put("latency_ms", attempt.latencyMs());
                            value.put("error_code", attempt.errorCode());
                            if (attempt.usage() != null)
                                value.put("total_tokens", attempt.usage().totalTokens());
                        });
        emit(context, "run.model_usage", payload);
    }

    private void modelVersionPayload(
            ObjectNode payload, RuntimeExecutionContext context, String node) {
        putIfPresent(payload, "prompt_version", promptVersion(context));
        if ("eval".equals(node)) {
            payload.put("eval_id", evalId(context));
            payload.put("rubric_version", evalRubricVersion);
        }
        V1RunCommand.ModelSnapshot snapshot = context.command().runtimeOptions().modelSnapshot();
        if (snapshot == null) return;
        putIfPresent(payload, "route_version", snapshot.routeVersion());
        putIfPresent(payload, "price_version", snapshot.priceVersion());
        putIfPresent(payload, "budget_policy_version", snapshot.budgetPolicyVersion());
        if (!payload.has("provider_code"))
            putIfPresent(payload, "provider_code", snapshot.providerCode());
        if (!payload.has("model_name")) putIfPresent(payload, "model_name", snapshot.modelName());
    }

    private int latency(ModelInvocationService.ChatInvocation invocation) {
        long total = invocation.attempts().stream().mapToLong(attempt -> attempt.latencyMs()).sum();
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0, total));
    }

    private void publishEvent(V1RunEvent event) {
        try {
            String body = mapper.writeValueAsString(event);
            if (publisher == null) {
                if (eventService == null)
                    throw new RuntimeException(
                            "RUNTIME_UNAVAILABLE", "runtime event sink is not configured");
                eventService.accept(event);
                return;
            }
            publisher.publish(
                    new MessagePublisherPort.PublishRequest(
                            eventTopic,
                            event.runId(),
                            body,
                            MessageProperties.of(
                                    new MessageProperties.Property(
                                            "foodmate_event_type", event.eventType()),
                                    new MessageProperties.Property(
                                            "foodmate_request_hash", event.requestHash()))));
        } catch (JsonProcessingException exception) {
            throw new RuntimeException("RUNTIME_CONTRACT_INVALID", "runtime event is not JSON");
        }
    }

    private ObjectNode routedPayload(RuntimeExecutionContext context) {
        ObjectNode payload = object();
        RouterNode.Route route = context.route();
        payload.put("intent", route.intent());
        payload.put("risk_level", route.riskLevel());
        payload.put("classifier_version", "java-deterministic-v1");
        ArrayNode tasks = payload.putArray("intent_tasks");
        for (V1IntentTask task : context.tasks()) tasks.add(mapper.valueToTree(task));
        return payload;
    }

    private ObjectNode plannedPayload(RuntimeExecutionContext context) {
        ObjectNode payload = object().put("task_plan_version", "task-plan-v1");
        ArrayNode tasks = payload.putArray("tasks");
        for (V1IntentTask task : context.tasks()) tasks.add(mapper.valueToTree(task));
        return payload;
    }

    private ObjectNode taskPayload(RuntimeExecutionContext context, String taskId) {
        ObjectNode payload = object().put("task_id", taskId == null ? "task-1" : taskId);
        for (V1IntentTask task : context.tasks()) {
            if (task.taskId().equals(taskId)) {
                payload.put("source_order", task.sourceOrder()).put("intent", task.intent());
                break;
            }
        }
        return payload;
    }

    private ObjectNode checkpointPayload(RuntimeExecutionContext context, String currentTaskId) {
        ObjectNode payload =
                object().put("checkpoint_version", 1)
                        .put("budget_revision", budgetRevision(context));
        payload.put(
                "checkpoint_digest",
                digest(context.command().requestHash() + ":" + context.lastEventSequence()));
        payload.put("current_node", "tool_wait").put("current_task_id", currentTaskId);
        payload.put("task_plan_version", "task-plan-v1");
        ArrayNode completed = payload.putArray("completed_invocation_ids");
        context.completedInvocations().forEach(completed::add);
        ArrayNode completedTasks = payload.putArray("completed_task_ids");
        ArrayNode failedTasks = payload.putArray("failed_task_ids");
        ArrayNode skippedTasks = payload.putArray("skipped_task_ids");
        ArrayNode pendingTasks = payload.putArray("pending_task_ids");
        context.taskStates()
                .forEach(
                        (taskId, state) -> {
                            if ("completed".equals(state)) completedTasks.add(taskId);
                            else if ("failed".equals(state)) failedTasks.add(taskId);
                            else if ("skipped".equals(state)) skippedTasks.add(taskId);
                            else pendingTasks.add(taskId);
                        });
        payload.put("task_results_digest", digest(context.results().toString()));
        payload.putObject("model_totals")
                .put("model_calls", context.modelTotals().modelCalls())
                .put("total_tokens", context.modelTotals().totalTokens())
                .put("cost_cny", context.modelTotals().costCny());
        return payload;
    }

    private ObjectNode completedPayload(
            RuntimeExecutionContext context, V1ToolResult latest, String answer) {
        ObjectNode payload = object();
        payload.put("answer", answer == null ? answer(context, latest) : answer);
        payload.put("status", "completed");
        evaluationVersionPayload(payload, context);
        long completed = context.taskStates().values().stream().filter("completed"::equals).count();
        long failed = context.taskStates().values().stream().filter("failed"::equals).count();
        long skipped = context.taskStates().values().stream().filter("skipped"::equals).count();
        boolean mealWorkflow = PlannerNode.isMealWorkflow(context.command());
        payload.put(
                "result_type",
                failed > 0 && (!mealWorkflow || completed == 0)
                        ? "failed"
                        : failed > 0 || skipped > 0 ? "partial" : "normal");
        if (mealWorkflow) {
            composer.addMealFacts(context, payload);
        }
        ObjectNode summary = payload.putObject("task_summary");
        summary.put("total", context.tasks().size());
        summary.put("completed", completed);
        summary.put("failed", failed);
        summary.put("skipped", skipped);
        summary.put("waiting_confirmation", 0);
        ArrayNode failureReasons = payload.putArray("failure_reasons");
        ArrayNode skippedReasons = payload.putArray("skipped_reasons");
        ArrayNode confirmations = payload.putArray("confirmation_results");
        for (Map.Entry<String, String> entry : context.taskStates().entrySet()) {
            if ("failed".equals(entry.getValue()))
                failureReasons
                        .addObject()
                        .put("task_id", entry.getKey())
                        .put("reason", "TOOL_EXECUTION_FAILED");
            if ("skipped".equals(entry.getValue()))
                skippedReasons
                        .addObject()
                        .put("task_id", entry.getKey())
                        .put(
                                "reason",
                                context.isRejectedTask(entry.getKey())
                                        ? "TOOL_CONFIRMATION_REJECTED"
                                        : "TOOL_STEP_SKIPPED");
            confirmations
                    .addObject()
                    .put("task_id", entry.getKey())
                    .put(
                            "status",
                            "failed".equals(entry.getValue()) || "skipped".equals(entry.getValue())
                                    ? "rejected"
                                    : "confirmed");
        }
        ArrayNode results = payload.putArray("task_results");
        context.results().values().forEach(result -> results.add(mapper.valueToTree(result)));
        return payload;
    }

    private String answer(RuntimeExecutionContext context, V1ToolResult latest) {
        String deterministic =
                latest == null
                                && context.results().isEmpty()
                                && !PlannerNode.isMealWorkflow(context.command())
                        ? SIMPLE_ANSWER
                        : composer.execute(context).value().path("answer").asText();
        // 数值和缺失条目直接来自只读汇总，避免模型二次改写统计口径。
        if (modelNodes == null
                || PlannerNode.isMealWorkflow(context.command())
                || context.results().values().stream().anyMatch(ComposerNode::isDailySummary))
            return deterministic;
        RuntimeModelNodeService.ModelResult<String> result =
                modelNodes.compose(
                        context.command(),
                        deterministic,
                        new ArrayList<>(context.results().values()),
                        context.modelTotals());
        context.modelTotals(result.invocation().totals());
        emitModelUsage(context, result.invocation(), "composer");
        return result.value();
    }

    private ObjectNode evalPayload(RuntimeExecutionContext context) {
        Instant startedAt = Instant.now();
        boolean success = context.taskStates().values().stream().allMatch("completed"::equals);
        ObjectNode payload;
        if (modelNodes == null || PlannerNode.isMealWorkflow(context.command())) {
            payload =
                    object().put("eval_result", success ? "pass" : "degrade")
                            .put(
                                    "eval_reason",
                                    success ? "TOOL_RESULT_VALID" : "TOOL_RESULT_FAILED");
        } else {
            RuntimeModelNodeService.ModelResult<RuntimeModelNodeService.EvalDecision> result =
                    modelNodes.evaluate(context.command(), success, context.modelTotals());
            context.modelTotals(result.invocation().totals());
            emitModelUsage(context, result.invocation(), "eval");
            payload =
                    object().put("eval_result", result.value().result())
                            .put("eval_reason", result.value().reason());
        }
        payload.put("latency_ms", elapsedMillis(startedAt));
        evaluationVersionPayload(payload, context);
        return payload;
    }

    private void evaluationVersionPayload(ObjectNode payload, RuntimeExecutionContext context) {
        payload.put("eval_id", evalId(context));
        putIfPresent(payload, "prompt_version", promptVersion(context));
        payload.put("rubric_version", evalRubricVersion);
        V1RunCommand.ModelSnapshot snapshot = context.command().runtimeOptions().modelSnapshot();
        if (snapshot == null) return;
        putIfPresent(payload, "route_version", snapshot.routeVersion());
        putIfPresent(payload, "price_version", snapshot.priceVersion());
        putIfPresent(payload, "provider_code", snapshot.providerCode());
        putIfPresent(payload, "model_name", snapshot.modelName());
    }

    private String evalId(RuntimeExecutionContext context) {
        return "eval-"
                + digest(
                                context.command().dispatchId()
                                        + ":"
                                        + context.command().attempt()
                                        + ":eval")
                        .substring("sha256:".length());
    }

    private String promptVersion(RuntimeExecutionContext context) {
        return context.command().runtimeOptions().promptSetVersion();
    }

    private static void putIfPresent(ObjectNode payload, String field, String value) {
        if (value != null && !value.isBlank()) payload.put(field, value);
    }

    private int elapsedMillis(Instant startedAt) {
        long elapsed = Duration.between(startedAt, Instant.now()).toMillis();
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0, elapsed));
    }

    private V1RunCommand syntheticCommand(V1CancelCommand command) {
        return new V1RunCommand(
                "v1",
                command.runId(),
                command.dispatchId(),
                command.attempt(),
                blank(command.requestId()) ? "cancel-request" : command.requestId(),
                blank(command.traceId()) ? "cancel-trace" : command.traceId(),
                blank(command.requestHash()) ? "sha256:cancel" : command.requestHash(),
                command.deadlineAt() == null ? Instant.now().plusSeconds(60) : command.deadlineAt(),
                new V1RunCommand.V1Message("cancel", "cancel", List.of()),
                new V1RunCommand.AuthorizedContext(
                        "session",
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

    private int budgetRevision(RuntimeExecutionContext context) {
        return context.command().runtimeOptions().budgetSnapshot() == null
                ? 1
                : context.command().runtimeOptions().budgetSnapshot().revision();
    }

    private static String key(String runId, String dispatchId) {
        return runId + ":" + dispatchId;
    }

    private ObjectNode object() {
        return mapper.createObjectNode();
    }

    private static String text(String value, String field) {
        return value == null || value.isBlank() ? "" : value;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String requiredVersion(String value, String label) {
        if (blank(value)) throw new IllegalArgumentException(label + " must not be blank");
        return value.trim();
    }

    private static String digest(String value) {
        try {
            return "sha256:"
                    + java.util.HexFormat.of()
                            .formatHex(
                                    MessageDigest.getInstance("SHA-256")
                                            .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 不可用", exception);
        }
    }
}
