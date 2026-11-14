package com.foodmate.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

class RuntimeTransportConfigurationTest {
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
