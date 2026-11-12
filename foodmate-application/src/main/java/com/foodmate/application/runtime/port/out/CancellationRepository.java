package com.foodmate.application.runtime.port.out;

import java.time.Instant;
import java.util.List;

public interface CancellationRepository {
    ActiveDispatch findActiveDispatch(long runId);

    void insertRequested(NewCancellation cancellation);

    int incrementCancellationEpoch(long runId);

    List<PendingCancellation> findRequested(int limit);

    /** Finds cancellation requests that exceeded the drain window while the Run is still active. */
    List<PendingCancellation> findDrainExpired(int timeoutSeconds, int limit);

    int markDispatched(long cancellationId, String transport, String messageId);

    /** Marks a still-pending cancellation as failed exactly once after drain timeout. */
    int markFailed(long cancellationId);

    record ActiveDispatch(String dispatchId, int attempt, String runStatus) {}

    record NewCancellation(
            long id,
            long runId,
            String cancelId,
            String dispatchId,
            String requestHash,
            String reason,
            Instant requestedAt) {}

    record PendingCancellation(
            long id,
            String runId,
            String cancelId,
            String dispatchId,
            int attempt,
            String requestHash,
            String reason,
            Instant requestedAt) {
        public long agentRunId() {
            return Long.parseLong(runId);
        }
    }
}
