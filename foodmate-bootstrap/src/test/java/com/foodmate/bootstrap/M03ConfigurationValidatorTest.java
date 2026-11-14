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

    private static MockEnvironment base(String profile) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profile);
        return environment
                .withProperty("foodmate.security.cookie-secure", "true")
                .withProperty("foodmate.runtime.service-jwt.enabled", "true");
    }
}
