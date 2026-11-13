package com.foodmate.application.runtime.admission;

import com.foodmate.application.common.service.AgentOperationMetrics;
import com.foodmate.application.runtime.port.out.AdmissionReconciliationRepository;
import com.foodmate.application.runtime.port.out.CancellationRepository;
import com.foodmate.shared.id.IdGenerator;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 收敛排队和执行超时。
 *
 * <p>Redis lease 不是最终事实，因此超时扫描必须以 PostgreSQL 的 deadline 和 Outbox 状态为准；扫描完成后再释放 Redis lease，防止 Java
 * 进程重启后 Run 永久占位。
 */
@Component
public class RuntimeAdmissionReconciler {
    private final AdmissionReconciliationRepository store;
    private final AgentAdmissionService admission;
    private final IdGenerator ids;
    private final int queueTimeoutSeconds;
    private final int cancelDrainTimeoutSeconds;
    private final CancellationRepository cancellations;
    private final AgentOperationMetrics metrics;

    public RuntimeAdmissionReconciler(
            AdmissionReconciliationRepository store,
            AgentAdmissionService admission,
            IdGenerator ids,
            @Value("${FOODMATE_AGENT_QUEUE_TIMEOUT_SECONDS:30}") int queueTimeoutSeconds) {
        this(store, admission, ids, queueTimeoutSeconds, 10, null, null);
    }

    public RuntimeAdmissionReconciler(
            AdmissionReconciliationRepository store,
            AgentAdmissionService admission,
            IdGenerator ids,
            int queueTimeoutSeconds,
            ObjectProvider<AgentOperationMetrics> metricsProvider) {
        this(
                store,
                admission,
                ids,
                queueTimeoutSeconds,
                10,
                null,
                metricsProvider.getIfAvailable());
    }

    @Autowired
    public RuntimeAdmissionReconciler(
            AdmissionReconciliationRepository store,
            AgentAdmissionService admission,
            IdGenerator ids,
            @Value("${FOODMATE_AGENT_QUEUE_TIMEOUT_SECONDS:30}") int queueTimeoutSeconds,
            ObjectProvider<AgentOperationMetrics> metricsProvider,
            ObjectProvider<CancellationRepository> cancellationProvider,
            @Value("${FOODMATE_AGENT_CANCEL_DRAIN_TIMEOUT_SECONDS:10}")
                    int cancelDrainTimeoutSeconds) {
        this(
                store,
                admission,
                ids,
                queueTimeoutSeconds,
                cancelDrainTimeoutSeconds,
                cancellationProvider.getIfAvailable(),
                metricsProvider.getIfAvailable());
    }

    private RuntimeAdmissionReconciler(
            AdmissionReconciliationRepository store,
            AgentAdmissionService admission,
            IdGenerator ids,
            int queueTimeoutSeconds,
            int cancelDrainTimeoutSeconds,
            CancellationRepository cancellations,
            AgentOperationMetrics metrics) {
        this.store = store;
        this.admission = admission;
        this.ids = ids;
        this.queueTimeoutSeconds = Math.max(1, queueTimeoutSeconds);
        this.cancelDrainTimeoutSeconds = Math.max(1, cancelDrainTimeoutSeconds);
        this.cancellations = cancellations;
        this.metrics = metrics;
    }

    RuntimeAdmissionReconciler(
            AdmissionReconciliationRepository store,
            AgentAdmissionService admission,
            IdGenerator ids,
            int queueTimeoutSeconds,
            int cancelDrainTimeoutSeconds,
            CancellationRepository cancellations) {
        this(
                store,
                admission,
                ids,
                queueTimeoutSeconds,
                cancelDrainTimeoutSeconds,
                cancellations,
                null);
    }

    @Scheduled(fixedDelayString = "${foodmate.runtime.admission.reconcile-ms:1000}")
    @Transactional
    public void reconcile() {
        List<String> activeRunIds = store.findActiveAdmissionRunIds();
        try {
            admission.renewActiveLeases(activeRunIds == null ? Set.of() : Set.copyOf(activeRunIds));
        } catch (com.foodmate.shared.runtime.RuntimeException failure) {
            if (!"RUNTIME_COORDINATION_UNAVAILABLE".equals(failure.code())) throw failure;
        }
        promoteQueuedRuns();
        reconcilePromotedQueueRows();
        recordAdmissionSnapshot();
        List<AdmissionReconciliationRepository.RunRef> queued =
                store.findQueueExpired(queueTimeoutSeconds, 20);
        queued.forEach(run -> fail(run, "RUNTIME_QUEUE_TIMEOUT", "Agent 排队超时"));

        List<AdmissionReconciliationRepository.RunRef> expired = store.findExecutionExpired(20);
        expired.forEach(run -> fail(run, "RUNTIME_DEADLINE_EXCEEDED", "Agent 执行超时"));

        List<AdmissionReconciliationRepository.RunRef> waitingUserExpired =
                store.findWaitingUserExpired(20);
        waitingUserExpired.forEach(run -> fail(run, "RUNTIME_WAITING_USER_TIMEOUT", "等待用户响应超时"));
        reconcileCancellationDrain();
    }

    /** 取消请求超过 drain 窗口仍未收到 Runtime 终态时，收敛 Run 并释放其准入租约。 */
    private void reconcileCancellationDrain() {
        if (cancellations == null) return;
        List<CancellationRepository.PendingCancellation> expired =
                cancellations.findDrainExpired(cancelDrainTimeoutSeconds, 20);
        for (CancellationRepository.PendingCancellation cancellation : expired) {
            boolean failed =
                    fail(
                            new AdmissionReconciliationRepository.RunRef(
                                    cancellation.agentRunId(), cancellation.runId()),
                            "RUNTIME_CANCEL_DRAIN_TIMEOUT",
                            "取消等待 Runtime 收敛超时");
            if (failed) cancellations.markFailed(cancellation.id());
        }
    }

    /** 将 Redis admission 的当前深度写入固定标签指标，便于识别容量和积压趋势。 */
    private void recordAdmissionSnapshot() {
        if (metrics == null) return;
        try {
            AgentAdmissionService.AdmissionSnapshot snapshot = admission.snapshot();
            if (snapshot == null) return;
            metrics.queueDepth("local", "admission", "leased", snapshot.active());
            metrics.queueDepth("local", "admission", "pending", snapshot.queued());
        } catch (com.foodmate.shared.runtime.RuntimeException failure) {
            if (!"RUNTIME_COORDINATION_UNAVAILABLE".equals(failure.code())) throw failure;
        }
    }

    /** JVM 崩溃后不会发送 Redis release 事件；每轮对账回收过期租约，避免排队 Run 依赖无关的后续 release。 */
    private void promoteQueuedRuns() {
        try {
            List<String> promoted = admission.promoteQueued();
            if (!promoted.isEmpty()) store.promoteOutboxes(promoted);
        } catch (com.foodmate.shared.runtime.RuntimeException failure) {
            if (!"RUNTIME_COORDINATION_UNAVAILABLE".equals(failure.code())) throw failure;
        }
    }

    /** Redis promotion 与 PostgreSQL outbox promotion 分开执行；两者之间进程停止时，下一轮依据 Redis permit 事实修复数据库。 */
    private void reconcilePromotedQueueRows() {
        try {
            List<String> promoted =
                    store.findQueued(20).stream()
                            .filter(run -> admission.isActive(run.runId()))
                            .map(AdmissionReconciliationRepository.RunRef::runId)
                            .toList();
            if (!promoted.isEmpty()) store.promoteOutboxes(promoted);
        } catch (com.foodmate.shared.runtime.RuntimeException failure) {
            if (!"RUNTIME_COORDINATION_UNAVAILABLE".equals(failure.code())) throw failure;
        }
    }

    protected boolean fail(
            AdmissionReconciliationRepository.RunRef run, String code, String message) {
        String result = "{\"error_code\":\"" + code + "\",\"message\":\"" + message + "\"}";
        int updated = store.failRun(run.agentRunId(), code, result);
        if (updated == 0) {
            for (String promotedRunId : releaseBestEffort(run.runId())) {
                store.promoteOutboxes(List.of(promotedRunId));
            }
            return false;
        }
        store.expireDispatches(run.agentRunId());
        store.failOutboxes(run.agentRunId(), code);
        // 直接由 Java 超时裁决时也必须产生可恢复的 SSE 终态事件。
        Long next = store.nextSseSequence(run.agentRunId());
        store.insertFailedEvent(
                ids.nextId(),
                run.agentRunId(),
                "sse_" + ids.nextId(),
                next,
                run.agentRunId() + ":timeout:" + code,
                "{\"error_code\":\"" + code + "\",\"message\":\"" + message + "\"}");
        store.updateSseSequence(run.agentRunId(), next);
        for (String promotedRunId : releaseBestEffort(run.runId())) {
            store.promoteOutboxes(List.of(promotedRunId));
        }
        return true;
    }

    private List<String> releaseBestEffort(String runId) {
        try {
            return admission.releaseAndPromote(runId);
        } catch (com.foodmate.shared.runtime.RuntimeException failure) {
            if ("RUNTIME_COORDINATION_UNAVAILABLE".equals(failure.code())) return List.of();
            throw failure;
        }
    }
}
