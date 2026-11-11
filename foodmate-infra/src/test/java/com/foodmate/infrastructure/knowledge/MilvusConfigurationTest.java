package com.foodmate.infrastructure.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.mock.env.MockEnvironment;

class MilvusConfigurationTest {
    @Test
    void enablesClientWhenNutritionBackendIsEnabledAlone() {
        assertThat(
                        isMilvusEnabled(
                                "foodmate.rag.java-index.backend", "memory",
                                "foodmate.rag.nutrition-index.backend", "milvus"))
                .isTrue();
    }

    @Test
    void enablesClientWhenKnowledgeBackendIsEnabledAlone() {
        assertThat(
                        isMilvusEnabled(
                                "foodmate.rag.java-index.backend", "milvus",
                                "foodmate.rag.nutrition-index.backend", "disabled"))
                .isTrue();
    }

    @Test
    void disablesClientWhenBothBackendsAreDisabled() {
        assertThat(
                        isMilvusEnabled(
                                "foodmate.rag.java-index.backend", "memory",
                                "foodmate.rag.nutrition-index.backend", "disabled"))
                .isFalse();
    }

    private boolean isMilvusEnabled(String... propertyValues) {
        MockEnvironment environment = new MockEnvironment();
        for (int index = 0; index < propertyValues.length; index += 2)
            environment.setProperty(propertyValues[index], propertyValues[index + 1]);
        ConditionContext context = mock(ConditionContext.class);
        when(context.getEnvironment()).thenReturn(environment);
        return new MilvusConfiguration.MilvusBackendCondition().matches(context, null);
    }
}
