package com.foodmate.application.runtime.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.common.service.OperationAuditService;
import com.foodmate.application.runtime.admission.AgentAdmissionService;
import com.foodmate.application.runtime.port.out.RuntimeRecoveryRepository;
import com.foodmate.application.runtime.port.out.RuntimeRecoveryRepository.CheckpointFact;
import com.foodmate.application.runtime.port.out.RuntimeRecoveryRepository.RecoveryRequest;
import com.foodmate.application.runtime.port.out.RuntimeRecoveryRepository.RecoveryRun;
import com.foodmate.application.runtime.service.RuntimeRecoveryService;
import com.foodmate.application.runtime.service.RuntimeRecoveryService.RecoveryCommand;
import com.foodmate.shared.id.IdGenerator;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.enums.RunStatus;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 仅在 Java 完成持久化 Run 事实对账后创建新的派发尝试。 */
@Service
public class RuntimeRecoveryServiceImpl implements RuntimeRecoveryService {
    private final RuntimeRecoveryRepository store;
    private final IdGenerator ids;
    private final AgentAdmissionService admission;
    private final ObjectMapper mapper =
            new ObjectMapper()
                    .findAndRegisterModules()
                    .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
                    .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    private final int queuePriority;
    private final OperationAuditService audit;

    public RuntimeRecoveryServiceImpl(
            ObjectProvider<RuntimeRecoveryRepository> store,
            IdGenerator ids,
            AgentAdmissionService admission,
            int queuePriority) {
        this(store, ids, admission, null, queuePriority);
    }

    @Autowired
    public RuntimeRecoveryServiceImpl(
            ObjectProvider<RuntimeRecoveryRepository> store,
            IdGenerator ids,
            AgentAdmissionService admission,
            ObjectProvider<OperationAuditService> audit,
            @Value("${FOODMATE_AGENT_RECOVERY_QUEUE_PRIORITY:10}") int queuePriority) {
        this.store = store.getIfAvailable();
        this.ids = ids;
        this.admission = admission;
        this.queuePriority = queuePriority;
        this.audit = audit == null ? null : audit.getIfAvailable();
    }

    @Transactional
    @Override
    public RecoveryResult recover(RecoveryCommand command) {
        try {
            return recoverInternal(command, List.of(), List.of());
        } catch (RuntimeException exception) {
            if (audit != null && command != null)
                audit.recordFailure(
                        command.userId(),
                        "agent_run",
                        Long.toString(command.runId()),
                        "agent_run.checkpoint.recover",
                        "failed",
                        runtimeErrorCode(exception),
                        command.checkpointDigest(),
                        null,
                        Map.of("exception_type", exception.getClass().getSimpleName()));
            throw exception;
        }
    }

    private RecoveryResult recoverInternal(
            RecoveryCommand command,
            List<String> confirmedApprovalRequestIds,
            List<String> rejectedApprovalRequestIds) {
        if (store == null) throw error("RUNTIME_UNAVAILABLE", "database is not configured");
        RecoveryRequest request =
                new RecoveryRequest(
                        command.userId(),
                        command.runId(),
                        command.checkpointVersion(),
                        command.checkpointDigest(),
                        command.completedInvocationIds());
        if (request.checkpointVersion() < 1
                || blank(request.checkpointDigest())
                || request.checkpointDigest().length() > 71)
            throw error("RECOVERY_CONTEXT_INVALID", "checkpoint metadata is required");

        RecoveryRun run = store.lockRun(request.runId(), request.userId());
        if (run == null) throw error("RUNTIME_NOT_FOUND", "run does not belong to user");
        if (RunStatus.fromCode(run.status()).isTerminal())
            throw error("RECOVERY_RUN_TERMINAL", "terminal Run cannot be resumed");
        if (run.deadline() == null || !run.deadline().isAfter(Instant.now()))
            throw error("RUNTIME_DEADLINE_EXCEEDED", "Run deadline has expired");
        if (run.payload() == null || run.payload().isBlank())
            throw error("RUNTIME_CONTRACT_INVALID", "previous dispatch payload is missing");
        CheckpointFact checkpoint =
                store.latestCheckpoint(request.runId(), run.previousDispatchId());
        validateCheckpoint(request, run, checkpoint);
        List<String> completedToolResults = store.completedToolResults(request.runId());
        List<String> confirmedProposalPayloads =
                confirmedApprovalRequestIds == null || confirmedApprovalRequestIds.isEmpty()
                        ? List.of()
                        : store.confirmedProposalPayloads(
                                request.runId(), confirmedApprovalRequestIds);
        List<String> effectiveInvocationIds = mergeInvocationIds(request, completedToolResults);
        List<String> persistedInvocations = store.completedInvocationIds(request.runId());
        if (persistedInvocations == null
                || !Set.copyOf(effectiveInvocationIds).containsAll(persistedInvocations))
            throw error(
                    "RECOVERY_COMPLETED_INVOCATIONS_MISMATCH",
                    "recovery request does not include all completed invocations");
        RecoveryRequest effectiveRequest =
                new RecoveryRequest(
                        request.userId(),
                        request.runId(),
                        request.checkpointVersion(),
                        request.checkpointDigest(),
                        effectiveInvocationIds);

        String dispatchId = "dsp_" + UUID.randomUUID().toString().replace("-", "");
        int attempt = run.previousAttempt() + 1;
        String payload =
                withRecoveryContext(
                        run.payload(),
                        effectiveRequest,
                        run.previousDispatchId(),
                        dispatchId,
                        attempt,
                        run.deadline(),
                        run.budgetRevision(),
                        completedToolResults,
                        checkpoint,
                        confirmedApprovalRequestIds,
                        rejectedApprovalRequestIds,
                        confirmedProposalPayloads);
        return enqueueAttempt(
                run,
                request.userId(),
                request.runId(),
                payload,
                "agent_run.checkpoint.recover",
                request.checkpointDigest(),
                Map.of(
                        "checkpoint_version", request.checkpointVersion(),
                        "completed_invocation_count", effectiveInvocationIds.size()));
    }

    private RecoveryResult enqueueAttempt(
            RecoveryRun run,
            long userId,
            long runId,
            String rawPayload,
            String auditAction,
            String confirmationDigest,
            Map<String, Object> auditDetails) {
        String requestHash = digestWithoutRequestHash(rawPayload);
        String payload = replaceRequestHash(rawPayload, requestHash);
        String dispatchId = readDispatchId(payload);
        int attempt = readAttempt(payload);
        long dispatchRowId = ids.nextId();
        long epoch = run.previousEpoch() + 1;

        store.expireDispatch(run.dispatchRowId());
        store.expireOutbox(run.dispatchRowId());
        store.insertDispatch(
                dispatchRowId,
                runId,
                dispatchId,
                attempt,
                epoch,
                "fence_" + UUID.randomUUID().toString().replace("-", ""),
                run.deadline());
        store.insertOutbox(
                ids.nextId(),
                dispatchRowId,
                runId,
                dispatchId,
                attempt,
                run.deadline(),
                epoch,
                payload,
                requestHash);
        AgentAdmissionService.Admission admissionResult =
                admission.admit(Long.toString(runId), userId, run.sessionId(), queuePriority);
        if (admissionResult.state() == AgentAdmissionService.State.QUEUED)
            store.markOutboxQueued(runId, dispatchId, queuePriority);
        store.markRunQueued(runId, dispatchRowId);
        RecoveryResult result =
                new RecoveryResult(Long.toString(runId), dispatchId, attempt, "queued");
        if (audit != null) {
            Map<String, Object> details = new HashMap<>(auditDetails);
            details.put("attempt", attempt);
            audit.record(
                    userId,
                    "agent_run",
                    Long.toString(runId),
                    auditAction,
                    "success",
                    null,
                    confirmationDigest,
                    null,
                    details);
        }
        return result;
    }

    private String withNewAttempt(String payload, Instant deadline, int attempt) {
        try {
            ObjectNode root = (ObjectNode) mapper.readTree(payload);
            root.put("dispatch_id", "dsp_" + UUID.randomUUID().toString().replace("-", ""));
            root.put("attempt", attempt);
            root.put("request_id", "req_" + UUID.randomUUID().toString().replace("-", ""));
            root.put("deadline_at", deadline.toString());
            return mapper.writeValueAsString(root);
        } catch (JsonProcessingException | ClassCastException exception) {
            throw error("RUNTIME_CONTRACT_INVALID", "stored dispatch payload is invalid");
        }
    }

    private String readDispatchId(String payload) {
        try {
            String value = mapper.readTree(payload).path("dispatch_id").asText("");
            if (value.isBlank()) throw new IllegalArgumentException("dispatch_id is missing");
            return value;
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            throw error("RUNTIME_CONTRACT_INVALID", "dispatch payload is invalid");
        }
    }

    private int readAttempt(String payload) {
        try {
            int value = mapper.readTree(payload).path("attempt").asInt(0);
            if (value < 1) throw new IllegalArgumentException("attempt is invalid");
            return value;
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            throw error("RUNTIME_CONTRACT_INVALID", "dispatch payload is invalid");
        }
    }

    /** 已确认的工具或预算恢复使用的正式触发入口：Java 读取持久化 checkpoint 事件，不信任浏览器重建 checkpoint 元数据。 */
    @Transactional
    @Override
    public RecoveryResult recoverFromPersistedCheckpoint(long userId, long runId) {
        return recoverFromPersistedCheckpoint(userId, runId, List.of(), List.of());
    }

    @Transactional
    @Override
    public RecoveryResult recoverFromPersistedCheckpoint(
            long userId,
            long runId,
            List<String> confirmedApprovalRequestIds,
            List<String> rejectedApprovalRequestIds) {
        if (store == null) throw error("RUNTIME_UNAVAILABLE", "database is not configured");
        RecoveryRun run = store.lockRun(runId, userId);
        if (run == null) throw error("RUNTIME_NOT_FOUND", "run does not belong to user");
        CheckpointFact checkpoint = store.latestCheckpoint(runId, run.previousDispatchId());
        if (checkpoint == null)
            throw error("RECOVERY_CHECKPOINT_NOT_FOUND", "no Java-acknowledged checkpoint exists");
        return recoverInternal(
                new RecoveryCommand(
                        userId,
                        runId,
                        checkpoint.version(),
                        checkpoint.digest(),
                        readInvocationIds(checkpoint.completedInvocationIdsJson())),
                confirmedApprovalRequestIds == null
                        ? List.of()
                        : List.copyOf(confirmedApprovalRequestIds),
                rejectedApprovalRequestIds == null
                        ? List.of()
                        : List.copyOf(rejectedApprovalRequestIds));
    }

    @Transactional
    @Override
    public RecoveryResult retryFailedRun(long userId, long runId) {
        try {
            return retryFailedRunInternal(userId, runId);
        } catch (RuntimeException exception) {
            if (audit != null)
                audit.recordFailure(
                        userId,
                        "agent_run",
                        Long.toString(runId),
                        "agent_run.retry",
                        "failed",
                        runtimeErrorCode(exception),
                        null,
                        null,
                        Map.of("exception_type", exception.getClass().getSimpleName()));
            throw exception;
        }
    }

    private RecoveryResult retryFailedRunInternal(long userId, long runId) {
        if (store == null) throw error("RUNTIME_UNAVAILABLE", "database is not configured");
        RecoveryRun run = store.lockRun(runId, userId);
        if (run == null) throw error("RUNTIME_NOT_FOUND", "run does not belong to user");
        if (!RunStatus.FAILED.code().equals(run.status()))
            throw error("RUNTIME_STATE_CONFLICT", "only a failed Run can be retried");
        if (!run.retryableFailure())
            throw error("RUNTIME_RETRY_NOT_ALLOWED", "the failed Run is not retryable");
        int retriesUsed = Math.max(0, run.previousAttempt() - 1);
        if (retriesUsed >= run.maxStepRetries())
            throw error(
                    "RUNTIME_RETRY_LIMIT_EXCEEDED", "the failed Run has reached its retry limit");
        if (run.deadline() == null || !run.deadline().isAfter(Instant.now()))
            throw error("RUNTIME_DEADLINE_EXCEEDED", "Run deadline has expired");
        if (run.payload() == null || run.payload().isBlank())
            throw error("RUNTIME_CONTRACT_INVALID", "previous dispatch payload is missing");

        String payload;
        Map<String, Object> auditDetails = new HashMap<>();
        CheckpointFact checkpoint = store.latestCheckpoint(runId, run.previousDispatchId());
        if (checkpoint == null) {
            // 没有当前 dispatch 的 checkpoint 时，只能重放尚未进入工具副作用边界的原始命令。
            payload = withNewAttempt(run.payload(), run.deadline(), run.previousAttempt() + 1);
            auditDetails.put("checkpoint_reused", false);
        } else {
            RecoveryRequest request =
                    new RecoveryRequest(
                            userId,
                            runId,
                            checkpoint.version(),
                            checkpoint.digest(),
                            readInvocationIds(checkpoint.completedInvocationIdsJson()));
            validateCheckpoint(request, run, checkpoint);
            List<String> completedToolResults = store.completedToolResults(runId);
            List<String> effectiveInvocationIds = mergeInvocationIds(request, completedToolResults);
            List<String> persistedInvocations = store.completedInvocationIds(runId);
            if (persistedInvocations == null
                    || !Set.copyOf(effectiveInvocationIds).containsAll(persistedInvocations))
                throw error(
                        "RECOVERY_COMPLETED_INVOCATIONS_MISMATCH",
                        "recovery request does not include all completed invocations");
            RecoveryRequest effectiveRequest =
                    new RecoveryRequest(
                            userId,
                            runId,
                            checkpoint.version(),
                            checkpoint.digest(),
                            effectiveInvocationIds);
            String dispatchId = "dsp_" + UUID.randomUUID().toString().replace("-", "");
            payload =
                    withRecoveryContext(
                            run.payload(),
                            effectiveRequest,
                            run.previousDispatchId(),
                            dispatchId,
                            run.previousAttempt() + 1,
                            run.deadline(),
                            run.budgetRevision(),
                            completedToolResults,
                            checkpoint,
                            List.of(),
                            List.of(),
                            List.of());
            auditDetails.put("checkpoint_reused", true);
            auditDetails.put("checkpoint_version", checkpoint.version());
            auditDetails.put("completed_invocation_count", effectiveInvocationIds.size());
        }
        return enqueueAttempt(run, userId, runId, payload, "agent_run.retry", null, auditDetails);
    }

    private void validateCheckpoint(
            RecoveryRequest request, RecoveryRun run, CheckpointFact checkpoint) {
        if (checkpoint == null)
            throw error(
                    "RECOVERY_CHECKPOINT_NOT_FOUND",
                    "checkpoint event has not been acknowledged by Java");
        if (checkpoint.version() != request.checkpointVersion()
                || !checkpoint.digest().equals(request.checkpointDigest()))
            throw error(
                    "RECOVERY_CONTEXT_CONFLICT",
                    "checkpoint metadata does not match Java event facts");
        if (checkpoint.budgetRevision() != run.budgetRevision())
            throw error("RECOVERY_BUDGET_REVISION_CONFLICT", "checkpoint budget is stale");
        if (!List.of("tool_wait", "execution").contains(checkpoint.currentNode()))
            throw error("RECOVERY_CONTEXT_INVALID", "checkpoint node cannot be resumed");
    }

    private List<String> readInvocationIds(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            JsonNode node = mapper.readTree(json);
            if (!node.isArray()) throw new IllegalArgumentException("not an array");
            List<String> result = new ArrayList<>();
            for (JsonNode item : node) {
                if (!item.isTextual() || item.asText().isBlank())
                    throw new IllegalArgumentException("invalid invocation id");
                result.add(item.asText());
            }
            return List.copyOf(result);
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            throw error("RECOVERY_CONTEXT_INVALID", "checkpoint invocation list is invalid");
        }
    }

    private List<String> mergeInvocationIds(
            RecoveryRequest request, List<String> completedToolResults) {
        LinkedHashSet<String> result = new LinkedHashSet<>(request.completedInvocationIds());
        for (String raw : completedToolResults == null ? List.<String>of() : completedToolResults) {
            try {
                JsonNode node = mapper.readTree(raw);
                String invocationId = node.path("invocation_id").asText("");
                if (invocationId.isBlank())
                    throw new IllegalArgumentException("missing invocation id");
                result.add(invocationId);
            } catch (JsonProcessingException | IllegalArgumentException exception) {
                throw error("RECOVERY_CONTEXT_INVALID", "completed Tool Result is invalid");
            }
        }
        return List.copyOf(result);
    }

    private String withRecoveryContext(
            String payload,
            RecoveryRequest request,
            String previousDispatchId,
            String dispatchId,
            int attempt,
            Instant deadline,
            int budgetRevision,
            List<String> completedToolResults,
            CheckpointFact checkpoint,
            List<String> confirmedApprovalRequestIds,
            List<String> rejectedApprovalRequestIds,
            List<String> confirmedProposalPayloads) {
        try {
            ObjectNode root = (ObjectNode) mapper.readTree(payload);
            root.put("dispatch_id", dispatchId);
            root.put("attempt", attempt);
            root.put("request_id", "req_" + UUID.randomUUID().toString().replace("-", ""));
            root.put("deadline_at", deadline.toString());
            ObjectNode recovery = root.putObject("recovery_context");
            recovery.put("previous_dispatch_id", previousDispatchId);
            recovery.put("previous_attempt", attempt - 1);
            recovery.put("checkpoint_version", request.checkpointVersion());
            recovery.put("checkpoint_digest", request.checkpointDigest());
            recovery.put("budget_revision", budgetRevision);
            ArrayNode completed = recovery.putArray("completed_invocation_ids");
            request.completedInvocationIds().forEach(completed::add);
            ArrayNode results = recovery.putArray("completed_tool_results");
            for (String result :
                    completedToolResults == null ? List.<String>of() : completedToolResults) {
                try {
                    results.add(mapper.readTree(result));
                } catch (JsonProcessingException exception) {
                    throw error("RECOVERY_CONTEXT_INVALID", "completed Tool Result is invalid");
                }
            }
            ObjectNode taskPlan = recoveredTaskPlan(checkpoint, completedToolResults);
            if (taskPlan != null) recovery.set("task_plan", taskPlan);
            addStringArray(recovery, "confirmed_approval_request_ids", confirmedApprovalRequestIds);
            addStringArray(recovery, "rejected_approval_request_ids", rejectedApprovalRequestIds);
            ArrayNode proposals = recovery.putArray("confirmed_tool_proposals");
            for (String proposal :
                    confirmedProposalPayloads == null
                            ? List.<String>of()
                            : confirmedProposalPayloads) {
                try {
                    proposals.add(mapper.readTree(proposal));
                } catch (JsonProcessingException exception) {
                    throw error("RECOVERY_CONTEXT_INVALID", "confirmed Tool Proposal is invalid");
                }
            }
            JsonNode modelTotals = recoveredModelTotals(checkpoint);
            if (modelTotals != null) recovery.set("model_totals", modelTotals);
            return mapper.writeValueAsString(root);
        } catch (JsonProcessingException | ClassCastException exception) {
            throw error("RUNTIME_CONTRACT_INVALID", "stored dispatch payload is invalid");
        }
    }

    private JsonNode recoveredModelTotals(CheckpointFact checkpoint) {
        if (checkpoint == null || blank(checkpoint.modelTotalsJson())) return null;
        try {
            JsonNode modelTotals = mapper.readTree(checkpoint.modelTotalsJson());
            if (!modelTotals.isObject())
                throw new IllegalArgumentException("model totals is not object");
            mapper.treeToValue(modelTotals, V1RunCommand.ModelTotals.class);
            return modelTotals;
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            throw error("RECOVERY_CONTEXT_INVALID", "checkpoint model totals are invalid");
        }
    }

    private void addStringArray(ObjectNode parent, String field, List<String> values) {
        ArrayNode target = parent.putArray(field);
        for (String value : values == null ? List.<String>of() : values) {
            if (value != null && !value.isBlank()) target.add(value);
        }
    }

    /** 根据 Java 已确认的 checkpoint 摘要重建任务状态；不能把旧 dispatch 的完整 checkpoint 原文当作业务真值。 */
    private ObjectNode recoveredTaskPlan(
            CheckpointFact checkpoint, List<String> completedToolResults) {
        if (checkpoint == null || blank(checkpoint.taskPlanJson())) return null;
        try {
            JsonNode raw = mapper.readTree(checkpoint.taskPlanJson());
            if (!raw.isObject() || !raw.path("tasks").isArray())
                throw new IllegalArgumentException("task plan is invalid");
            ObjectNode plan = (ObjectNode) raw.deepCopy();
            Set<String> completed =
                    new LinkedHashSet<>(readInvocationIds(checkpoint.completedTaskIdsJson()));
            Set<String> failed =
                    new LinkedHashSet<>(readInvocationIds(checkpoint.failedTaskIdsJson()));
            Set<String> skipped =
                    new LinkedHashSet<>(readInvocationIds(checkpoint.skippedTaskIdsJson()));
            String currentTaskId = checkpoint.currentTaskId();
            for (JsonNode rawTask : plan.path("tasks")) {
                if (!rawTask.isObject()) throw new IllegalArgumentException("task is invalid");
                ObjectNode task = (ObjectNode) rawTask;
                String taskId = task.path("task_id").asText("");
                if (taskId.isBlank()) throw new IllegalArgumentException("task id is missing");
                if (completed.contains(taskId)) task.put("status", "completed");
                else if (failed.contains(taskId)) {
                    task.put("status", "failed");
                    task.put("error_code", "RECOVERED_TASK_FAILED");
                } else if (skipped.contains(taskId)) {
                    task.put("status", "skipped");
                    task.put("error_code", "RECOVERED_TASK_SKIPPED");
                } else if (taskId.equals(currentTaskId)
                        && "tool_wait".equals(checkpoint.currentNode())) {
                    task.put("status", "waiting_result");
                } else if ("waiting_confirmation".equals(task.path("status").asText())) {
                    // 审批恢复必须保留原预览和确认引用，Runtime 才能区分已确认与仍待确认任务。
                    task.put("status", "waiting_confirmation");
                } else {
                    task.put("status", "pending");
                }
            }
            if (currentTaskId == null || currentTaskId.isBlank()) plan.putNull("current_task_id");
            else plan.put("current_task_id", currentTaskId);
            attachRecoveredResults(plan, completedToolResults);
            return plan;
        } catch (JsonProcessingException
                | ClassCastException
                | IllegalArgumentException exception) {
            throw error("RECOVERY_TASK_PLAN_INVALID", "checkpoint task plan is invalid");
        }
    }

    /** 将已完成的 Java Result 绑定回任务，供 Runtime 汇总时保留任务归属。 */
    private void attachRecoveredResults(ObjectNode plan, List<String> completedToolResults)
            throws JsonProcessingException {
        if (completedToolResults == null) return;
        for (String rawResult : completedToolResults) {
            JsonNode result = mapper.readTree(rawResult);
            String taskId = result.path("task_id").asText("");
            if (taskId.isBlank()) continue;
            for (JsonNode rawTask : plan.path("tasks")) {
                if (rawTask.isObject() && taskId.equals(rawTask.path("task_id").asText(""))) {
                    ((ObjectNode) rawTask).set("result", result.deepCopy());
                    break;
                }
            }
        }
    }

    private String replaceRequestHash(String payload, String hash) {
        try {
            ObjectNode root = (ObjectNode) mapper.readTree(payload);
            root.put("request_hash", hash);
            return mapper.writeValueAsString(root);
        } catch (JsonProcessingException exception) {
            throw error("RUNTIME_CONTRACT_INVALID", "recovery payload is invalid");
        }
    }

    private String digestWithoutRequestHash(String payload) {
        try {
            ObjectNode root = (ObjectNode) mapper.readTree(payload);
            root.remove("request_hash");
            return "sha256:"
                    + hex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(mapper.writeValueAsBytes(root)));
        } catch (JsonProcessingException | NoSuchAlgorithmException exception) {
            throw error("RUNTIME_CONTRACT_INVALID", "cannot hash recovery payload");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static com.foodmate.shared.runtime.RuntimeException error(String code, String message) {
        return new com.foodmate.shared.runtime.RuntimeException(code, message);
    }

    private static String runtimeErrorCode(RuntimeException exception) {
        if (exception instanceof com.foodmate.shared.runtime.RuntimeException runtime)
            return runtime.code();
        return "RUNTIME_RECOVERY_FAILED";
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format("%02x", value));
        return result.toString();
    }
}
