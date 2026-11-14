package com.foodmate.shared.runtime;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** V1 Java Tool Gateway 返回给 Java Runtime 的工具结果消息。 */
public record V1ToolResult(
        @JsonProperty("schema_version") String schemaVersion,
        @JsonProperty("proposal_id") String proposalId,
        @JsonProperty("request_hash") String requestHash,
        @JsonProperty("run_id") String runId,
        @JsonProperty("invocation_id") String invocationId,
        String status,
        @JsonProperty("error_code") String errorCode,
        List<JsonNode> rows,
        @JsonProperty("sql_audit_id") String sqlAuditId,
        @JsonProperty("tool_name") String toolName,
        @JsonProperty("confirmation_ref") String confirmationRef,
        @JsonProperty("task_id") String taskId,
        @JsonProperty("skippable") boolean skippable) {
    public V1ToolResult {
        rows = rows == null ? List.of() : List.copyOf(rows);
    }

    /** 保持旧版完整构造方式兼容；新结果可回传对应的多意图任务。 */
    public V1ToolResult(
            String schemaVersion,
            String proposalId,
            String requestHash,
            String runId,
            String invocationId,
            String status,
            String errorCode,
            List<JsonNode> rows,
            String sqlAuditId,
            String toolName,
            String confirmationRef) {
        this(
                schemaVersion,
                proposalId,
                requestHash,
                runId,
                invocationId,
                status,
                errorCode,
                rows,
                sqlAuditId,
                toolName,
                confirmationRef,
                null,
                false);
    }

    public V1ToolResult(
            String schemaVersion,
            String proposalId,
            String requestHash,
            String runId,
            String invocationId,
            String status,
            String errorCode,
            List<JsonNode> rows) {
        this(
                schemaVersion,
                proposalId,
                requestHash,
                runId,
                invocationId,
                status,
                errorCode,
                rows,
                null,
                null,
                null,
                null,
                false);
    }

    public V1ToolResult(
            String schemaVersion,
            String proposalId,
            String requestHash,
            String runId,
            String invocationId,
            String status,
            String errorCode,
            List<JsonNode> rows,
            String sqlAuditId) {
        this(
                schemaVersion,
                proposalId,
                requestHash,
                runId,
                invocationId,
                status,
                errorCode,
                rows,
                sqlAuditId,
                null,
                null,
                null,
                false);
    }

    public V1ToolResult(
            String schemaVersion,
            String proposalId,
            String requestHash,
            String runId,
            String invocationId,
            String status,
            String errorCode,
            List<JsonNode> rows,
            String sqlAuditId,
            String toolName) {
        this(
                schemaVersion,
                proposalId,
                requestHash,
                runId,
                invocationId,
                status,
                errorCode,
                rows,
                sqlAuditId,
                toolName,
                null,
                null,
                false);
    }

    public V1ToolResult(
            String schemaVersion,
            String proposalId,
            String requestHash,
            String runId,
            String invocationId,
            String status,
            String errorCode,
            List<JsonNode> rows,
            String sqlAuditId,
            String toolName,
            String confirmationRef,
            String taskId) {
        this(
                schemaVersion,
                proposalId,
                requestHash,
                runId,
                invocationId,
                status,
                errorCode,
                rows,
                sqlAuditId,
                toolName,
                confirmationRef,
                taskId,
                false);
    }
}
