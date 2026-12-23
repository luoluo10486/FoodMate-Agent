package com.foodmate.application.runtime.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.common.service.AgentOperationMetrics;
import com.foodmate.application.common.service.OperationAuditService;
import com.foodmate.application.conversation.service.MemoryCandidateService;
import com.foodmate.application.runtime.admission.AgentAdmissionService;
import com.foodmate.application.runtime.port.out.RuntimeEventRepository;
import com.foodmate.application.runtime.port.out.RuntimeEventRepository.ActiveDispatch;
import com.foodmate.application.runtime.port.out.RuntimeEventRepository.DispatchRow;
import com.foodmate.application.runtime.port.out.RuntimeEventRepository.RunOwner;
import com.foodmate.application.runtime.service.V1RuntimeEventService;
import com.foodmate.shared.id.IdGenerator;
import com.foodmate.shared.runtime.V1IntentTask;
import com.foodmate.shared.runtime.V1RunEvent;
import com.foodmate.shared.runtime.V1TaskEvent;
import com.foodmate.shared.runtime.enums.DispatchState;
import com.foodmate.shared.runtime.enums.RunStatus;
import com.foodmate.shared.trace.TraceContext;
import com.foodmate.shared.trace.TraceContextHolder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 校验并投影 V1 Runtime 事件；网络发送由独立 publisher 负责。 */
@Service
public class V1RuntimeEventServiceImpl implements V1RuntimeEventService {
    private final RuntimeEventRepository store;
    private final IdGenerator ids;
    private final AgentAdmissionService admission;
    private final MemoryCandidateService memories;
    private final AgentOperationMetrics metrics;
    private final OperationAuditService audit;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final Map<String, List<V1RunEvent>> memoryEvents = new HashMap<>();
    private final Map<String, Long> memorySequence = new HashMap<>();
    private final Map<String, Set<String>> memoryTaskPlans = new HashMap<>();
    private final Map<String, Map<String, V1TaskEvent.State>> memoryTaskStates = new HashMap<>();

    public V1RuntimeEventServiceImpl(
            ObjectProvider<RuntimeEventRepository> storeProvider, IdGenerator ids) {
        this(storeProvider, ids, null, null);
    }

    public V1RuntimeEventServiceImpl(
            ObjectProvider<RuntimeEventRepository> storeProvider,
            IdGenerator ids,
            ObjectProvider<AgentAdmissionService> admissionProvider) {
        this(storeProvider, ids, admissionProvider, null);
    }

    public V1RuntimeEventServiceImpl(
            ObjectProvider<RuntimeEventRepository> storeProvider,
            IdGenerator ids,
            ObjectProvider<AgentAdmissionService> admissionProvider,
            ObjectProvider<MemoryCandidateService> memoryProvider) {
        this(storeProvider, ids, admissionProvider, memoryProvider, null, null);
    }

    public V1RuntimeEventServiceImpl(
            ObjectProvider<RuntimeEventRepository> storeProvider,
            IdGenerator ids,
            ObjectProvider<AgentAdmissionService> admissionProvider,
            ObjectProvider<MemoryCandidateService> memoryProvider,
            ObjectProvider<AgentOperationMetrics> metricsProvider) {
        this(storeProvider, ids, admissionProvider, memoryProvider, metricsProvider, null);
    }

    @Autowired
    public V1RuntimeEventServiceImpl(
            ObjectProvider<RuntimeEventRepository> storeProvider,
            IdGenerator ids,
            ObjectProvider<AgentAdmissionService> admissionProvider,
            ObjectProvider<MemoryCandidateService> memoryProvider,
            ObjectProvider<AgentOperationMetrics> metricsProvider,
            ObjectProvider<OperationAuditService> auditProvider) {
        this.store = storeProvider.getIfAvailable();
        this.ids = ids;
        this.admission = admissionProvider == null ? null : admissionProvider.getIfAvailable();
        this.memories = memoryProvider == null ? null : memoryProvider.getIfAvailable();
        this.metrics = metricsProvider == null ? null : metricsProvider.getIfAvailable();
        this.audit = auditProvider == null ? null : auditProvider.getIfAvailable();
    }

    @Transactional
    @Override
    public EventResult accept(V1RunEvent event) {
        validateRoutedTasks(event);
        // 先做幂等、dispatch fencing 和连续 event_seq 校验，合法事件才允许推进状态。
        if (store == null) {
            EventResult result;
            synchronized (this) {
                result = acceptMemory(event);
            }
            if (metrics != null)
                metrics.count(
                        "local", "event", result.duplicate() ? "duplicate" : "success", "memory");
            return result;
        }
        long runId = parseRunId(event.runId());
        if (!store.runExists(runId)) {
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "run does not exist");
        }
        // 持久化模式按 Run 行锁串行化事件，避免持有 JVM 锁等待审批事务的行锁。
        long streamSeq = store.lockNextSseSequence(runId);
        String known = store.eventHash(runId, event.eventId());
        if (known != null) {
            if (!known.equals(event.requestHash()))
                throw new com.foodmate.shared.runtime.RuntimeException(
                        "RUNTIME_EVENT_IDEMPOTENCY_CONFLICT", "event hash conflict");
            EventResult result =
                    new EventResult(event.runId(), event.eventId(), true, statusFor(event));
            if (metrics != null) metrics.count("rocketmq", "event", "duplicate", "inbox");
            return result;
        }
        DispatchRow dispatch = store.dispatch(runId, event.dispatchId());
        if (dispatch == null
                || !DispatchState.ACTIVE.code().equals(dispatch.state())
                || dispatch.attempt() != event.attempt()) {
            reject(event, runId, "old_dispatch", "RUNTIME_STATE_CONFLICT");
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "dispatch is not active");
        }
        long expected = dispatch.lastEventSeq() + 1;
        if (event.eventSeq() != expected) {
            String code =
                    event.eventSeq() < expected
                            ? "RUNTIME_EVENT_OUT_OF_ORDER"
                            : "RUNTIME_EVENT_GAP";
            reject(event, runId, event.eventSeq() < expected ? "out_of_order" : "gap", code);
            throw new com.foodmate.shared.runtime.RuntimeException(
                    code, "event sequence is not contiguous");
        }
        validateTaskFacts(event, runId);
        String status = statusFor(event);
        boolean changesRunStatus = !"unchanged".equals(status);
        JsonNode projectedPayload = visibleCitations(event.payload());
        auditContextAssembly(event, runId, projectedPayload);
        String payload = json(projectedPayload);
        store.insertEvent(ids.nextId(), runId, event, payload);
        if ("run.model_usage".equals(event.eventType())) persistModelUsage(runId, event);
        store.updateDispatch(runId, event.dispatchId(), event.eventSeq(), status);
        String result = json(projectedPayload);
        if (changesRunStatus) {
            // 终态后不允许任何状态回退；superseded 等 Java 侧终态同样受保护。
            store.updateRun(runId, status, result);
            if (RunStatus.COMPLETED.code().equals(status)) {
                JsonNode resultPayload = readPayload(result);
                String resultType = resultPayload.path("result_type").asText(null);
                if ("normal".equals(resultType) || "safety_degraded".equals(resultType)) {
                    store.setResultType(runId, resultType);
                }
                persistAssistantMessage(runId, resultPayload);
                if (memories != null)
                    memories.persistFromCompletedRun(runId, completedRunPayload(resultPayload));
            }
        } else {
            store.touchRun(runId);
        }
        if ("run.cancel_acknowledged".equals(event.eventType())) {
            store.acknowledgeCancel(runId, event.dispatchId());
        } else if (isTerminal(status)) {
            // 任一合法终态都结束同一 dispatch 的取消意图，避免完成/失败事件留下悬挂 drain。
            store.resolveCancel(runId, event.dispatchId());
        }
        // Run 行锁保证同一个 run 的 SSE stream_seq 严格递增。
        String sseId = "sse_" + ids.nextId();
        store.insertSse(
                ids.nextId(),
                runId,
                sseId,
                streamSeq,
                event.runId() + ":" + event.eventId(),
                event.eventType(),
                payload);
        store.updateSseSequence(runId, streamSeq);
        recordEvalMetrics(event);
        if (isTerminal(status) && admission != null) {
            // 终态是释放 Redis lease 的唯一业务触发点；提升结果再回写数据库，Relay 才会继续发送。
            try {
                for (String promotedRunId : admission.releaseAndPromote(event.runId())) {
                    store.promoteOutbox(promotedRunId);
                }
            } catch (com.foodmate.shared.runtime.RuntimeException coordinationFailure) {
                // Redis 故障不能回滚已经接受的终态；lease 到期后由下一轮协调修复。
                if (!"RUNTIME_COORDINATION_UNAVAILABLE".equals(coordinationFailure.code()))
                    throw coordinationFailure;
            }
        }
        EventResult eventResult = new EventResult(event.runId(), event.eventId(), false, status);
        if (metrics != null) metrics.count("rocketmq", "event", "success", status);
        return eventResult;
    }

    private void recordEvalMetrics(V1RunEvent event) {
        if (metrics == null) return;
        JsonNode payload = event.payload();
        if ("run.eval_decided".equals(event.eventType())) {
            metrics.evalOutcome(
                    payload.path("eval_result").asText("unknown"),
                    payload.path("eval_reason").asText("unknown"),
                    payload.path("latency_ms").asLong(0));
            return;
        }
        if ("run.model_usage".equals(event.eventType())
                && !"success".equalsIgnoreCase(payload.path("status").asText("success"))) {
            metrics.evalOutcome(
                    "failed",
                    payload.path("error_code").asText(payload.path("status").asText("unknown")),
                    payload.path("latency_ms").asLong(0));
        }
    }

    @Override
    @Transactional
    public EventResult completeAgentWrite(
            long runId,
            long approvalRequestId,
            Long resourceId,
            String requestId,
            String traceId,
            boolean written) {
        return completeAgentWrite(
                runId,
                approvalRequestId,
                resourceId,
                requestId,
                traceId,
                "food_log",
                "create",
                null,
                written);
    }

    @Override
    @Transactional
    public EventResult completeAgentWrite(
            long runId,
            long approvalRequestId,
            Long resourceId,
            String requestId,
            String traceId,
            String resourceType,
            String operation,
            Long secondaryResourceId,
            boolean written) {
        if (store == null) {
            synchronized (this) {
                return completeAgentWriteInternal(
                        runId,
                        approvalRequestId,
                        resourceId,
                        requestId,
                        traceId,
                        resourceType,
                        operation,
                        secondaryResourceId,
                        written);
            }
        }
        return completeAgentWriteInternal(
                runId,
                approvalRequestId,
                resourceId,
                requestId,
                traceId,
                resourceType,
                operation,
                secondaryResourceId,
                written);
    }

    private EventResult completeAgentWriteInternal(
            long runId,
            long approvalRequestId,
            Long resourceId,
            String requestId,
            String traceId,
            String resourceType,
            String operation,
            Long secondaryResourceId,
            boolean written) {
        String runIdText = Long.toString(runId);
        ObjectNode payload = mapper.createObjectNode();
        boolean mealPlan = "meal_plan".equals(resourceType);
        payload.put(
                "answer",
                written
                        ? (mealPlan ? "已保存餐食计划并生成购物清单。" : "已记录饮食日志。")
                        : (mealPlan ? "已取消保存，本次未修改餐食计划。\n" : "已取消写入，本次未修改饮食记录。\n"));
        payload.put("status", "completed");
        payload.put("result_type", "normal");
        payload.put("approval_request_id", Long.toString(approvalRequestId));
        if (written && resourceId != null)
            payload.put(mealPlan ? "meal_plan_id" : "food_log_id", Long.toString(resourceId));
        if (written && mealPlan && secondaryResourceId != null)
            payload.put("shopping_list_id", Long.toString(secondaryResourceId));
        if (!written) payload.put("write_skipped", true);
        if (store == null) {
            long sequence = memorySequence.getOrDefault(runIdText, 0L) + 1;
            V1RunEvent event =
                    new V1RunEvent(
                            "v1",
                            runIdText,
                            "approval-" + approvalRequestId,
                            1,
                            "approval-completed-" + approvalRequestId,
                            sequence,
                            requestId == null ? "approval-request" : requestId,
                            traceId == null ? "approval-trace" : traceId,
                            digest(payload.toString()),
                            Instant.now(),
                            "run.completed",
                            payload);
            return acceptMemory(event);
        }
        if (!store.runExists(runId))
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "run does not exist");
        if (RunStatus.COMPLETED.code().equals(store.status(runId)))
            return new EventResult(
                    runIdText, "approval-completed-" + approvalRequestId, true, "completed");
        if (!RunStatus.WAITING_USER.code().equals(store.status(runId)))
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "run is not waiting for approval");
        ActiveDispatch dispatch = store.activeDispatch(runId);
        if (dispatch == null || dispatch.lastEventSeq() < 1)
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "active dispatch is missing");
        V1RunEvent event =
                new V1RunEvent(
                        "v1",
                        runIdText,
                        dispatch.dispatchId(),
                        dispatch.attempt(),
                        "approval-completed-" + approvalRequestId,
                        dispatch.lastEventSeq() + 1,
                        requestId == null ? "approval-request" : requestId,
                        traceId == null ? "approval-trace" : traceId,
                        digest(payload.toString()),
                        Instant.now(),
                        "run.completed",
                        payload);
        return accept(event);
    }

    @Override
    public List<V1RunEvent> events(String runId) {
        if (store == null) {
            synchronized (this) {
                return List.copyOf(memoryEvents.getOrDefault(runId, List.of()));
            }
        }
        return store.events(parseRunId(runId)).stream()
                .map(
                        row ->
                                new V1RunEvent(
                                        "v1",
                                        runId,
                                        row.dispatchId(),
                                        row.attempt(),
                                        row.eventId(),
                                        row.seq(),
                                        "persisted",
                                        "persisted",
                                        row.hash(),
                                        row.occurredAt(),
                                        row.type(),
                                        readPayload(row.payload())))
                .toList();
    }

    @Override
    public List<ChatEvent> chatEvents(String runId) {
        if (store == null) {
            return events(runId).stream()
                    .map(
                            event ->
                                    new ChatEvent(
                                            event.eventId(),
                                            "sse_memory_" + event.eventId(),
                                            event.runId(),
                                            event.dispatchId(),
                                            event.attempt(),
                                            event.eventSeq(),
                                            event.eventType(),
                                            event.payload(),
                                            event.occurredAt()))
                    .toList();
        }
        return store.events(parseRunId(runId)).stream()
                .map(
                        row ->
                                new ChatEvent(
                                        row.eventId(),
                                        row.sseEventId(),
                                        runId,
                                        row.dispatchId(),
                                        row.attempt(),
                                        row.seq(),
                                        row.type(),
                                        readPayload(row.payload()),
                                        row.occurredAt()))
                .toList();
    }

    /** 返回 Run 是否属于 V1 持久化 Runtime，而不是内存测试 Runtime。 */
    @Override
    public boolean exists(String runId) {
        if (store == null) {
            synchronized (this) {
                return memoryEvents.containsKey(runId);
            }
        }
        return store.runExists(parseRunId(runId));
    }

    @Override
    public List<SseRecord> sseEvents(String runId, long afterSequence) {
        if (store == null) {
            List<SseRecord> replay =
                    events(runId).stream()
                            .filter(event -> event.eventSeq() > afterSequence)
                            .map(
                                    event ->
                                            new SseRecord(
                                                    event.eventSeq(),
                                                    "sse_memory_" + event.eventId(),
                                                    event.eventType(),
                                                    event.payload(),
                                                    event.eventType().equals("run.completed")
                                                            || event.eventType()
                                                                    .equals("run.failed")
                                                            || event.eventType()
                                                                    .equals("run.cancelled")))
                            .toList();
            if (metrics != null) metrics.count("local", "sse_replay", "success", "last_event_id");
            return replay;
        }
        List<SseRecord> replay =
                store.sseEvents(parseRunId(runId), afterSequence).stream()
                        .map(
                                row ->
                                        new SseRecord(
                                                row.seq(),
                                                row.id(),
                                                row.type(),
                                                readPayload(row.payload()),
                                                terminalType(row.type())))
                        .toList();
        if (metrics != null) metrics.count("rocketmq", "sse_replay", "success", "last_event_id");
        return replay;
    }

    @Override
    public long cursorFor(String runId, String cursor) {
        if (cursor == null || cursor.isBlank()) return 0;
        try {
            return Math.max(0, Long.parseLong(cursor));
        } catch (NumberFormatException ignored) {
        }
        if (store == null) return 0;
        Long row = store.cursor(parseRunId(runId), cursor);
        return row == null ? 0 : row;
    }

    @Override
    public String status(String runId) {
        // agent_runs.status 是唯一权威；superseded 等 Java 侧终态不产生 Runtime 事件，只能从投影读取。
        if (store != null) {
            String stored = store.status(parseRunId(runId));
            if (stored != null) return stored;
        }
        List<V1RunEvent> history = events(runId);
        if (history.isEmpty()) return RunStatus.QUEUED.code();
        String status = RunStatus.QUEUED.code();
        for (V1RunEvent event : history) {
            String candidate = statusFor(event);
            if (!"unchanged".equals(candidate)) status = candidate;
        }
        return status;
    }

    @Override
    public void requireRunOwner(String runId, long userId) {
        if (store == null) return;
        long numeric = parseRunId(runId);
        if (!store.owned(numeric, userId)) {
            throw new com.foodmate.shared.error.BusinessException(
                    com.foodmate.shared.error.ErrorCode.FORBIDDEN);
        }
    }

    private EventResult acceptMemory(V1RunEvent event) {
        List<V1RunEvent> current =
                memoryEvents.computeIfAbsent(event.runId(), ignored -> new ArrayList<>());
        if (current.stream().anyMatch(item -> item.eventId().equals(event.eventId())))
            return new EventResult(event.runId(), event.eventId(), true, statusFor(event));
        long expected = memorySequence.getOrDefault(event.runId(), 0L) + 1;
        if (event.eventSeq() != expected)
            throw new com.foodmate.shared.runtime.RuntimeException(
                    event.eventSeq() < expected
                            ? "RUNTIME_EVENT_OUT_OF_ORDER"
                            : "RUNTIME_EVENT_GAP",
                    "event sequence is not contiguous");
        validateMemoryTaskFacts(event);
        current.add(event);
        memorySequence.put(event.runId(), event.eventSeq());
        recordEvalMetrics(event);
        return new EventResult(event.runId(), event.eventId(), false, statusFor(event));
    }

    private void reject(V1RunEvent event, long runId, String reason, String code) {
        store.reject("rej_" + ids.nextId(), runId, event, reason, code, json(event));
    }

    private long parseRunId(String runId) {
        try {
            return Long.parseLong(runId);
        } catch (NumberFormatException e) {
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "run id is invalid");
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "payload is not JSON");
        }
    }

    private String digest(String value) {
        try {
            return "sha256:"
                    + java.util.HexFormat.of()
                            .formatHex(
                                    MessageDigest.getInstance("SHA-256")
                                            .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "event digest is unavailable");
        }
    }

    private JsonNode readPayload(String value) {
        try {
            return mapper.readTree(value);
        } catch (JsonProcessingException e) {
            return mapper.createObjectNode();
        }
    }

    private String statusFor(V1RunEvent event) {
        return switch (event.eventType()) {
            case "run.accepted" -> RunStatus.QUEUED.code();
            case "run.routed" -> RunStatus.ROUTED.code();
            case "run.clarification_requested" -> RunStatus.WAITING_USER.code();
            case "run.planned" -> RunStatus.PLANNING.code();
            case "run.retrieval_started", "run.retrieval_finished" -> RunStatus.RETRIEVING.code();
            case "run.tool_started", "run.tool_finished" -> RunStatus.EXECUTING.code();
            case "run.task_started", "run.task_waiting_result" -> RunStatus.EXECUTING.code();
            case "run.task_waiting_confirmation" -> RunStatus.WAITING_USER.code();
            case "run.task_completed", "run.task_failed", "run.task_skipped", "run.tasks_planned" ->
                    "unchanged";
            case "run.answer_stream" -> RunStatus.VALIDATING.code();
            case "run.completed" -> RunStatus.COMPLETED.code();
            case "run.failed" -> RunStatus.FAILED.code();
            case "run.cancelled" -> RunStatus.CANCELLED.code();
            case "run.cancel_acknowledged",
                    "run.model_usage",
                    "run.checkpoint_saved",
                    "run.eval_decided",
                    "run.context_assembled" ->
                    "unchanged";
            default ->
                    throw new com.foodmate.shared.runtime.RuntimeException(
                            "RUNTIME_CONTRACT_INVALID", "unsupported event type");
        };
    }

    private static boolean terminalType(String type) {
        return type.equals("run.completed")
                || type.equals("run.failed")
                || type.equals("run.cancelled")
                || type.equals("run.superseded");
    }

    private static boolean isTerminal(String status) {
        if ("unchanged".equals(status)) return false;
        return RunStatus.fromCode(status).isTerminal();
    }

    private void auditContextAssembly(V1RunEvent event, long runId, JsonNode payload) {
        if (audit == null || !"run.context_assembled".equals(event.eventType())) return;
        RunOwner owner = store.lockOwner(runId);
        if (owner == null)
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "run owner is missing");
        TraceContextHolder.runWith(
                TraceContext.of(event.requestId(), event.traceId()),
                () ->
                        audit.record(
                                owner.userId(),
                                "agent_run",
                                Long.toString(runId),
                                "agent_run.context.assembled",
                                "success",
                                null,
                                null,
                                null,
                                Map.of(
                                        "context_source_message_ids",
                                                sourceIds(payload, "message_id"),
                                        "context_source_summary_ids",
                                                sourceIds(payload, "summary_id"),
                                        "context_source_memory_ids",
                                                sourceIds(payload, "memory_id"),
                                        "context_source_citation_ids",
                                                sourceIds(payload, "citation_id"))));
    }

    private String sourceIds(JsonNode payload, String sourceType) {
        JsonNode values = payload.path("source_ids").path(sourceType);
        if (!values.isArray()) return "";
        StringJoiner result = new StringJoiner(",");
        for (JsonNode value : values) {
            if (!value.isTextual() || value.asText().isBlank()) continue;
            String id = value.asText();
            result.add(id.substring(0, Math.min(id.length(), 128)));
        }
        return result.toString();
    }

    /** Java 重新校验 Runtime 的任务图；分类结果只能选择流程，不能直接获得执行权限。 */
    private void validateRoutedTasks(V1RunEvent event) {
        if (!("run.routed".equals(event.eventType())
                        || "run.tasks_planned".equals(event.eventType()))
                || event.payload() == null
                || (!event.payload().has("intent_tasks") && !event.payload().has("tasks"))) return;
        JsonNode rawTasks =
                event.payload().has("tasks")
                        ? event.payload().path("tasks")
                        : event.payload().path("intent_tasks");
        if (!rawTasks.isArray())
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "intent_tasks must be an array");
        List<V1IntentTask> tasks = new ArrayList<>();
        try {
            tasks.addAll(parseTasks(rawTasks));
            V1IntentTask.validatePlan(tasks);
        } catch (IllegalArgumentException exception) {
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "intent task plan is invalid");
        }
    }

    /** 在同一事务内对任务 ID、状态迁移和 checkpoint 摘要做二次校验。 */
    private void validateTaskFacts(V1RunEvent event, long runId) {
        if (V1TaskEvent.isTaskEvent(event.eventType())) {
            String taskId;
            try {
                taskId = V1TaskEvent.requireTaskId(event.payload());
            } catch (IllegalArgumentException exception) {
                reject(event, runId, "task_contract", "RUNTIME_CONTRACT_INVALID");
                throw new com.foodmate.shared.runtime.RuntimeException(
                        "RUNTIME_CONTRACT_INVALID", "task event payload is invalid");
            }
            String planJson = store.taskPlanJson(runId, event.dispatchId());
            List<V1IntentTask> plan = parsePlanJson(planJson);
            if (plan.stream().noneMatch(item -> item.taskId().equals(taskId))) {
                reject(event, runId, "unknown_task", "RUNTIME_STATE_CONFLICT");
                throw new com.foodmate.shared.runtime.RuntimeException(
                        "RUNTIME_STATE_CONFLICT", "task is not in the active plan");
            }
            validateTaskMetadata(event, taskId, plan);
            String previous = store.latestTaskEventType(runId, event.dispatchId(), taskId);
            V1TaskEvent.State previousState = V1TaskEvent.stateOf(previous);
            if (!V1TaskEvent.canTransition(previousState, event.eventType())) {
                reject(event, runId, "task_state", "RUNTIME_STATE_CONFLICT");
                throw new com.foodmate.shared.runtime.RuntimeException(
                        "RUNTIME_STATE_CONFLICT", "task state transition is invalid");
            }
            validateTaskPayload(event, runId);
        }
        if ("run.checkpoint_saved".equals(event.eventType()))
            validateCheckpointTaskSummary(event, runId);
        if ("run.completed".equals(event.eventType())) validateCompletedTaskSummary(event, runId);
    }

    /** 内存 Runtime 也执行任务事件的状态约束，避免测试路径与持久化路径语义分叉。 */
    private void validateMemoryTaskFacts(V1RunEvent event) {
        if ("run.routed".equals(event.eventType())
                || "run.tasks_planned".equals(event.eventType())) {
            JsonNode raw =
                    event.payload().has("tasks")
                            ? event.payload().path("tasks")
                            : event.payload().path("intent_tasks");
            if (raw.isArray())
                memoryTaskPlans.put(
                        event.runId(),
                        parseTasks(raw).stream()
                                .map(V1IntentTask::taskId)
                                .collect(java.util.stream.Collectors.toSet()));
        }
        if (!V1TaskEvent.isTaskEvent(event.eventType())) return;
        String taskId = V1TaskEvent.requireTaskId(event.payload());
        Set<String> plan = memoryTaskPlans.get(event.runId());
        if (plan != null && !plan.contains(taskId))
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "task is not in the active plan");
        Map<String, V1TaskEvent.State> states =
                memoryTaskStates.computeIfAbsent(event.runId(), ignored -> new HashMap<>());
        V1TaskEvent.State previous = states.get(taskId);
        if (!V1TaskEvent.canTransition(previous, event.eventType()))
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "task state transition is invalid");
        states.put(taskId, V1TaskEvent.stateOf(event.eventType()));
        validateTaskPayload(event, null);
    }

    private void validateTaskMetadata(V1RunEvent event, String taskId, List<V1IntentTask> plan) {
        V1IntentTask expected =
                plan.stream()
                        .filter(item -> item.taskId().equals(taskId))
                        .findFirst()
                        .orElseThrow();
        JsonNode payload = event.payload();
        if (payload.has("source_order")
                && payload.path("source_order").asInt() != expected.sourceOrder())
            throw taskConflict(event, "task source order does not match plan");
        if (payload.has("intent") && !payload.path("intent").asText().equals(expected.intent()))
            throw taskConflict(event, "task intent does not match plan");
    }

    private void validateTaskPayload(V1RunEvent event, Long runId) {
        JsonNode payload = event.payload();
        switch (event.eventType()) {
            case "run.task_waiting_result" -> {
                requirePayloadText(payload, "proposal_id");
                requirePayloadText(payload, "invocation_id");
            }
            case "run.task_waiting_confirmation" -> requirePayloadText(payload, "confirmation_ref");
            case "run.task_failed", "run.task_skipped" -> requirePayloadText(payload, "error_code");
            default -> {
                // task_started/completed 只需 task_id；其它字段由计划和 Proposal/Result 契约校验。
            }
        }
    }

    private void validateCheckpointTaskSummary(V1RunEvent event, long runId) {
        JsonNode payload = event.payload();
        if (!payload.has("task_plan_version")
                && !payload.has("current_task_id")
                && !payload.has("completed_task_ids")) return;
        String version = payload.path("task_plan_version").asText("");
        if (!"task-plan-v1".equals(version))
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "checkpoint task plan version is invalid");
        List<V1IntentTask> plan = parsePlanJson(store.taskPlanJson(runId, event.dispatchId()));
        if (plan.isEmpty())
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "checkpoint task plan is not acknowledged");
        Set<String> all =
                plan.stream()
                        .map(V1IntentTask::taskId)
                        .collect(java.util.stream.Collectors.toSet());
        Set<String> completed = taskIds(payload.path("completed_task_ids"), all);
        Set<String> failed = taskIds(payload.path("failed_task_ids"), all);
        Set<String> skipped = taskIds(payload.path("skipped_task_ids"), all);
        Set<String> pending = taskIds(payload.path("pending_task_ids"), all);
        Set<String> terminal = new HashSet<>(completed);
        terminal.addAll(failed);
        terminal.addAll(skipped);
        if (terminal.size() != completed.size() + failed.size() + skipped.size())
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "checkpoint task summary overlaps");
        Set<String> expectedPending = new HashSet<>(all);
        expectedPending.removeAll(terminal);
        if (!pending.equals(expectedPending))
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "checkpoint task summary is inconsistent");
        String current = payload.path("current_task_id").asText("");
        if (!current.isBlank() && !pending.contains(current))
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "checkpoint current task is not pending");
        String digest = payload.path("task_results_digest").asText("");
        if (!digest.isBlank() && !digest.matches("^sha256:[0-9a-f]{64}$"))
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "checkpoint task result digest is invalid");
    }

    private Set<String> taskIds(JsonNode values, Set<String> known) {
        if (!values.isArray())
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "checkpoint task ids must be arrays");
        Set<String> result = new HashSet<>();
        for (JsonNode value : values) {
            String id = value.asText("");
            if (!known.contains(id) || !result.add(id))
                throw new com.foodmate.shared.runtime.RuntimeException(
                        "RUNTIME_CONTRACT_INVALID", "checkpoint task id is invalid");
        }
        return result;
    }

    /** 终态事件只接受已知任务的汇总，防止 SSE 展示与 Java 已确认的任务图不一致。 */
    private void validateCompletedTaskSummary(V1RunEvent event, long runId) {
        JsonNode payload = event.payload();
        JsonNode summary = payload.path("task_summary");
        if (summary.isMissingNode()) return;
        if (!summary.isObject())
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "completed task summary is invalid");
        List<V1IntentTask> plan = parsePlanJson(store.taskPlanJson(runId, event.dispatchId()));
        if (plan.isEmpty())
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_STATE_CONFLICT", "completed task plan is not acknowledged");
        Set<String> known =
                plan.stream()
                        .map(V1IntentTask::taskId)
                        .collect(java.util.stream.Collectors.toSet());
        int total = nonNegativeCount(summary, "total");
        int completed = nonNegativeCount(summary, "completed");
        int failed = nonNegativeCount(summary, "failed");
        int skipped = nonNegativeCount(summary, "skipped");
        int waitingConfirmation = nonNegativeCount(summary, "waiting_confirmation");
        if (total != plan.size()
                || waitingConfirmation != 0
                || completed + failed + skipped != total)
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "completed task summary is inconsistent");
        validateTaskReasons(payload.path("failure_reasons"), known, failed, "failure_reasons");
        validateTaskReasons(payload.path("skipped_reasons"), known, skipped, "skipped_reasons");
        validateConfirmationResults(payload.path("confirmation_results"), known);
        String resultType = payload.path("result_type").asText("");
        if (!resultType.isBlank()
                && !Set.of("normal", "partial", "failed", "safety_degraded").contains(resultType))
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "completed result type is invalid");
    }

    private int nonNegativeCount(JsonNode summary, String field) {
        JsonNode value = summary.get(field);
        if (value == null || !value.canConvertToInt() || value.asInt() < 0)
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "completed task count is invalid");
        return value.asInt();
    }

    private void validateTaskReasons(
            JsonNode values, Set<String> known, int expectedSize, String field) {
        if (!values.isArray())
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", field + " must be an array");
        if (values.size() != expectedSize)
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", field + " count does not match summary");
        Set<String> seen = new HashSet<>();
        for (JsonNode value : values) {
            String taskId = value.path("task_id").asText("");
            String reason = value.path("reason").asText("");
            if (!value.isObject()
                    || !known.contains(taskId)
                    || reason.isBlank()
                    || !seen.add(taskId))
                throw new com.foodmate.shared.runtime.RuntimeException(
                        "RUNTIME_CONTRACT_INVALID", field + " contains an invalid task");
        }
    }

    private void validateConfirmationResults(JsonNode values, Set<String> known) {
        if (!values.isArray())
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "confirmation_results must be an array");
        Set<String> seen = new HashSet<>();
        for (JsonNode value : values) {
            String taskId = value.path("task_id").asText("");
            String status = value.path("status").asText("");
            if (!value.isObject()
                    || !known.contains(taskId)
                    || !Set.of("confirmed", "rejected", "pending").contains(status)
                    || !seen.add(taskId))
                throw new com.foodmate.shared.runtime.RuntimeException(
                        "RUNTIME_CONTRACT_INVALID", "confirmation result is invalid");
        }
    }

    private List<V1IntentTask> parsePlanJson(String json) {
        if (json == null || json.isBlank() || "null".equals(json)) return List.of();
        try {
            JsonNode raw = mapper.readTree(json);
            if (!raw.isArray()) throw new IllegalArgumentException("task plan must be an array");
            List<V1IntentTask> tasks = parseTasks(raw);
            V1IntentTask.validatePlan(tasks);
            return tasks;
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "task plan is invalid");
        }
    }

    private List<V1IntentTask> parseTasks(JsonNode rawTasks) {
        try {
            ObjectMapper reader =
                    mapper.copy()
                            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
            List<V1IntentTask> tasks = new ArrayList<>();
            for (JsonNode rawTask : rawTasks)
                tasks.add(reader.treeToValue(rawTask, V1IntentTask.class));
            return tasks;
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "intent task plan is invalid");
        }
    }

    private void requirePayloadText(JsonNode payload, String field) {
        if (payload.path(field).asText("").isBlank())
            throw new com.foodmate.shared.runtime.RuntimeException(
                    "RUNTIME_CONTRACT_INVALID", "task event field is missing: " + field);
    }

    private com.foodmate.shared.runtime.RuntimeException taskConflict(
            V1RunEvent event, String message) {
        if (store != null)
            reject(event, parseRunId(event.runId()), "task_contract", "RUNTIME_STATE_CONFLICT");
        return new com.foodmate.shared.runtime.RuntimeException("RUNTIME_STATE_CONFLICT", message);
    }

    private void persistModelUsage(long runId, V1RunEvent event) {
        JsonNode payload = event.payload();
        ObjectNode usage =
                payload.path("usage").isObject()
                        ? payload.path("usage").deepCopy()
                        : mapper.createObjectNode();
        // usage_json 同时保留供应商 attempt 和价格版本，便于事后按原始计价配置审计成本。
        String modelCallId = modelCallId(payload, event.eventId());
        usage.put("model_call_id", modelCallId);
        copyField(usage, payload, "provider_attempt_id");
        copyField(usage, payload, "provider_request_id");
        copyField(usage, payload, "eval_id");
        copyField(usage, payload, "prompt_version");
        copyField(usage, payload, "rubric_version");
        copyField(usage, payload, "price_version");
        copyField(usage, payload, "route_version");
        copyField(usage, payload, "budget_policy_version");
        copyField(usage, payload.path("cost"), "currency");
        JsonNode amount = payload.path("cost").path("amount");
        store.insertUsage(
                ids.nextId(),
                modelCallId,
                event.traceId(),
                string(payload.get("scene")),
                string(payload.get("provider_code")),
                string(payload.get("model_name")),
                json(usage),
                number(payload.get("latency_ms")),
                amount.isMissingNode() || amount.isNull()
                        ? null
                        : new java.math.BigDecimal(amount.asText()),
                payload.path("status").asText("success"),
                string(payload.get("route_version")),
                string(payload.get("price_version")),
                string(payload.get("budget_policy_version")));
    }

    /** V1 表的唯一 request_id 在兼容期承载逻辑模型调用 ID，而不是事件传输 ID。 */
    private static String modelCallId(JsonNode payload, String eventId) {
        String value = string(payload.get("model_call_id"));
        return value == null || value.isBlank() ? eventId : value;
    }

    private void persistAssistantMessage(long runId, JsonNode result) {
        String text = string(result.get("answer"));
        if (text == null || text.isBlank()) return;
        if (store.assistantExists(runId)) return;
        RunOwner owner = store.lockOwner(runId);
        if (owner == null) return;
        store.lockMessageSequence(owner.sessionId());
        int sequence = store.nextMessageSequence(owner.sessionId());
        store.insertAssistant(ids.nextId(), runId, owner, text, json(result), sequence);
        store.touchSession(owner.sessionId());
    }

    private static String string(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode() ? null : value.asText();
    }

    private JsonNode visibleCitations(JsonNode payload) {
        if (store == null || !payload.isObject() || !payload.has("citations")) return payload;
        ObjectNode copy = ((ObjectNode) payload).deepCopy();
        var allowed = mapper.createArrayNode();
        JsonNode citations = payload.path("citations");
        if (citations.isArray()) {
            for (JsonNode citation : citations) {
                try {
                    long documentId = Long.parseLong(citation.path("document_id").asText());
                    String version = citation.path("version").asText();
                    if (!version.isBlank() && store.publicCitationVisible(documentId, version))
                        allowed.add(citation);
                } catch (NumberFormatException ignored) {
                    // Invalid citations are not allowed into persisted SSE projections.
                }
            }
        }
        copy.set("citations", allowed);
        return copy;
    }

    private static Integer number(JsonNode value) {
        try {
            return value == null || value.isNull() || value.isMissingNode()
                    ? null
                    : Integer.valueOf(value.asText());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static void copyField(ObjectNode target, JsonNode source, String field) {
        JsonNode value = source.get(field);
        target.set(
                field,
                value == null ? com.fasterxml.jackson.databind.node.NullNode.instance : value);
    }

    private MemoryCandidateService.CompletedRunPayload completedRunPayload(JsonNode payload) {
        JsonNode rawCandidates = payload.get("memory_candidates");
        if (rawCandidates == null || !rawCandidates.isArray())
            return new MemoryCandidateService.CompletedRunPayload(List.of());
        List<MemoryCandidateService.MemoryCandidate> candidates = new ArrayList<>();
        for (JsonNode candidate : rawCandidates) {
            if (!candidate.isObject()) continue;
            List<String> sourceMessageIds = new ArrayList<>();
            JsonNode rawIds = candidate.get("source_message_ids");
            if (rawIds != null && rawIds.isArray()) {
                for (JsonNode id : rawIds) {
                    if (id.isTextual() && !id.asText().isBlank()) sourceMessageIds.add(id.asText());
                }
            }
            candidates.add(
                    new MemoryCandidateService.MemoryCandidate(
                            string(candidate.get("memory_type")),
                            string(candidate.get("memory_key")),
                            candidate.get("memory_value"),
                            decimal(candidate.get("confidence")),
                            string(candidate.get("source")),
                            string(candidate.get("scope")),
                            sourceMessageIds));
        }
        return new MemoryCandidateService.CompletedRunPayload(candidates);
    }

    private static java.math.BigDecimal decimal(JsonNode value) {
        try {
            return value == null || value.isNull() || value.isMissingNode()
                    ? null
                    : new java.math.BigDecimal(value.asText());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
