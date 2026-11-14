package com.foodmate.application.runtime.service.impl;

import com.foodmate.application.runtime.engine.RuntimeStateMachine;
import com.foodmate.application.runtime.port.out.MessagePublisherPort;
import com.foodmate.application.runtime.service.JavaRuntimeCommandService;
import com.foodmate.application.runtime.service.ModelInvocationService;
import com.foodmate.application.runtime.service.V1RuntimeEventService;
import com.foodmate.shared.runtime.V1CancelCommand;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1SkipCommand;
import com.foodmate.shared.runtime.V1ToolResult;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Java Runtime 固定状态机的 application 入口。 */
@Service
@ConditionalOnProperty(name = "foodmate.runtime.java.enabled", havingValue = "true")
public final class JavaRuntimeCommandServiceImpl implements JavaRuntimeCommandService {
    private static final String DEFAULT_EVAL_RUBRIC_VERSION = "foodmate-eval-rubric-v1";
    private final RuntimeStateMachine stateMachine;

    /** 保持 Phase 1 测试和 HTTP 兼容入口的构造方式。 */
    public JavaRuntimeCommandServiceImpl(
            ObjectProvider<MessagePublisherPort> publisherProvider,
            ObjectProvider<V1RuntimeEventService> eventProvider,
            String eventTopic) {
        this(publisherProvider, eventProvider, eventTopic, "foodmate-agent-proposal-v1");
    }

    public JavaRuntimeCommandServiceImpl(
            ObjectProvider<MessagePublisherPort> publisherProvider,
            ObjectProvider<V1RuntimeEventService> eventProvider,
            String eventTopic,
            String proposalTopic) {
        this(publisherProvider, eventProvider, eventTopic, proposalTopic, null, false);
    }

    public JavaRuntimeCommandServiceImpl(
            ObjectProvider<MessagePublisherPort> publisherProvider,
            ObjectProvider<V1RuntimeEventService> eventProvider,
            String eventTopic,
            String proposalTopic,
            ObjectProvider<ModelInvocationService> modelProvider,
            boolean modelEnabled) {
        this(
                publisherProvider,
                eventProvider,
                eventTopic,
                proposalTopic,
                modelProvider,
                modelEnabled,
                2048,
                150,
                DEFAULT_EVAL_RUBRIC_VERSION);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public JavaRuntimeCommandServiceImpl(
            ObjectProvider<MessagePublisherPort> publisherProvider,
            ObjectProvider<V1RuntimeEventService> eventProvider,
            @Value("${foodmate.runtime.rocketmq.event-topic:foodmate-agent-event-v1}")
                    String eventTopic,
            @Value("${foodmate.runtime.rocketmq.proposal-topic:foodmate-agent-proposal-v1}")
                    String proposalTopic,
            ObjectProvider<ModelInvocationService> modelProvider,
            @Value("${foodmate.runtime.model.enabled:false}") boolean modelEnabled,
            @Value("${foodmate.runtime.stream.chunk-max-bytes:2048}") int streamChunkMaxBytes,
            @Value("${foodmate.runtime.stream.chunk-interval-ms:150}") long streamChunkIntervalMs,
            @Value("${foodmate.runtime.eval.rubric-version:foodmate-eval-rubric-v1}")
                    String evalRubricVersion) {
        this.stateMachine =
                new RuntimeStateMachine(
                        publisherProvider,
                        eventProvider,
                        eventTopic,
                        proposalTopic,
                        modelProvider,
                        modelEnabled,
                        streamChunkMaxBytes,
                        streamChunkIntervalMs,
                        evalRubricVersion);
    }

    @Override
    public Result dispatch(V1RunCommand command) {
        return stateMachine.dispatch(command);
    }

    @Override
    public Result cancel(V1CancelCommand command) {
        return stateMachine.cancel(command);
    }

    @Override
    public Result skip(V1SkipCommand command) {
        return stateMachine.skip(command);
    }

    @Override
    public Result applyToolResult(V1ToolResult result) {
        return stateMachine.applyToolResult(result);
    }
}
