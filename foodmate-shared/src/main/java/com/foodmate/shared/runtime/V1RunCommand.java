package com.foodmate.shared.runtime;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** V1 Java 控制面发送给 Java Runtime 的 RunCommand 命令信封。 */
public record V1RunCommand(
        @JsonProperty("schema_version") String schemaVersion,
        @JsonProperty("run_id") String runId,
        @JsonProperty("dispatch_id") String dispatchId,
        int attempt,
        @JsonProperty("request_id") String requestId,
        @JsonProperty("trace_id") String traceId,
        @JsonProperty("request_hash") String requestHash,
        @JsonProperty("deadline_at") Instant deadlineAt,
        V1Message message,
        @JsonProperty("authorized_context") AuthorizedContext authorizedContext,
        @JsonProperty("runtime_options") RuntimeOptions runtimeOptions,
        @JsonProperty("recovery_context") @JsonInclude(JsonInclude.Include.NON_EMPTY)
                RecoveryContext recoveryContext) {
    public V1RunCommand {
        require(schemaVersion, "schemaVersion");
        require(runId, "runId");
        require(dispatchId, "dispatchId");
        require(requestId, "requestId");
        require(traceId, "traceId");
        require(requestHash, "requestHash");
        Objects.requireNonNull(deadlineAt, "deadlineAt");
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(authorizedContext, "authorizedContext");
        Objects.requireNonNull(runtimeOptions, "runtimeOptions");
        if (!"v1".equals(schemaVersion))
            throw new IllegalArgumentException("schemaVersion must be v1");
        if (attempt < 1) throw new IllegalArgumentException("attempt must be positive");
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank())
            throw new IllegalArgumentException(name + " must not be blank");
    }

    /** 触发 AgentRun 的用户消息。 */
    public record V1Message(
            @JsonProperty("message_id") String messageId,
            String content,
            List<JsonNode> attachments) {
        public V1Message {
            require(messageId, "messageId");
            require(content, "content");
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
        }
    }

    /** Java 授权的上下文快照，Runtime 不得扩大其范围。 */
    public record AuthorizedContext(
            @JsonProperty("session_id") String sessionId,
            String timezone,
            String locale,
            @JsonProperty("tool_contract_version") String toolContractVersion,
            @JsonProperty("recent_messages") List<RecentMessage> recentMessages,
            @JsonProperty("session_summary") SessionSummary sessionSummary,
            @JsonProperty("long_term_memories") List<MemoryContext> longTermMemories,
            @JsonProperty("sql_read_request") SqlReadRequest sqlReadRequest,
            @JsonProperty("knowledge_scope") String knowledgeScope,
            @JsonProperty("food_log_writer_authorized") boolean foodLogWriterAuthorized,
            @JsonProperty("meal_plan_writer_authorized") boolean mealPlanWriterAuthorized,
            @JsonProperty("calculator_request") @JsonInclude(JsonInclude.Include.NON_EMPTY)
                    JsonNode calculatorRequest,
            @JsonProperty("food_log_writer_request") @JsonInclude(JsonInclude.Include.NON_EMPTY)
                    JsonNode foodLogWriterRequest,
            @JsonProperty("meal_plan_writer_request") @JsonInclude(JsonInclude.Include.NON_EMPTY)
                    JsonNode mealPlanWriterRequest,
            @JsonProperty("plan_validator_request") @JsonInclude(JsonInclude.Include.NON_EMPTY)
                    JsonNode planValidatorRequest,
            @JsonProperty("tool_results") @JsonInclude(JsonInclude.Include.NON_EMPTY)
                    List<JsonNode> toolResults) {
        public AuthorizedContext(
                String sessionId,
                String timezone,
                String locale,
                String toolContractVersion,
                List<RecentMessage> recentMessages,
                SessionSummary sessionSummary,
                List<MemoryContext> longTermMemories,
                SqlReadRequest sqlReadRequest,
                String knowledgeScope,
                boolean foodLogWriterAuthorized) {
            this(
                    sessionId,
                    timezone,
                    locale,
                    toolContractVersion,
                    recentMessages,
                    sessionSummary,
                    longTermMemories,
                    sqlReadRequest,
                    knowledgeScope,
                    foodLogWriterAuthorized,
                    false,
                    null,
                    null,
                    null,
                    null,
                    List.of());
        }

        /** 保持已有控制面构造方式兼容。 */
        public AuthorizedContext(
                String sessionId,
                String timezone,
                String locale,
                String toolContractVersion,
                List<RecentMessage> recentMessages,
                SessionSummary sessionSummary,
                List<MemoryContext> longTermMemories,
                SqlReadRequest sqlReadRequest,
                String knowledgeScope,
                boolean foodLogWriterAuthorized,
                boolean mealPlanWriterAuthorized) {
            this(
                    sessionId,
                    timezone,
                    locale,
                    toolContractVersion,
                    recentMessages,
                    sessionSummary,
                    longTermMemories,
                    sqlReadRequest,
                    knowledgeScope,
                    foodLogWriterAuthorized,
                    mealPlanWriterAuthorized,
                    null,
                    null,
                    null,
                    null,
                    List.of());
        }

        public AuthorizedContext(
                String sessionId,
                String timezone,
                String locale,
                String toolContractVersion,
                List<RecentMessage> recentMessages,
                SessionSummary sessionSummary,
                List<MemoryContext> longTermMemories,
                SqlReadRequest sqlReadRequest,
                String knowledgeScope) {
            this(
                    sessionId,
                    timezone,
                    locale,
                    toolContractVersion,
                    recentMessages,
                    sessionSummary,
                    longTermMemories,
                    sqlReadRequest,
                    knowledgeScope,
                    false,
                    false,
                    null,
                    null,
                    null,
                    null,
                    List.of());
        }

        public AuthorizedContext {
            recentMessages = recentMessages == null ? List.of() : List.copyOf(recentMessages);
            longTermMemories = longTermMemories == null ? List.of() : List.copyOf(longTermMemories);
            toolResults = toolResults == null ? List.of() : List.copyOf(toolResults);
        }
    }

    /** 授权上下文中包含的近期会话项。 */
    public record RecentMessage(
            @JsonProperty("message_id") String messageId,
            String role,
            String content,
            @JsonProperty("sequence_no") Integer sequenceNo) {}

    /** 提供给 Runtime 的历史持久化摘要快照。 */
    public record SessionSummary(
            @JsonProperty("summary_id") String summaryId,
            @JsonProperty("summary_text") String summaryText,
            @JsonProperty("key_constraints") String keyConstraints,
            @JsonProperty("covered_from_sequence") Integer coveredFromSequence,
            @JsonProperty("covered_to_sequence") Integer coveredToSequence,
            @JsonProperty("source_message_count") Integer sourceMessageCount,
            @JsonProperty("prompt_version") String promptVersion,
            @JsonProperty("content_digest") String contentDigest,
            Integer version) {}

    /** 已确认且允许本次 AgentRun 使用的长期记忆项。 */
    public record MemoryContext(
            @JsonProperty("memory_id") String memoryId,
            @JsonProperty("memory_type") String memoryType,
            @JsonProperty("memory_key") String memoryKey,
            @JsonProperty("memory_value") String memoryValue,
            BigDecimal confidence,
            String scope,
            @JsonProperty("confirmation_status") String confirmationStatus,
            @JsonProperty("expires_at") Instant expiresAt,
            @JsonProperty("is_deleted") Boolean isDeleted) {
        /** 保持旧版命令构造方式兼容；数据库授权查询会填充完整状态字段。 */
        public MemoryContext(
                String memoryId,
                String memoryType,
                String memoryKey,
                String memoryValue,
                BigDecimal confidence,
                String scope) {
            this(memoryId, memoryType, memoryKey, memoryValue, confidence, scope, null, null, null);
        }
    }

    /** 可选的 Java 授权只读 SQL 请求。 */
    public record SqlReadRequest(
            String statement,
            @JsonProperty("invocation_id") String invocationId,
            @JsonProperty("requires_confirmation") boolean requiresConfirmation) {}

    /** 本次尝试的执行限制和不可变模型事实。 */
    public record RuntimeOptions(
            @JsonProperty("prompt_set_version") String promptSetVersion,
            @JsonProperty("max_steps") int maxSteps,
            @JsonProperty("stream_answer") boolean streamAnswer,
            @JsonProperty("budget_snapshot") BudgetSnapshot budgetSnapshot,
            @JsonProperty("model_snapshot") @JsonInclude(JsonInclude.Include.NON_EMPTY)
                    ModelSnapshot modelSnapshot) {
        public RuntimeOptions(
                String promptSetVersion,
                int maxSteps,
                boolean streamAnswer,
                BudgetSnapshot budgetSnapshot) {
            this(promptSetVersion, maxSteps, streamAnswer, budgetSnapshot, null);
        }
    }

    /** AgentRun 接受时固化的不含密钥的模型路由事实。 */
    public record ModelSnapshot(
            String scene,
            @JsonProperty("model_type") String modelType,
            @JsonProperty("route_version") String routeVersion,
            @JsonProperty("provider_code") String providerCode,
            @JsonProperty("model_name") String modelName,
            @JsonProperty("fallback_provider_code") String fallbackProviderCode,
            @JsonProperty("fallback_model_name") String fallbackModelName,
            @JsonProperty("price_version") String priceVersion,
            @JsonProperty("input_price_per_million") BigDecimal inputPricePerMillion,
            @JsonProperty("output_price_per_million") BigDecimal outputPricePerMillion,
            @JsonProperty("budget_policy_version") String budgetPolicyVersion,
            @JsonProperty("model_timeout_ms") int modelTimeoutMs) {}

    /** 已持久化 checkpoint 的模型累计用量，不包含任何供应商凭据。 */
    public record ModelTotals(
            @JsonProperty("model_calls") int modelCalls,
            @JsonProperty("total_tokens") int totalTokens,
            @JsonProperty("cost_cny") BigDecimal costCny) {
        public ModelTotals {
            if (modelCalls < 0 || totalTokens < 0 || costCny == null || costCny.signum() < 0)
                throw new IllegalArgumentException("model totals are invalid");
        }
    }

    /** 当前 AgentRun 版本固化的预算限制。 */
    public record BudgetSnapshot(
            @JsonProperty("max_total_tokens") int maxTotalTokens,
            @JsonProperty("max_cost_cny") BigDecimal maxCostCny,
            @JsonProperty("max_step_retries") int maxStepRetries,
            @JsonProperty("max_replans") int maxReplans,
            @JsonProperty("max_answer_rewrites") int maxAnswerRewrites,
            @JsonProperty("max_total_steps") int maxTotalSteps,
            @JsonProperty("max_model_calls") int maxModelCalls,
            @JsonProperty("queue_timeout_seconds") int queueTimeoutSeconds,
            @JsonProperty("execution_timeout_seconds") int executionTimeoutSeconds,
            @JsonProperty("node_timeout_seconds") int nodeTimeoutSeconds,
            @JsonProperty("waiting_user_timeout_seconds") int waitingUserTimeoutSeconds,
            int revision,
            @JsonProperty("config_version") String configVersion) {}

    /** 用于计算派发请求哈希的规范字段。 */
    public record RequestHashInput(
            @JsonProperty("schema_version") String schemaVersion,
            @JsonProperty("run_id") String runId,
            @JsonProperty("dispatch_id") String dispatchId,
            int attempt,
            @JsonProperty("deadline_at") Instant deadlineAt,
            V1Message message,
            @JsonProperty("authorized_context") AuthorizedContext authorizedContext,
            @JsonProperty("runtime_options") RuntimeOptions runtimeOptions) {}

    /** 用于幂等恢复本次尝试的历史完成事实。 */
    public record RecoveryContext(
            @JsonProperty("previous_dispatch_id") String previousDispatchId,
            @JsonProperty("previous_attempt") int previousAttempt,
            @JsonProperty("checkpoint_version") int checkpointVersion,
            @JsonProperty("checkpoint_digest") String checkpointDigest,
            @JsonProperty("budget_revision") int budgetRevision,
            @JsonProperty("completed_invocation_ids") List<String> completedInvocationIds,
            @JsonProperty("completed_tool_results") List<V1ToolResult> completedToolResults,
            @JsonProperty("task_plan") JsonNode taskPlan,
            @JsonProperty("confirmed_approval_request_ids")
                    List<String> confirmedApprovalRequestIds,
            @JsonProperty("rejected_approval_request_ids") List<String> rejectedApprovalRequestIds,
            @JsonProperty("confirmed_tool_proposals") List<JsonNode> confirmedToolProposals,
            @JsonProperty("model_totals") @JsonInclude(JsonInclude.Include.NON_EMPTY)
                    ModelTotals modelTotals) {
        public RecoveryContext {
            completedInvocationIds =
                    completedInvocationIds == null
                            ? List.of()
                            : List.copyOf(completedInvocationIds);
            completedToolResults =
                    completedToolResults == null ? List.of() : List.copyOf(completedToolResults);
            confirmedApprovalRequestIds =
                    confirmedApprovalRequestIds == null
                            ? List.of()
                            : List.copyOf(confirmedApprovalRequestIds);
            rejectedApprovalRequestIds =
                    rejectedApprovalRequestIds == null
                            ? List.of()
                            : List.copyOf(rejectedApprovalRequestIds);
            confirmedToolProposals =
                    confirmedToolProposals == null
                            ? List.of()
                            : List.copyOf(confirmedToolProposals);
        }

        /** 兼容没有多任务恢复计划的旧命令。 */
        public RecoveryContext(
                String previousDispatchId,
                int previousAttempt,
                int checkpointVersion,
                String checkpointDigest,
                int budgetRevision,
                List<String> completedInvocationIds,
                List<V1ToolResult> completedToolResults) {
            this(
                    previousDispatchId,
                    previousAttempt,
                    checkpointVersion,
                    checkpointDigest,
                    budgetRevision,
                    completedInvocationIds,
                    completedToolResults,
                    null,
                    List.of(),
                    List.of(),
                    List.of(),
                    null);
        }

        /** 兼容没有模型累计摘要的旧恢复命令。 */
        public RecoveryContext(
                String previousDispatchId,
                int previousAttempt,
                int checkpointVersion,
                String checkpointDigest,
                int budgetRevision,
                List<String> completedInvocationIds,
                List<V1ToolResult> completedToolResults,
                JsonNode taskPlan,
                List<String> confirmedApprovalRequestIds,
                List<String> rejectedApprovalRequestIds,
                List<JsonNode> confirmedToolProposals) {
            this(
                    previousDispatchId,
                    previousAttempt,
                    checkpointVersion,
                    checkpointDigest,
                    budgetRevision,
                    completedInvocationIds,
                    completedToolResults,
                    taskPlan,
                    confirmedApprovalRequestIds,
                    rejectedApprovalRequestIds,
                    confirmedToolProposals,
                    null);
        }
    }
}
