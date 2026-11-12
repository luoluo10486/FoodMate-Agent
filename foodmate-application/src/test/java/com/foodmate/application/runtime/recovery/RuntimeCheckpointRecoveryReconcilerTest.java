package com.foodmate.application.runtime.recovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.foodmate.application.common.service.AgentOperationMetrics;
import com.foodmate.application.runtime.port.out.RuntimeRecoveryRepository;
import com.foodmate.application.runtime.service.RuntimeRecoveryService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class RuntimeCheckpointRecoveryReconcilerTest {
    @Test
    void recordsLowCardinalityMetricsForMixedRecoveryResults() {
        RuntimeRecoveryRepository store = mock(RuntimeRecoveryRepository.class);
        RuntimeRecoveryService recovery = mock(RuntimeRecoveryService.class);
        MetricFixture metricFixture = metrics();
        AgentOperationMetrics metrics = metricFixture.metrics();
        ObjectProvider<RuntimeRecoveryRepository> storeProvider = provider(store);

        when(store.findStaleToolWaitRuns(30, 2))
                .thenReturn(
                        List.of(
                                new RuntimeRecoveryRepository.RecoveryCandidate(11L, 7L),
                                new RuntimeRecoveryRepository.RecoveryCandidate(12L, 8L)));
        when(recovery.recoverFromPersistedCheckpoint(7L, 11L))
                .thenReturn(new RuntimeRecoveryService.RecoveryResult("11", "dsp-11", 2, "queued"));
        when(recovery.recoverFromPersistedCheckpoint(8L, 12L))
                .thenThrow(
                        new com.foodmate.shared.runtime.RuntimeException(
                                "RECOVERY_CONTEXT_INVALID", "checkpoint is invalid"));

        RuntimeCheckpointRecoveryReconciler reconciler =
                new RuntimeCheckpointRecoveryReconciler(
                        storeProvider, recovery, true, 30, 2, provider(metrics));

        RuntimeCheckpointRecoveryReconciler.TriggerResult result =
                reconciler.triggerStaleRecoveries();

        assertEquals(1, result.recovered());
        assertEquals(List.of("dsp-11"), result.dispatchIds());
        assertEquals(
                2.0,
                metricFixture
                        .registry()
                        .get("foodmate.agent.operations")
                        .tags(
                                "transport", "local",
                                "operation", "recovery",
                                "result", "accepted",
                                "reason", "candidate")
                        .counter()
                        .count());
        assertEquals(
                1.0,
                metricFixture
                        .registry()
                        .get("foodmate.agent.operations")
                        .tags(
                                "transport", "local",
                                "operation", "recovery",
                                "result", "success",
                                "reason", "recovered")
                        .counter()
                        .count());
        assertEquals(
                1.0,
                metricFixture
                        .registry()
                        .get("foodmate.agent.operations")
                        .tags(
                                "transport", "local",
                                "operation", "recovery",
                                "result", "failed",
                                "reason", "recovery_error")
                        .counter()
                        .count());
        assertEquals(
                2.0,
                metricFixture
                        .registry()
                        .get("foodmate.agent.queue.depth")
                        .tags(
                                "transport", "local",
                                "operation", "recovery",
                                "result", "pending",
                                "reason", "queue_depth")
                        .gauge()
                        .value());
    }

    @Test
    void disabledRecoveryDoesNotReadCandidates() {
        RuntimeRecoveryRepository store = mock(RuntimeRecoveryRepository.class);
        RuntimeRecoveryService recovery = mock(RuntimeRecoveryService.class);

        RuntimeCheckpointRecoveryReconciler reconciler =
                new RuntimeCheckpointRecoveryReconciler(provider(store), recovery, false, 30, 20);

        assertEquals(
                new RuntimeCheckpointRecoveryReconciler.TriggerResult(0, List.of()),
                reconciler.triggerStaleRecoveries());
        verifyNoInteractions(store, recovery);
    }

    private static MetricFixture metrics() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObjectProvider<MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(registry);
        return new MetricFixture(new AgentOperationMetrics(provider), registry);
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    private record MetricFixture(AgentOperationMetrics metrics, SimpleMeterRegistry registry) {}
}
