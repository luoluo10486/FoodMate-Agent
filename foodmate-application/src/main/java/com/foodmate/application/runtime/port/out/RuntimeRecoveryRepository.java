package com.foodmate.application.runtime.port.out;

import java.time.Instant;
import java.util.List;

/** Java Runtime 从 checkpoint 恢复 AgentRun 的对账端口。 */
public interface RuntimeRecoveryRepository {
    RecoveryRun lockRun(long runId, long userId);

    /** Reads the last checkpoint fact acknowledged by the Java event inbox. */
    CheckpointFact latestCheckpoint(long runId, String dispatchId);

    List<String> completedInvocationIds(long runId);

    /** 读取已幂等完成的工具结果，供 Runtime 重启后的任务重建使用。 */
    List<String> completedToolResults(long runId);

    /**
     * Reads only the original confirmation proposals whose approval facts are already confirmed.
     */
    List<String> confirmedProposalPayloads(long runId, List<String> approvalRequestIds);

    /** 查找 Runtime 重启前停止产出事件的 active 工具等待派发。 */
    List<RecoveryCandidate> findStaleToolWaitRuns(int staleSeconds, int limit);

    void expireDispatch(long dispatchRowId);

    void expireOutbox(long dispatchRowId);

    void insertDispatch(
            long rowId,
            long runId,
            String dispatchId,
            int attempt,
            long epoch,
            String fencingToken,
            Instant deadline);

    void insertOutbox(
            long outboxId,
            long dispatchRowId,
            long runId,
            String dispatchId,
            int attempt,
            Instant deadline,
            long epoch,
            String payload,
            String requestHash);

    void markOutboxQueued(long runId, String dispatchId, int priority);

    void markRunQueued(long runId, long dispatchRowId);

    record RecoveryRun(
            String status,
            long sessionId,
            long dispatchRowId,
            String previousDispatchId,
            int previousAttempt,
            long previousEpoch,
            Instant deadline,
            int budgetRevision,
            String payload,
            boolean retryableFailure,
            int maxStepRetries) {
        /** 保持既有恢复测试和调用方的构造兼容；普通 checkpoint 恢复不依赖失败标记。 */
        public RecoveryRun(
                String status,
                long sessionId,
                long dispatchRowId,
                String previousDispatchId,
                int previousAttempt,
                long previousEpoch,
                Instant deadline,
                int budgetRevision,
                String payload) {
            this(
                    status,
                    sessionId,
                    dispatchRowId,
                    previousDispatchId,
                    previousAttempt,
                    previousEpoch,
                    deadline,
                    budgetRevision,
                    payload,
                    false,
                    Integer.MAX_VALUE);
        }

        /** 兼容旧的失败重试构造；生产读取的值来自预算快照。 */
        public RecoveryRun(
                String status,
                long sessionId,
                long dispatchRowId,
                String previousDispatchId,
                int previousAttempt,
                long previousEpoch,
                Instant deadline,
                int budgetRevision,
                String payload,
                boolean retryableFailure) {
            this(
                    status,
                    sessionId,
                    dispatchRowId,
                    previousDispatchId,
                    previousAttempt,
                    previousEpoch,
                    deadline,
                    budgetRevision,
                    payload,
                    retryableFailure,
                    Integer.MAX_VALUE);
        }
    }

    record CheckpointFact(
            int version,
            String digest,
            int budgetRevision,
            String currentNode,
            String completedInvocationIdsJson,
            String taskPlanJson,
            String currentTaskId,
            String completedTaskIdsJson,
            String failedTaskIdsJson,
            String skippedTaskIdsJson,
            String pendingTaskIdsJson,
            String taskResultsDigest,
            String modelTotalsJson) {
        /** 兼容没有多任务摘要的旧 checkpoint。 */
        public CheckpointFact(
                int version,
                String digest,
                int budgetRevision,
                String currentNode,
                String completedInvocationIdsJson) {
            this(
                    version,
                    digest,
                    budgetRevision,
                    currentNode,
                    completedInvocationIdsJson,
                    null,
                    null,
                    "[]",
                    "[]",
                    "[]",
                    "[]",
                    null,
                    null);
        }

        /** 兼容没有模型累计摘要的旧 checkpoint。 */
        public CheckpointFact(
                int version,
                String digest,
                int budgetRevision,
                String currentNode,
                String completedInvocationIdsJson,
                String taskPlanJson,
                String currentTaskId,
                String completedTaskIdsJson,
                String failedTaskIdsJson,
                String skippedTaskIdsJson,
                String pendingTaskIdsJson,
                String taskResultsDigest) {
            this(
                    version,
                    digest,
                    budgetRevision,
                    currentNode,
                    completedInvocationIdsJson,
                    taskPlanJson,
                    currentTaskId,
                    completedTaskIdsJson,
                    failedTaskIdsJson,
                    skippedTaskIdsJson,
                    pendingTaskIdsJson,
                    taskResultsDigest,
                    null);
        }
    }

    record RecoveryRequest(
            long userId,
            long runId,
            int checkpointVersion,
            String checkpointDigest,
            List<String> completedInvocationIds) {
        public RecoveryRequest {
            completedInvocationIds =
                    completedInvocationIds == null
                            ? List.of()
                            : List.copyOf(completedInvocationIds);
        }
    }

    record RecoveryCandidate(long runId, long userId) {}
}
