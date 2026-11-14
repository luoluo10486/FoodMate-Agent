package com.foodmate.shared.runtime;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

/** V1 Java Runtime 发送给 Java Tool Gateway 的工具提案消息。 */
public record V1ToolProposal(
        @JsonProperty("schema_version") String schemaVersion,
        @JsonProperty("proposal_id") String proposalId,
        @JsonProperty("request_hash") String requestHash,
        @JsonProperty("run_id") String runId,
        @JsonProperty("proposal_type") String proposalType,
        @JsonProperty("requires_confirmation") boolean requiresConfirmation,
        @JsonProperty("tool_name") String toolName,
        @JsonProperty("confirmation_ref") String confirmationRef,
        JsonNode input,
        Payload payload,
        @JsonProperty("dispatch_id") String dispatchId,
        int attempt,
        @JsonProperty("task_id") String taskId) {
    /** 保持旧版完整构造方式兼容；升级消息可通过 taskId 绑定多意图子任务。 */
    public V1ToolProposal(
            String schemaVersion,
            String proposalId,
            String requestHash,
            String runId,
            String proposalType,
            boolean requiresConfirmation,
            String toolName,
            String confirmationRef,
            JsonNode input,
            Payload payload,
            String dispatchId,
            int attempt) {
        this(
                schemaVersion,
                proposalId,
                requestHash,
                runId,
                proposalType,
                requiresConfirmation,
                toolName,
                confirmationRef,
                input,
                payload,
                dispatchId,
                attempt,
                null);
    }

    /** 保持旧版 Proposal 构造方式兼容；旧消息不具备可跳过所需的派发上下文。 */
    public V1ToolProposal(
            String schemaVersion,
            String proposalId,
            String requestHash,
            String runId,
            String proposalType,
            boolean requiresConfirmation,
            String toolName,
            String confirmationRef,
            JsonNode input,
            Payload payload) {
        this(
                schemaVersion,
                proposalId,
                requestHash,
                runId,
                proposalType,
                requiresConfirmation,
                toolName,
                confirmationRef,
                input,
                payload,
                null,
                0,
                null);
    }

    /** 工具提案的安全结构化载荷，不携带任何凭据。 */
    public record Payload(
            String statement,
            @JsonProperty("invocation_id") String invocationId,
            @JsonProperty("idempotency_key") String idempotencyKey) {}
}
