package com.foodmate.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.application.knowledge.port.out.KnowledgeSearchPort;
import com.foodmate.application.runtime.port.out.RuntimeClientPort;
import com.foodmate.application.runtime.port.out.RuntimeGatewayPort;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class RuntimeTransportConfigurationTest {
    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner()
                    .withUserConfiguration(RuntimeClientConfiguration.class)
                    .withBean(ObjectMapper.class, ObjectMapper::new);

    @Test
    void staleAgentBaseUrlDoesNotActivateHttpClientsForRocketMq() {
        contextRunner
                .withPropertyValues(
                        "foodmate.runtime.transport=rocketmq",
                        "foodmate.runtime.agent-base-url=http://legacy-runtime:9000")
                .run(
                        context -> {
                            assertThat(context).hasNotFailed();
                            assertThat(context).doesNotHaveBean(RuntimeClientPort.class);
                            assertThat(context).doesNotHaveBean(RuntimeGatewayPort.class);
                            assertThat(context).doesNotHaveBean(KnowledgeSearchPort.class);
                        });
    }

    @Test
    void staleAgentBaseUrlDoesNotActivateHttpClientsWhenTransportIsMissing() {
        contextRunner
                .withPropertyValues("foodmate.runtime.agent-base-url=http://legacy-runtime:9000")
                .run(
                        context -> {
                            assertThat(context).hasNotFailed();
                            assertThat(context).doesNotHaveBean(RuntimeClientPort.class);
                            assertThat(context).doesNotHaveBean(RuntimeGatewayPort.class);
                            assertThat(context).doesNotHaveBean(KnowledgeSearchPort.class);
                        });
    }

    @Test
    void explicitHttpTransportCreatesCompatibilityClients() {
        contextRunner
                .withPropertyValues(
                        "foodmate.runtime.transport=http",
                        "foodmate.runtime.agent-base-url=http://legacy-runtime:9000")
                .run(
                        context -> {
                            assertThat(context).hasNotFailed();
                            assertThat(context).hasSingleBean(RuntimeClientPort.class);
                            assertThat(context).hasSingleBean(RuntimeGatewayPort.class);
                            assertThat(context).hasSingleBean(KnowledgeSearchPort.class);
                        });
    }

    @Test
    void httpRuntimeClientConfigurationRequiresExplicitTransport() {
        ConditionalOnProperty condition =
                RuntimeClientConfiguration.class.getAnnotation(ConditionalOnProperty.class);

        assertThat(condition).isNotNull();
        assertThat(condition.name()).containsExactly("foodmate.runtime.transport");
        assertThat(condition.havingValue()).isEqualTo("http");
        assertThat(condition.matchIfMissing()).isFalse();
    }

    @Test
    void httpRuntimeClientRequiresExplicitTransportProperty() {
        Method runtimeClientMethod =
                Arrays.stream(RuntimeClientConfiguration.class.getDeclaredMethods())
                        .filter(method -> method.getName().equals("v1RuntimeClient"))
                        .findFirst()
                        .orElseThrow();

        ConditionalOnProperty condition =
                runtimeClientMethod.getAnnotation(ConditionalOnProperty.class);

        assertThat(condition).isNotNull();
        assertThat(condition.name()).containsExactly("foodmate.runtime.transport");
        assertThat(condition.havingValue()).isEqualTo("http");
        assertThat(condition.matchIfMissing()).isFalse();
    }

    @Test
    void rocketMqRuntimeClientUsesFormalDefaultTransport() {
        ConditionalOnProperty condition =
                RuntimeRocketMqConfiguration.class.getAnnotation(ConditionalOnProperty.class);

        assertThat(condition).isNotNull();
        assertThat(condition.name()).containsExactly("foodmate.runtime.transport");
        assertThat(condition.havingValue()).isEqualTo("rocketmq");
        assertThat(condition.matchIfMissing()).isTrue();
    }
}
