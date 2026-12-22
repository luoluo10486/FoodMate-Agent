package com.foodmate.application.runtime.port.out;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** AgentRun 命令、上下文和 Outbox 的持久化端口。 */
public interface AgentRunCommandRepository {
    Long waitingRun(long sessionId);

    /** 只读取父任务最后一次追问的饮食草稿，避免从无关历史消息猜测份量归属。 */
    String pendingFoodDraft(long runId);

    /** 构建指定时间段的热量汇总模板，仍由工具网关校验并注入用户范围。 */
    String dailyCaloriesStatement(Instant start, Instant end);

    void insertRun(long runId, long sessionId, String traceId, long userId, Long parentRunId);

    void bindMessage(long runId, long messageId);

    List<RecentMessageRow> recentMessages(long sessionId);

    SummarySnapshot summary(long sessionId);

    List<MemoryContextRow> memories(long userId, String intent);

    void insertDispatch(long id, long runId, String dispatchId, String fence, Instant deadline);

    void insertOutbox(
            long id,
            long dispatchRowId,
            long runId,
            String dispatchId,
            Instant deadline,
            String payload,
            String hash);

    void queueOutbox(long runId, String dispatchId, int priority);

    void activateDispatch(long runId, long dispatchRowId);

    int supersede(long parentRunId, long continuationRunId);

    void supersedeDispatch(long runId);

    void expireOutbox(long runId);

    long lockNextSseSequence(long runId);

    void insertSse(long id, long runId, String eventId, long seq, String sourceKey, String payload);

    void updateSseSequence(long runId, long seq);

    void insertBudget(
            long id,
            long runId,
            int tokens,
            BigDecimal cost,
            int retries,
            int replans,
            int rewrites,
            int steps,
            int calls,
            int queueTimeout,
            int executionTimeout,
            int nodeTimeout,
            int waitingTimeout,
            String version);

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record RecentMessageRow(String messageId, String role, String content, Integer sequenceNo) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record SummarySnapshot(
            String summaryId,
            String summaryText,
            String keyConstraints,
            Integer coveredFromSequence,
            Integer coveredToSequence,
            Integer sourceMessageCount,
            String promptVersion,
            String contentDigest,
            Integer version) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record MemoryContextRow(
            String memoryId,
            String memoryType,
            String memoryKey,
            String memoryValue,
            java.math.BigDecimal confidence,
            String scope,
            String confirmationStatus,
            java.time.Instant expiresAt,
            Boolean isDeleted) {
        /** 保持本地测试适配器和旧调用方的构造兼容。 */
        public MemoryContextRow(
                String memoryId,
                String memoryType,
                String memoryKey,
                String memoryValue,
                java.math.BigDecimal confidence,
                String scope) {
            this(memoryId, memoryType, memoryKey, memoryValue, confidence, scope, null, null, null);
        }
    }
}
