package com.foodmate.application.runtime.recovery;

import com.foodmate.application.common.service.AgentOperationMetrics;
import com.foodmate.application.runtime.port.out.RuntimeRecoveryRepository;
import com.foodmate.application.runtime.port.out.RuntimeRecoveryRepository.RecoveryCandidate;
import com.foodmate.application.runtime.service.RuntimeRecoveryService;
import io.micrometer.core.instrument.Timer;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runtime 启动通知到达后开始恢复。是否过期由 PostgreSQL 事实决定，通知本身不得授权盲目重放。 */
@Component
public class RuntimeCheckpointRecoveryReconciler {
    private static final Logger log =
            LoggerFactory.getLogger(RuntimeCheckpointRecoveryReconciler.class);

    private final RuntimeRecoveryRepository store;
    private final RuntimeRecoveryService recovery;
    private final boolean enabled;
    private final int staleSeconds;
    private final int limit;
    private final AgentOperationMetrics metrics;

    public RuntimeCheckpointRecoveryReconciler(
            ObjectProvider<RuntimeRecoveryRepository> storeProvider,
            RuntimeRecoveryService recovery,
            @Value("${FOODMATE_AGENT_AUTO_RECOVERY_ENABLED:false}") boolean enabled,
            @Value("${FOODMATE_AGENT_RECOVERY_STALE_SECONDS:30}") int staleSeconds,
            @Value("${FOODMATE_AGENT_RECOVERY_RECONCILE_LIMIT:20}") int limit) {
        this(storeProvider, recovery, enabled, staleSeconds, limit, (AgentOperationMetrics) null);
    }

    @Autowired
    public RuntimeCheckpointRecoveryReconciler(
            ObjectProvider<RuntimeRecoveryRepository> storeProvider,
            RuntimeRecoveryService recovery,
            @Value("${FOODMATE_AGENT_AUTO_RECOVERY_ENABLED:false}") boolean enabled,
            @Value("${FOODMATE_AGENT_RECOVERY_STALE_SECONDS:30}") int staleSeconds,
            @Value("${FOODMATE_AGENT_RECOVERY_RECONCILE_LIMIT:20}") int limit,
            ObjectProvider<AgentOperationMetrics> metricsProvider) {
        this(
                storeProvider,
                recovery,
                enabled,
                staleSeconds,
                limit,
                metricsProvider.getIfAvailable());
    }

    private RuntimeCheckpointRecoveryReconciler(
            ObjectProvider<RuntimeRecoveryRepository> storeProvider,
            RuntimeRecoveryService recovery,
            boolean enabled,
            int staleSeconds,
            int limit,
            AgentOperationMetrics metrics) {
        this.store = storeProvider.getIfAvailable();
        this.recovery = recovery;
        this.enabled = enabled;
        this.staleSeconds = Math.max(1, staleSeconds);
        this.limit = Math.max(1, limit);
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${FOODMATE_AGENT_RECOVERY_RECONCILE_MS:5000}")
    public void scheduledReconcile() {
        if (enabled) triggerStaleRecoveries();
    }

    public TriggerResult triggerStaleRecoveries() {
        if (!enabled || store == null) return new TriggerResult(0, List.of());
        List<RecoveryCandidate> candidates = store.findStaleToolWaitRuns(staleSeconds, limit);
        if (metrics != null) metrics.queueDepth("local", "recovery", "pending", candidates.size());
        int recovered = 0;
        List<String> dispatches = new java.util.ArrayList<>();
        for (RecoveryCandidate candidate : candidates) {
            Timer.Sample sample = metrics == null ? null : metrics.start();
            if (metrics != null) metrics.count("local", "recovery", "accepted", "candidate");
            boolean success = false;
            try {
                RuntimeRecoveryService.RecoveryResult result =
                        recovery.recoverFromPersistedCheckpoint(
                                candidate.userId(), candidate.runId());
                recovered++;
                dispatches.add(result.dispatchId());
                success = true;
                if (metrics != null) metrics.count("local", "recovery", "success", "recovered");
            } catch (com.foodmate.shared.runtime.RuntimeException exception) {
                // One stale Run must not block recovery of the remaining candidates.
                log.warn(
                        "runtime checkpoint recovery skipped: run_id={}, code={}",
                        candidate.runId(),
                        exception.code());
                if (metrics != null) metrics.count("local", "recovery", "failed", "recovery_error");
            } finally {
                if (metrics != null)
                    metrics.stop(
                            sample,
                            "local",
                            "recovery",
                            success ? "success" : "failed",
                            success ? "recovered" : "recovery_error");
            }
        }
        return new TriggerResult(recovered, List.copyOf(dispatches));
    }

    public record TriggerResult(int recovered, List<String> dispatchIds) {}
}
