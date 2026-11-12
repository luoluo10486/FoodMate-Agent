package com.foodmate.application.runtime.admission;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.foodmate.application.runtime.port.out.AdmissionReconciliationRepository;
import com.foodmate.shared.id.IdGenerator;
import java.util.List;
import org.junit.jupiter.api.Test;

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
}
