package com.foodmate.application.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.application.runtime.port.out.MessagePublisherPort;
import com.foodmate.application.runtime.service.V1RuntimeEventService;
import com.foodmate.application.runtime.service.impl.JavaRuntimeCommandServiceImpl;
import com.foodmate.shared.runtime.RuntimeException;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1RunEvent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class JavaRuntimeCommandServiceImplTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private MessagePublisherPort publisher;
    private JavaRuntimeCommandServiceImpl service;
    private List<MessagePublisherPort.PublishRequest> published;

    @BeforeEach
    void setUp() {
        publisher = mock(MessagePublisherPort.class);
        published = new ArrayList<>();
        when(publisher.publish(any()))
                .thenAnswer(
                        invocation -> {
                            published.add(invocation.getArgument(0));
                            return new MessagePublisherPort.PublishResult("message-1");
                        });
        ObjectProvider<MessagePublisherPort> publisherProvider = provider(publisher);
        ObjectProvider<V1RuntimeEventService> eventProvider = provider(null);
        service = new JavaRuntimeCommandServiceImpl(publisherProvider, eventProvider, "events-v1");
    }

    @Test
    void dispatchPublishesContiguousDeterministicEvents() throws Exception {
        var result = service.dispatch(command(Instant.now().plusSeconds(60)));

        assertEquals("completed", result.status());
        assertEquals(
                List.of(
                        "run.accepted",
                        "run.routed",
                        "run.context_assembled",
                        "run.eval_decided",
                        "run.answer_stream",
                        "run.completed"),
                eventTypes());
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L), eventSequences());
        JsonNode completed = mapper.readTree(published.getLast().body());
        assertEquals("completed", completed.path("payload").path("status").asText());
        JsonNode eval = eventPayload("run.eval_decided");
        assertTrue(eval.path("eval_id").asText().startsWith("eval-"));
        assertEquals("prompt-v1", eval.path("prompt_version").asText());
        assertEquals("foodmate-eval-rubric-v1", eval.path("rubric_version").asText());
        assertEquals(
                eval.path("eval_id").asText(), completed.path("payload").path("eval_id").asText());
        assertEquals(
                eval.path("rubric_version").asText(),
                completed.path("payload").path("rubric_version").asText());
    }

    @Test
    void expiredDispatchPublishesAcceptedThenDeadlineFailure() throws Exception {
        var result = service.dispatch(command(Instant.now().minusSeconds(1)));

        assertEquals("failed", result.status());
        assertEquals(List.of("run.accepted", "run.failed"), eventTypes());
        assertEquals(2L, mapper.readTree(published.getLast().body()).path("event_seq").asLong());
        assertEquals(
                "RUNTIME_DEADLINE_EXCEEDED",
                mapper.readTree(published.getLast().body()).path("payload").path("code").asText());
    }

    @Test
    void skipRemainsExplicitlyUnavailableUntilToolPhase() {
        assertThrows(
                RuntimeException.class,
                () ->
                        service.skip(
                                new com.foodmate.shared.runtime.V1SkipCommand(
                                        "v1",
                                        "1001",
                                        "dispatch-1",
                                        1,
                                        "skip-1",
                                        "proposal-1",
                                        "invocation-1",
                                        "calculator",
                                        "request-1",
                                        "trace-1",
                                        "sha256:request",
                                        "sha256:proposal",
                                        Instant.now().plusSeconds(60),
                                        "user_requested",
                                        Instant.now())));
    }

    private V1RunCommand command(Instant deadline) {
        return new V1RunCommand(
                "v1",
                "1001",
                "dispatch-1",
                1,
                "request-1",
                "trace-1",
                "sha256:request",
                deadline,
                new V1RunCommand.V1Message("message-1", "hello", List.of()),
                new V1RunCommand.AuthorizedContext(
                        "session-1",
                        "Asia/Shanghai",
                        "zh-CN",
                        "v1",
                        List.of(),
                        null,
                        List.of(),
                        null,
                        "private"),
                new V1RunCommand.RuntimeOptions(
                        "prompt-v1",
                        12,
                        true,
                        new V1RunCommand.BudgetSnapshot(
                                12000,
                                new BigDecimal("5"),
                                2,
                                1,
                                1,
                                12,
                                12,
                                30,
                                120,
                                30,
                                900,
                                1,
                                "fixture-v1")),
                null);
    }

    private List<String> eventTypes() throws Exception {
        return published.stream().map(request -> read(request).eventType()).toList();
    }

    private List<Long> eventSequences() throws Exception {
        return published.stream().map(request -> read(request).eventSeq()).toList();
    }

    private JsonNode eventPayload(String eventType) throws Exception {
        return published.stream()
                .map(
                        request -> {
                            try {
                                return mapper.readTree(request.body());
                            } catch (Exception exception) {
                                throw new AssertionError(exception);
                            }
                        })
                .filter(node -> eventType.equals(node.path("event_type").asText()))
                .map(node -> node.path("payload"))
                .findFirst()
                .orElseThrow();
    }

    private V1RunEvent read(MessagePublisherPort.PublishRequest request) {
        try {
            return mapper.readValue(request.body(), V1RunEvent.class);
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
