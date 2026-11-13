package com.foodmate.application.runtime.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.foodmate.application.runtime.port.out.CancellationRepository;
import com.foodmate.application.runtime.port.out.RuntimeClientPort;
import com.foodmate.application.runtime.service.V1RuntimeEventService;
import com.foodmate.shared.id.IdGenerator;
import com.foodmate.shared.runtime.V1CancelCommand;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/** 校验取消请求的截止时间由配置计算并在发布时复用持久化值。 */
class RuntimeCancellationServiceImplTest {
    @Test
    void requestPersistsConfiguredDeadline() {
        CancellationRepository store = mock(CancellationRepository.class);
        IdGenerator ids = mock(IdGenerator.class);
        V1RuntimeEventService events = mock(V1RuntimeEventService.class);
        when(ids.nextId()).thenReturn(101L);
        when(store.findActiveDispatch(42L))
                .thenReturn(new CancellationRepository.ActiveDispatch("dispatch-42", 2, "active"));

        RuntimeCancellationServiceImpl service =
                new RuntimeCancellationServiceImpl(
                        store, ids, provider(null), events, provider(null), 17);

        service.request(7L, "42", "user_requested");

        ArgumentCaptor<CancellationRepository.NewCancellation> captor =
                ArgumentCaptor.forClass(CancellationRepository.NewCancellation.class);
        verify(store).insertRequested(captor.capture());
        CancellationRepository.NewCancellation cancellation = captor.getValue();
        assertEquals(101L, cancellation.id());
        assertEquals(cancellation.requestedAt().plusSeconds(17), cancellation.deadlineAt());
        verify(store).incrementCancellationEpoch(42L);
    }

    @Test
    void publishUsesPersistedDeadlineInCancelCommand() {
        CancellationRepository store = mock(CancellationRepository.class);
        RuntimeClientPort client = mock(RuntimeClientPort.class);
        V1RuntimeEventService events = mock(V1RuntimeEventService.class);
        Instant requestedAt = Instant.parse("2026-11-13T08:00:00Z");
        Instant persistedDeadline = Instant.parse("2026-11-13T08:02:37Z");
        when(store.findRequested(10))
                .thenReturn(
                        java.util.List.of(
                                new CancellationRepository.PendingCancellation(
                                        7L,
                                        "42",
                                        "cancel-42",
                                        "dispatch-42",
                                        1,
                                        "sha256:cancel",
                                        "user_requested",
                                        requestedAt,
                                        persistedDeadline)));
        when(client.cancel(any())).thenReturn(new RuntimeClientPort.Response(202, "", "mq-7"));

        RuntimeCancellationServiceImpl service =
                new RuntimeCancellationServiceImpl(
                        store, mock(IdGenerator.class), provider(client), events, provider(null));

        service.publishRequested();

        ArgumentCaptor<V1CancelCommand> captor = ArgumentCaptor.forClass(V1CancelCommand.class);
        verify(client).cancel(captor.capture());
        assertEquals(persistedDeadline, captor.getValue().deadlineAt());
        verify(store).markDispatched(7L, "rocketmq", "mq-7");
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
