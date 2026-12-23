package com.foodmate.application.food.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;

/** Agent 和自然语言写操作的 Proposal -> Confirm -> Execute 用例。 */
public interface ApprovalService {
    ProposalView propose(long userId, ProposalCommand command);

    /** 预览工具提案的营养数据，并生成审批参数使用的版本摘要。 */
    FoodLogPreview previewFoodLog(JsonNode parameters);

    record FoodLogPreview(String key, List<FoodLogService.NutritionPreview> items) {}

    /** 查询当前用户拥有的审批请求权威状态。 */
    ProposalView get(long userId, long approvalRequestId);

    String parametersDigest(
            String operation, String resourceType, Long resourceId, JsonNode parameters);

    ProposalView confirm(long userId, long approvalRequestId, JsonNode parameters);

    ProposalView reject(long userId, long approvalRequestId, JsonNode parameters);

    ExecuteView execute(long userId, long approvalRequestId, JsonNode parameters);

    ExecuteView executeForAgent(
            long userId,
            long agentRunId,
            long approvalRequestId,
            String idempotencyKey,
            JsonNode parameters);

    record ProposalCommand(
            Long sessionId,
            Long agentRunId,
            String operation,
            String resourceType,
            Long resourceId,
            JsonNode parameters,
            String idempotencyKey,
            long expiresInSeconds) {}

    record ProposalView(
            long approvalRequestId,
            String operation,
            String resourceType,
            Long resourceId,
            String parametersDigest,
            String status,
            Instant expiresAt,
            Instant confirmedAt,
            Instant executedAt) {}

    record ExecuteView(
            long approvalRequestId,
            String operation,
            String status,
            Long resourceId,
            Long secondaryResourceId) {
        public ExecuteView(
                long approvalRequestId, String operation, String status, Long resourceId) {
            this(approvalRequestId, operation, status, resourceId, null);
        }
    }
}
