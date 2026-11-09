package com.foodmate.bootstrap;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.application.knowledge.messaging.KnowledgeIndexResultMessageProcessor;
import com.foodmate.application.knowledge.messaging.KnowledgeIndexWorkerMessageProcessor;
import com.foodmate.application.knowledge.messaging.KnowledgePurgeWorkerMessageProcessor;
import com.foodmate.application.knowledge.messaging.KnowledgeVisibilityMessageProcessor;
import com.foodmate.application.retention.messaging.DataRetentionResultMessageProcessor;
import com.foodmate.application.runtime.port.out.MessagePublisherPort;
import com.foodmate.application.runtime.port.out.RuntimeClientPort;
import com.foodmate.application.runtime.processor.JavaRuntimeCommandMessageProcessor;
import com.foodmate.application.runtime.processor.JavaRuntimeResultMessageProcessor;
import com.foodmate.application.runtime.processor.RuntimeEventMessageProcessor;
import com.foodmate.application.runtime.processor.RuntimeProposalMessageProcessor;
import com.foodmate.application.runtime.service.RuntimeDlqService;
import com.foodmate.infrastructure.messaging.rocketmq.RocketMqConsumerContainer;
import com.foodmate.infrastructure.messaging.rocketmq.RocketMqMessagePublisher;
import com.foodmate.infrastructure.messaging.rocketmq.RocketMqSettings;
import com.foodmate.infrastructure.messaging.rocketmq.V1RocketMqRuntimeClient;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RocketMQ 异步主通道装配（ADR-0005）。
 *
 * <p>只有 {@code foodmate.runtime.transport=rocketmq} 时才装配，此时本类提供的 {@link RuntimeClientPort} 会覆盖
 * {@link RuntimeClientConfiguration} 的 HTTP 实现—— 配置指南 §5.9 规则 10 要求「同一进程不能同时启用 HTTP 与 MQ 业务派发」。
 *
 * <p>Topic 与 consumer group 的合法性在 {@link RocketMqSettings} 构造时校验， 非法命名会让 Spring 装配直接失败，符合「非法配置使
 * readiness 失败」的架构规则。
 */
@Configuration
@ConditionalOnProperty(name = "foodmate.runtime.transport", havingValue = "rocketmq")
public class RuntimeRocketMqConfiguration {

    @Bean
    RocketMqSettings rocketMqSettings(
            @Value("${foodmate.runtime.rocketmq.name-server}") String nameServer,
            @Value("${foodmate.runtime.rocketmq.command-topic:foodmate-agent-command-v1}")
                    String commandTopic,
            @Value("${foodmate.runtime.rocketmq.event-topic:foodmate-agent-event-v1}")
                    String eventTopic,
            @Value("${foodmate.runtime.rocketmq.proposal-topic:foodmate-agent-proposal-v1}")
                    String proposalTopic,
            @Value("${foodmate.runtime.rocketmq.result-topic:foodmate-agent-result-v1}")
                    String resultTopic,
            @Value(
                            "${foodmate.runtime.rocketmq.java-event-consumer-group:foodmate-java-agent-event-v1}")
                    String eventGroup,
            @Value(
                            "${foodmate.runtime.rocketmq.java-proposal-consumer-group:foodmate-java-agent-proposal-v1}")
                    String proposalGroup,
            @Value(
                            "${foodmate.runtime.rocketmq.producer-group:foodmate-java-agent-command-producer-v1}")
                    String producerGroup,
            @Value("${foodmate.runtime.rocketmq.send-timeout-ms:3000}") int sendTimeoutMs,
            @Value("${foodmate.runtime.rocketmq.producer-max-retries:3}") int producerMaxRetries,
            @Value("${foodmate.runtime.rocketmq.consumer-max-retries:8}") int consumerMaxRetries) {
        return new RocketMqSettings(
                nameServer,
                commandTopic,
                eventTopic,
                proposalTopic,
                resultTopic,
                eventGroup,
                proposalGroup,
                producerGroup,
                sendTimeoutMs,
                producerMaxRetries,
                consumerMaxRetries);
    }

    @Bean(destroyMethod = "")
    RuntimeClientPort v1RocketMqRuntimeClient(
            DefaultMQProducer producer,
            RocketMqSettings settings,
            ObjectMapper objectMapper,
            @Value("${foodmate.runtime.contract-version:v1}") String contractVersion)
            throws Exception {
        // Broker 已确认但客户端未收到响应时不静默换队列重发：Outbox Relay 负责重试，
        // 由 dispatch_id 幂等吸收，避免同一命令产生两条语义不同的消息。
        return new V1RocketMqRuntimeClient(producer, settings, objectMapper, contractVersion);
    }

    @Bean(destroyMethod = "")
    MessagePublisherPort runtimeMessagePublisher(
            DefaultMQProducer producer,
            RocketMqSettings settings,
            ObjectMapper objectMapper,
            @Value("${foodmate.runtime.contract-version:v1}") String contractVersion) {
        return new RocketMqMessagePublisher(producer, settings, objectMapper, contractVersion);
    }

    @Bean(destroyMethod = "shutdown")
    DefaultMQProducer runtimeMqProducer(RocketMqSettings settings) throws Exception {
        DefaultMQProducer producer = new DefaultMQProducer(settings.producerGroup());
        producer.setNamesrvAddr(settings.nameServer());
        producer.setSendMsgTimeout(settings.sendTimeoutMs());
        producer.setRetryTimesWhenSendFailed(settings.producerMaxRetries());
        producer.setRetryAnotherBrokerWhenNotStoreOK(false);
        producer.start();
        return producer;
    }

    /** 消费 Python 回传的 RunEvent；顺序消费保证同一 Run 的 event_seq 按序进入 Inbox。 */
    @Bean(initMethod = "start", destroyMethod = "close")
    RocketMqConsumerContainer runtimeEventConsumer(
            RocketMqSettings settings, RuntimeEventMessageProcessor processor) {
        return RocketMqConsumerContainer.orderly(
                settings.nameServer(),
                settings.javaEventConsumerGroup(),
                settings.eventTopic(),
                settings.consumerMaxRetries(),
                processor);
    }

    /** 归档耗尽重试的事件消息。DLQ 归档本身没有顺序要求，用并发消费即可。 */
    @Bean(initMethod = "start", destroyMethod = "close")
    RocketMqConsumerContainer runtimeEventDlqConsumer(
            RocketMqSettings settings, RuntimeDlqService dlqService) {
        String group = settings.javaEventConsumerGroup();
        return RocketMqConsumerContainer.concurrent(
                settings.nameServer(),
                group + "-dlq",
                settings.deadLetterTopic(group),
                1,
                dlqService);
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    RocketMqConsumerContainer runtimeProposalConsumer(
            RocketMqSettings settings, RuntimeProposalMessageProcessor processor) {
        return RocketMqConsumerContainer.concurrent(
                settings.nameServer(),
                settings.javaProposalConsumerGroup(),
                settings.proposalTopic(),
                settings.consumerMaxRetries(),
                processor);
    }

    /** 消费 Java Runtime 自身的 V1 命令；启用后替代 Python command consumer。 */
    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(name = "foodmate.runtime.java.enabled", havingValue = "true")
    RocketMqConsumerContainer javaRuntimeCommandConsumer(
            RocketMqSettings settings,
            JavaRuntimeCommandMessageProcessor processor,
            @Value(
                            "${foodmate.runtime.rocketmq.java-command-consumer-group:foodmate-java-agent-command-v1}")
                    String group) {
        return RocketMqConsumerContainer.orderly(
                settings.nameServer(),
                group,
                settings.commandTopic(),
                settings.consumerMaxRetries(),
                processor);
    }

    /** 消费 Java Tool Gateway 回传结果；与命令 consumer 使用独立 group，避免相互抢消息。 */
    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(name = "foodmate.runtime.java.enabled", havingValue = "true")
    RocketMqConsumerContainer javaRuntimeResultConsumer(
            RocketMqSettings settings,
            JavaRuntimeResultMessageProcessor processor,
            @Value(
                            "${foodmate.runtime.rocketmq.java-result-consumer-group:foodmate-java-agent-result-v1}")
                    String group) {
        return RocketMqConsumerContainer.concurrent(
                settings.nameServer(),
                group,
                settings.resultTopic(),
                settings.consumerMaxRetries(),
                processor);
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    RocketMqConsumerContainer knowledgeIndexResultConsumer(
            RocketMqSettings settings,
            KnowledgeIndexResultMessageProcessor processor,
            @Value("${foodmate.knowledge.rocketmq.result-topic:foodmate-knowledge-index-result-v1}")
                    String topic,
            @Value(
                            "${foodmate.knowledge.rocketmq.java-result-consumer-group:foodmate-java-knowledge-index-result-v1}")
                    String group) {
        return RocketMqConsumerContainer.concurrent(
                settings.nameServer(), group, topic, settings.consumerMaxRetries(), processor);
    }

    /** Java 知识索引 Worker；灰度期间与 Python consumer 使用独立开关和消费组。 */
    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(name = "foodmate.knowledge.java.enabled", havingValue = "true")
    RocketMqConsumerContainer knowledgeIndexConsumer(
            RocketMqSettings settings,
            KnowledgeIndexWorkerMessageProcessor processor,
            @Value("${foodmate.knowledge.rocketmq.index-topic:foodmate-knowledge-index-v1}")
                    String topic,
            @Value(
                            "${foodmate.knowledge.rocketmq.java-index-consumer-group:foodmate-java-knowledge-index-v1}")
                    String group) {
        return RocketMqConsumerContainer.concurrent(
                settings.nameServer(), group, topic, settings.consumerMaxRetries(), processor);
    }

    /** Java 知识可见性投影 Worker；只更新向量索引元数据。 */
    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(name = "foodmate.knowledge.java.enabled", havingValue = "true")
    RocketMqConsumerContainer knowledgeVisibilityConsumer(
            RocketMqSettings settings,
            KnowledgeVisibilityMessageProcessor processor,
            @Value(
                            "${foodmate.knowledge.rocketmq.visibility-topic:foodmate-knowledge-visibility-v1}")
                    String topic,
            @Value(
                            "${foodmate.knowledge.rocketmq.java-visibility-consumer-group:foodmate-java-knowledge-visibility-v1}")
                    String group) {
        return RocketMqConsumerContainer.concurrent(
                settings.nameServer(), group, topic, settings.consumerMaxRetries(), processor);
    }

    /** Java 向量清理 Worker；结果回传 retention 结果 topic。 */
    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(name = "foodmate.knowledge.java.enabled", havingValue = "true")
    RocketMqConsumerContainer knowledgePurgeConsumer(
            RocketMqSettings settings,
            KnowledgePurgeWorkerMessageProcessor processor,
            @Value("${foodmate.knowledge.rocketmq.purge-topic:foodmate-knowledge-purge-v1}")
                    String topic,
            @Value(
                            "${foodmate.knowledge.rocketmq.java-purge-consumer-group:foodmate-java-knowledge-purge-v1}")
                    String group) {
        return RocketMqConsumerContainer.concurrent(
                settings.nameServer(), group, topic, settings.consumerMaxRetries(), processor);
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    RocketMqConsumerContainer retentionResultConsumer(
            RocketMqSettings settings,
            DataRetentionResultMessageProcessor processor,
            @Value("${foodmate.retention.rocketmq.result-topic:foodmate-knowledge-purge-result-v1}")
                    String topic,
            @Value(
                            "${foodmate.retention.rocketmq.java-result-consumer-group:foodmate-java-knowledge-purge-result-v1}")
                    String group) {
        return RocketMqConsumerContainer.concurrent(
                settings.nameServer(), group, topic, settings.consumerMaxRetries(), processor);
    }
}
