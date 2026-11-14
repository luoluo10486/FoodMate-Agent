package com.foodmate.bootstrap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.security.KeyPairGenerator;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class M03ConfigurationValidatorTest {
    @Test
    void missingRuntimeTransportUsesRocketMqDefault() {
        assertDoesNotThrow(() -> new M03ConfigurationValidator(new MockEnvironment()).validate());
    }

    @Test
    void unknownRuntimeTransportIsRejected() {
        MockEnvironment environment =
                new MockEnvironment().withProperty("foodmate.runtime.transport", "python");

        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());
    }

    @Test
    void mixedCaseRuntimeTransportIsRejected() {
        MockEnvironment environment =
                new MockEnvironment().withProperty("foodmate.runtime.transport", "RocketMQ");

        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());
    }

    @Test
    void httpRuntimeTransportRequiresValidAgentBaseUrl() {
        MockEnvironment environment =
                new MockEnvironment().withProperty("foodmate.runtime.transport", "http");

        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());

        environment.withProperty("foodmate.runtime.agent-base-url", "ftp://runtime.internal");
        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());

        environment.withProperty("foodmate.runtime.agent-base-url", "http://runtime.internal:9002");
        assertDoesNotThrow(() -> new M03ConfigurationValidator(environment).validate());
    }

    @Test
    void httpRuntimeTransportRejectsCredentialedAgentBaseUrl() {
        MockEnvironment environment =
                new MockEnvironment()
                        .withProperty("foodmate.runtime.transport", "http")
                        .withProperty(
                                "foodmate.runtime.agent-base-url",
                                "https://user:secret@runtime.internal");

        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());
    }

    @Test
    void productionCannotDisableRuntimeTransport() {
        MockEnvironment environment =
                base("prod").withProperty("foodmate.runtime.transport", "disabled");

        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());
    }

    @Test
    void productionRejectsMissingDatabaseConfiguration() {
        MockEnvironment environment = base("prod");
        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());
    }

    @Test
    void productionRejectsInsecureCookieAndMissingRuntimeKeys() throws Exception {
        MockEnvironment environment =
                base("prod")
                        .withProperty(
                                "spring.datasource.url",
                                "jdbc:postgresql://db.internal:5432/foodmate")
                        .withProperty("spring.datasource.username", "foodmate")
                        .withProperty("spring.datasource.password", "strong-password")
                        .withProperty("foodmate.security.cookie-secure", "false");
        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());

        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String privateKey = Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded());
        String publicKey = Base64.getEncoder().encodeToString(keys.getPublic().getEncoded());
        environment
                .withProperty("foodmate.security.cookie-secure", "true")
                .withProperty("foodmate.runtime.service-jwt.java-private-key", privateKey)
                .withProperty("foodmate.runtime.service-jwt.java-public-key", publicKey)
                .withProperty("foodmate.runtime.service-jwt.java-kid", "java-test");
        assertDoesNotThrow(() -> new M03ConfigurationValidator(environment).validate());
    }

    @Test
    void productionRequiresCurrentKidInRotationKeyRing() throws Exception {
        var oldKeys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var currentKeys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String currentPrivateKey =
                Base64.getEncoder().encodeToString(currentKeys.getPrivate().getEncoded());
        String oldPublicKey = Base64.getEncoder().encodeToString(oldKeys.getPublic().getEncoded());
        String currentPublicKey =
                Base64.getEncoder().encodeToString(currentKeys.getPublic().getEncoded());
        MockEnvironment environment =
                base("prod")
                        .withProperty(
                                "spring.datasource.url",
                                "jdbc:postgresql://db.internal:5432/foodmate")
                        .withProperty("spring.datasource.username", "foodmate")
                        .withProperty("spring.datasource.password", "strong-password")
                        .withProperty("foodmate.security.cookie-secure", "true")
                        .withProperty(
                                "foodmate.runtime.service-jwt.java-private-key", currentPrivateKey)
                        .withProperty("foodmate.runtime.service-jwt.java-kid", "java-current")
                        .withProperty(
                                "foodmate.runtime.service-jwt.java-public-keys",
                                "java-old=" + oldPublicKey);

        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());

        environment.withProperty(
                "foodmate.runtime.service-jwt.java-public-keys",
                "java-old=" + oldPublicKey + ",java-current=" + currentPublicKey);
        assertDoesNotThrow(() -> new M03ConfigurationValidator(environment).validate());
    }

    @Test
    void productionRejectsWildcardActuatorExposure() {
        MockEnvironment environment =
                base("prod")
                        .withProperty(
                                "spring.datasource.url",
                                "jdbc:postgresql://db.internal:5432/foodmate")
                        .withProperty("spring.datasource.username", "foodmate")
                        .withProperty("spring.datasource.password", "strong-password")
                        .withProperty("foodmate.security.cookie-secure", "true")
                        .withProperty("foodmate.runtime.service-jwt.enabled", "false")
                        .withProperty("management.endpoints.web.exposure.include", "health,info,*");

        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());
    }

    @Test
    void productionRequiresJavaOnlyRuntimeAndDisablesLegacyHttp() {
        MockEnvironment environment = productionEnvironment();

        environment.withProperty("foodmate.runtime.java.enabled", "false");
        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());

        environment
                .withProperty("foodmate.runtime.java.enabled", "true")
                .withProperty("foodmate.knowledge.java.enabled", "false");
        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());

        environment
                .withProperty("foodmate.knowledge.java.enabled", "true")
                .withProperty("foodmate.runtime.legacy-http.enabled", "true");
        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());

        environment.withProperty("foodmate.runtime.legacy-http.enabled", "false");
        assertDoesNotThrow(() -> new M03ConfigurationValidator(environment).validate());
    }

    @Test
    void productionRejectsUnsafeModelEndpoint() {
        MockEnvironment environment =
                productionModelEnvironment()
                        .withProperty("foodmate.model.http.base-url", "http://localhost:8080/v1");

        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());

        environment.withProperty(
                "foodmate.model.http.base-url", "https://api.example.com/v1?tenant=foodmate");
        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());
    }

    @Test
    void productionModelHttpRequiresBothCredentials() {
        MockEnvironment environment = productionModelEnvironment();

        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());

        environment.withProperty("foodmate.model.http.api-key", "chat-secret");
        assertThrows(
                IllegalStateException.class,
                () -> new M03ConfigurationValidator(environment).validate());

        environment.withProperty("foodmate.model.http.embedding-api-key", "embedding-secret");
        assertDoesNotThrow(() -> new M03ConfigurationValidator(environment).validate());
    }

    @Test
    void enabledModelHttpRejectsInvalidNumericSettings() {
        String[][] invalidSettings = {
            {"foodmate.model.http.request-timeout-ms", "0"},
            {"foodmate.model.http.max-retries", "-1"},
            {"foodmate.model.http.retry-backoff-ms", "-1"},
            {"foodmate.model.http.circuit-failure-threshold", "0"},
            {"foodmate.model.http.circuit-open-ms", "0"}
        };
        for (String[] invalidSetting : invalidSettings) {
            MockEnvironment environment =
                    productionModelEnvironment()
                            .withProperty("foodmate.model.http.api-key", "chat-secret")
                            .withProperty(
                                    "foodmate.model.http.embedding-api-key", "embedding-secret")
                            .withProperty(invalidSetting[0], invalidSetting[1]);
            assertThrows(
                    IllegalStateException.class,
                    () -> new M03ConfigurationValidator(environment).validate());
        }
    }

    private static MockEnvironment productionModelEnvironment() {
        return productionEnvironment()
                .withProperty("foodmate.model.http.enabled", "true")
                .withProperty("foodmate.model.http.provider-code", "cloud_primary")
                .withProperty("foodmate.model.http.base-url", "https://api.example.com/v1")
                .withProperty(
                        "foodmate.model.http.embedding-base-url",
                        "https://embedding.example.com/v1");
    }

    private static MockEnvironment productionEnvironment() {
        return base("prod")
                .withProperty(
                        "spring.datasource.url", "jdbc:postgresql://db.internal:5432/foodmate")
                .withProperty("spring.datasource.username", "foodmate")
                .withProperty("spring.datasource.password", "strong-password")
                .withProperty("foodmate.security.cookie-secure", "true")
                .withProperty("foodmate.runtime.service-jwt.enabled", "false")
                .withProperty("management.endpoints.web.exposure.include", "health,info");
    }

    private static MockEnvironment base(String profile) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profile);
        return environment
                .withProperty("foodmate.security.cookie-secure", "true")
                .withProperty("foodmate.runtime.service-jwt.enabled", "true");
    }
}
