package com.foodmate.application.runtime.port.out;

import java.time.Instant;
import java.util.List;

public interface CancellationRepository {
    ActiveDispatch findActiveDispatch(long runId);

    void insertRequested(NewCancellation cancellation);

    int incrementCancellationEpoch(long runId);

    List<PendingCancellation> findRequested(int limit);

    /**
     * Finds cancellation requests whose persisted deadline elapsed while the Run is still active.
     */
    List<PendingCancellation> findDrainExpired(int limit);

    int markDispatched(long cancellationId, String transport, String messageId);

    /** Marks a still-pending cancellation as failed exactly once after its persisted deadline. */
    int markFailed(long cancellationId);

    record ActiveDispatch(String dispatchId, int attempt, String runStatus) {}

    record NewCancellation(
            long id,
            long runId,
            String cancelId,
            String dispatchId,
            String requestHash,
            String reason,
            Instant requestedAt,
            Instant deadlineAt) {}

    record PendingCancellation(
            long id,
            String runId,
            String cancelId,
            String dispatchId,
            int attempt,
            String requestHash,
            String reason,
            Instant requestedAt,
            Instant deadlineAt) {
        public long agentRunId() {
            return Long.parseLong(runId);
        }
    }
}
