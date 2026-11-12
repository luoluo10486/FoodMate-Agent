package com.foodmate.application.runtime.port.out;

import java.time.Instant;

/** Tool/SQL invocation 的幂等、租约和取消 fencing 持久化边界。 */
public interface ToolInvocationControlPort {
    /** 在执行 Adapter 前创建或领取唯一 invocation。 */
    Claim claim(Invocation invocation);

    /** 以唯一 owner token 持久化终态结果；失去 fence 时不得覆盖旧事实。 */
    Completion complete(Completion completion);

    enum Kind {
        TOOL,
        SQL
    }

    enum Decision {
        CLAIMED,
        REPLAY,
        CONFLICT,
        BUSY,
        CANCELLED,
        UNAVAILABLE
    }

    record Invocation(
            Kind kind,
            long runId,
            long sessionId,
            long datasourceId,
            String invocationId,
            String idempotencyKey,
            String requestHash,
            String toolName,
            String toolVersion,
            String dispatchId,
            int attempt,
            Instant deadlineAt,
            String inputJson,
            String statement,
            boolean retryable,
            boolean idempotent) {
        public Invocation {
            if (kind == null) throw new IllegalArgumentException("invocation kind is required");
            if (runId < 1) throw new IllegalArgumentException("run id must be positive");
            if (invocationId == null || invocationId.isBlank())
                throw new IllegalArgumentException("invocation id is required");
            if (requestHash == null || requestHash.isBlank())
                throw new IllegalArgumentException("request hash is required");
        }

        public String effectiveIdempotencyKey() {
            return idempotencyKey == null || idempotencyKey.isBlank()
                    ? invocationId
                    : idempotencyKey;
        }
    }

    record Fence(
            long admissionEpoch, long cancellationEpoch, String dispatchId, String fencingToken) {}

    record Claim(
            Decision decision,
            long recordId,
            String ownerToken,
            Fence fence,
            String resultJson,
            String resultStatus,
            String errorCode,
            String message) {
        public static Claim claimed(long recordId, String ownerToken, Fence fence) {
            return new Claim(Decision.CLAIMED, recordId, ownerToken, fence, null, null, null, null);
        }

        public static Claim replay(
                long recordId, Fence fence, String resultJson, String resultStatus) {
            return new Claim(
                    Decision.REPLAY, recordId, null, fence, resultJson, resultStatus, null, null);
        }

        public static Claim rejected(Decision decision, String errorCode, String message) {
            return new Claim(decision, 0, null, null, null, null, errorCode, message);
        }

        public boolean claimed() {
            return decision == Decision.CLAIMED;
        }
    }

    record Completion(
            Kind kind,
            long recordId,
            long runId,
            String ownerToken,
            Fence fence,
            String status,
            String errorCode,
            String resultJson,
            String resultHash,
            Integer rowCount,
            String traceId) {}
}
