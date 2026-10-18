package com.foodmate.application.food.port.out;

import java.time.Instant;
import java.util.List;

/** 写操作确认事实持久化端口。 */
public interface ApprovalRequestRepository {
    ApprovalSnapshot findOwned(long userId, long approvalRequestId);

    ApprovalSnapshot findByIdempotency(long userId, String idempotencyKey);

    /** 查询同一个 AgentRun 的全部审批事实，用于判断批量确认是否已经收敛。 */
    List<ApprovalSnapshot> findByAgentRun(long userId, long agentRunId);

    int insert(ApprovalWrite approval);

    int markConfirmed(long userId, long approvalRequestId, Instant now);

    int markExpired(long userId, long approvalRequestId, Instant now);

    int markRejected(long userId, long approvalRequestId, Instant now);

    int markFailed(long userId, long approvalRequestId, Instant now);

    int markSupersededForResource(
            long userId,
            String resourceType,
            long resourceId,
            String operation,
            long exceptApprovalRequestId,
            Instant now);

    List<ApprovalSnapshot> findSupersedableForResource(
            long userId,
            String resourceType,
            long resourceId,
            String operation,
            long exceptApprovalRequestId,
            Instant now);

    int markExecuted(long userId, long approvalRequestId, Instant now);

    int updateExecutedResource(long userId, long approvalRequestId, long resourceId, Instant now);

    record ApprovalWrite(
            long approvalRequestId,
            long userId,
            Long sessionId,
            Long agentRunId,
            String resourceType,
            Long resourceId,
            String operation,
            String parametersDigest,
            String requestId,
            String traceId,
            String idempotencyKey,
            Instant expiresAt) {}

    record ApprovalSnapshot(
            long approvalRequestId,
            long userId,
            Long sessionId,
            Long agentRunId,
            String resourceType,
            Long resourceId,
            String operation,
            String parametersDigest,
            String status,
            String requestId,
            String traceId,
            String idempotencyKey,
            Instant expiresAt,
            Instant confirmedAt,
            Instant executedAt) {}
}
