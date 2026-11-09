package com.foodmate.application.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.application.runtime.messaging.MessageProperties;
import com.foodmate.application.runtime.messaging.MqConsumeDecision;
import com.foodmate.application.runtime.messaging.MqMessageHandler.MqMessageContext;
import com.foodmate.application.runtime.processor.JavaRuntimeResultMessageProcessor;
import com.foodmate.application.runtime.service.JavaRuntimeCommandService;
import com.foodmate.shared.runtime.V1ToolResult;
import java.util.List;
import org.junit.jupiter.api.Test;

class JavaRuntimeResultMessageProcessorTest {
    @Test
    void validResultAdvancesRuntimeAndAcknowledgesMessage() throws Exception {
        JavaRuntimeCommandService runtime = mock(JavaRuntimeCommandService.class);
        JavaRuntimeResultMessageProcessor processor =
                new JavaRuntimeResultMessageProcessor(runtime);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        V1ToolResult result =
                new V1ToolResult(
                        "v1",
                        "proposal-1",
                        "sha256:request",
                        "42",
                        "invocation-1",
                        "succeeded",
                        null,
                        List.of());

        assertEquals(
                MqConsumeDecision.ACK,
                processor.handle(
                        mapper.writeValueAsString(result),
                        new MqMessageContext(
                                "result", "message-1", "42", 0, MessageProperties.empty())));
        verify(runtime).applyToolResult(any(V1ToolResult.class));
    }

    @Test
    void malformedResultIsRejected() {
        JavaRuntimeCommandService runtime = mock(JavaRuntimeCommandService.class);
        JavaRuntimeResultMessageProcessor processor =
                new JavaRuntimeResultMessageProcessor(runtime);

        assertEquals(
                MqConsumeDecision.REJECT,
                processor.handle(
                        "{not-json",
                        new MqMessageContext(
                                "result", "message-1", "42", 0, MessageProperties.empty())));
    }
}
