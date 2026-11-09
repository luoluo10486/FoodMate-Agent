package com.foodmate.application.runtime.service;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.util.List;

/** 对已确认的 checkpoint 进行对账并创建新的 Runtime 尝试。 */
public interface RuntimeRecoveryService {
    RecoveryResult recover(RecoveryCommand command);

    RecoveryResult recoverFromPersistedCheckpoint(long userId, long runId);

    /** 在审批状态全部落库后恢复同一个 Run，并把确认裁决传给 Java Runtime。 */
    default RecoveryResult recoverFromPersistedCheckpoint(
            long userId,
            long runId,
            List<String> confirmedApprovalRequestIds,
            List<String> rejectedApprovalRequestIds) {
        return recoverFromPersistedCheckpoint(userId, runId);
    }

    /** 仅允许 Runtime 明确标记为可重试的失败 Run 创建新的 dispatch attempt。 */
    RecoveryResult retryFailedRun(long userId, long runId);

    record RecoveryCommand(
            long userId,
            long runId,
            int checkpointVersion,
            String checkpointDigest,
            List<String> completedInvocationIds) {
        public RecoveryCommand {
            completedInvocationIds =
                    completedInvocationIds == null
                            ? List.of()
                            : List.copyOf(completedInvocationIds);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record RecoveryResult(String runId, String dispatchId, int attempt, String status) {}
}
