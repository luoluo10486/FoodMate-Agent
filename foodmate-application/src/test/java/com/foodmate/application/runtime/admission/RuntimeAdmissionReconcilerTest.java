package com.foodmate.application.runtime.admission;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.foodmate.application.common.service.AgentOperationMetrics;
import com.foodmate.application.runtime.port.out.AdmissionReconciliationRepository;
import com.foodmate.application.runtime.port.out.CancellationRepository;
import com.foodmate.shared.id.IdGenerator;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class RuntimeAdmissionReconcilerTest {
    @Test
    void terminalRaceStillPublishesPromotedOutbox() {
        AdmissionReconciliationRepository store = mock(AdmissionReconciliationRepository.class);
        AgentAdmissionService admission = mock(AgentAdmissionService.class);
        IdGenerator ids = mock(IdGenerator.class);
        when(store.failRun(eq(42L), eq("RUNTIME_QUEUE_TIMEOUT"), anyString())).thenReturn(0);
        when(admission.releaseAndPromote("run-42")).thenReturn(List.of("run-43"));

        RuntimeAdmissionReconciler reconciler =
                new RuntimeAdmissionReconciler(store, admission, ids, 30);
        reconciler.fail(
                new AdmissionReconciliationRepository.RunRef(42L, "run-42"),
                "RUNTIME_QUEUE_TIMEOUT",
                "Agent 排队超时");

        verify(admission).releaseAndPromote("run-42");
        verify(store).promoteOutboxes(List.of("run-43"));
    }

    @Test
    void recordsAdmissionSnapshotDepthsWithFixedStates() {
        AdmissionReconciliationRepository store = mock(AdmissionReconciliationRepository.class);
        AgentAdmissionService admission = mock(AgentAdmissionService.class);
        IdGenerator ids = mock(IdGenerator.class);
        when(admission.promoteQueued()).thenReturn(List.of());
        when(admission.snapshot()).thenReturn(new AgentAdmissionService.AdmissionSnapshot(3, 7));
        when(store.findQueued(20)).thenReturn(List.of());
        when(store.findQueueExpired(30, 20)).thenReturn(List.of());
        when(store.findExecutionExpired(20)).thenReturn(List.of());
        when(store.findWaitingUserExpired(20)).thenReturn(List.of());

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObjectProvider<MeterRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(registry);
        AgentOperationMetrics metrics = new AgentOperationMetrics(registryProvider);
        ObjectProvider<AgentOperationMetrics> metricsProvider = mock(ObjectProvider.class);
        when(metricsProvider.getIfAvailable()).thenReturn(metrics);

        RuntimeAdmissionReconciler reconciler =
                new RuntimeAdmissionReconciler(store, admission, ids, 30, metricsProvider);
        reconciler.reconcile();

        org.junit.jupiter.api.Assertions.assertEquals(
                3.0,
                registry.get("foodmate.agent.queue.depth")
                        .tags(
                                "transport",
                                "local",
                                "operation",
                                "admission",
                                "result",
                                "leased",
                                "reason",
                                "queue_depth")
                        .gauge()
                        .value());
        org.junit.jupiter.api.Assertions.assertEquals(
                7.0,
                registry.get("foodmate.agent.queue.depth")
                        .tags(
                                "transport",
                                "local",
                                "operation",
                                "admission",
                                "result",
                                "pending",
                                "reason",
                                "queue_depth")
                        .gauge()
                        .value());
    }

    @Test
    void renewsOnlyRunsStillAuthoritativeInPostgres() {
        AdmissionReconciliationRepository store = mock(AdmissionReconciliationRepository.class);
        AgentAdmissionService admission = mock(AgentAdmissionService.class);
        IdGenerator ids = mock(IdGenerator.class);
        when(store.findActiveAdmissionRunIds()).thenReturn(List.of("run-1", "run-2"));
        when(admission.promoteQueued()).thenReturn(List.of());
        when(store.findQueued(20)).thenReturn(List.of());
        when(store.findQueueExpired(30, 20)).thenReturn(List.of());
        when(store.findExecutionExpired(20)).thenReturn(List.of());
        when(store.findWaitingUserExpired(20)).thenReturn(List.of());

        RuntimeAdmissionReconciler reconciler =
                new RuntimeAdmissionReconciler(store, admission, ids, 30);
        reconciler.reconcile();

        verify(admission).renewActiveLeases(Set.of("run-1", "run-2"));
    }

    @Test
    void cancellationDrainTimeoutFailsRunBeforeMarkingCancellationFailed() {
        AdmissionReconciliationRepository store = mock(AdmissionReconciliationRepository.class);
        AgentAdmissionService admission = mock(AgentAdmissionService.class);
        CancellationRepository cancellations = mock(CancellationRepository.class);
        IdGenerator ids = mock(IdGenerator.class);
        when(cancellations.findDrainExpired(20))
                .thenReturn(
                        List.of(
                                new CancellationRepository.PendingCancellation(
                                        7L,
                                        "42",
                                        "cancel-42",
                                        "dispatch-42",
                                        1,
                                        "sha256:cancel",
                                        "user_requested",
                                        Instant.now().minusSeconds(11),
                                        Instant.now().minusSeconds(1))));
        when(store.failRun(eq(42L), eq("RUNTIME_CANCEL_DRAIN_TIMEOUT"), anyString())).thenReturn(1);
        when(store.nextSseSequence(42L)).thenReturn(1L);
        when(admission.releaseAndPromote("42")).thenReturn(List.of());

        RuntimeAdmissionReconciler reconciler =
                new RuntimeAdmissionReconciler(store, admission, ids, 30, cancellations);

        reconciler.reconcile();

        verify(store).failRun(eq(42L), eq("RUNTIME_CANCEL_DRAIN_TIMEOUT"), anyString());
        verify(cancellations).markFailed(7L);
        verify(admission).releaseAndPromote("42");
    }
}
