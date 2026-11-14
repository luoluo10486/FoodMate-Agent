package com.foodmate.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

class LocalActuatorMetricsConfigurationTest {
    @Test
    void localProfileExposesMetricsAndHealthProbes() throws IOException {
        List<PropertySource<?>> sources =
                new YamlPropertySourceLoader()
                        .load("application-local", new ClassPathResource("application-local.yml"));

        assertThat(sources).isNotEmpty();
        PropertySource<?> properties = sources.get(0);
        assertThat(properties.getProperty("management.endpoints.web.exposure.include"))
                .as("local Actuator web exposure")
                .isEqualTo("health,info,metrics,prometheus");
        assertThat(properties.getProperty("management.endpoint.health.probes.enabled"))
                .as("local liveness/readiness probes")
                .isEqualTo(true);
        assertThat(properties.getProperty("management.metrics.tags.application"))
                .as("local metrics application tag")
                .isEqualTo("${spring.application.name:foodmate}");
        assertThat(properties.getProperty("management.metrics.export.prometheus.enabled"))
                .as("local Prometheus exporter")
                .isEqualTo("${FOODMATE_MANAGEMENT_PROMETHEUS_ENABLED:true}");
    }

    @Test
    void productionProfileKeepsMetricsOptIn() throws IOException {
        List<PropertySource<?>> sources =
                new YamlPropertySourceLoader()
                        .load("application-prod", new ClassPathResource("application-prod.yml"));

        assertThat(sources).isNotEmpty();
        PropertySource<?> properties = sources.get(0);
        assertThat(properties.getProperty("management.endpoints.web.exposure.include"))
                .as("production Actuator web exposure")
                .isEqualTo("${FOODMATE_MANAGEMENT_ENDPOINTS:health,info}");
        assertThat(properties.getProperty("management.metrics.export.prometheus.enabled"))
                .as("production Prometheus exporter")
                .isEqualTo("${FOODMATE_MANAGEMENT_PROMETHEUS_ENABLED:false}");
    }

    @Test
    void readinessGroupIncludesFoodMateDependencyProbe() throws IOException {
        List<PropertySource<?>> sources =
                new YamlPropertySourceLoader()
                        .load("application", new ClassPathResource("application.yml"));

        assertThat(sources).isNotEmpty();
        PropertySource<?> properties = sources.get(0);
        assertThat(properties.getProperty("management.endpoint.health.group.readiness.include"))
                .isEqualTo("readinessState,foodmateReadiness");
        assertThat(
                        properties.getProperty(
                                "management.endpoint.health.group.readiness.show-components"))
                .isEqualTo("always");
        assertThat(
                        properties.getProperty(
                                "management.endpoint.health.group.readiness.show-details"))
                .isEqualTo("always");
    }

    @Test
    void runtimeEvalRubricVersionIsExplicitlyConfigurable() throws IOException {
        List<PropertySource<?>> sources =
                new YamlPropertySourceLoader()
                        .load("application", new ClassPathResource("application.yml"));

        assertThat(sources).isNotEmpty();
        PropertySource<?> properties = sources.get(0);
        assertThat(properties.getProperty("foodmate.runtime.eval.rubric-version"))
                .isEqualTo("${FOODMATE_AGENT_EVAL_RUBRIC_VERSION:foodmate-eval-rubric-v1}");
    }

    @Test
    void uploadContainerLimitMatchesKnowledgeBatchContract() throws IOException {
        List<PropertySource<?>> sources =
                new YamlPropertySourceLoader()
                        .load("application", new ClassPathResource("application.yml"));

        assertThat(sources).isNotEmpty();
        PropertySource<?> properties = sources.get(0);
        assertThat(properties.getProperty("spring.servlet.multipart.max-file-size"))
                .isEqualTo("${FOODMATE_UPLOAD_MAX_FILE_SIZE:20MB}");
        assertThat(properties.getProperty("spring.servlet.multipart.max-request-size"))
                .isEqualTo("${FOODMATE_UPLOAD_MAX_REQUEST_SIZE:420MB}");
    }
}
