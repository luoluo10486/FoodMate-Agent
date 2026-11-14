package com.foodmate.bootstrap;

import com.foodmate.shared.security.ServiceJwt;
import jakarta.annotation.PostConstruct;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/** 强制执行生产与开发配置边界，且不记录任何密钥。 */
@Component
public final class M03ConfigurationValidator {
    private static final Set<String> RUNTIME_TRANSPORTS = Set.of("rocketmq", "http", "disabled");
    private static final Set<String> PRODUCTION_LOCAL_MODEL_HOSTS =
            Set.of("localhost", "127.0.0.1", "0.0.0.0", "::1");
    private final Environment environment;

    public M03ConfigurationValidator(Environment environment) {
        this.environment = environment;
    }

    @PostConstruct
    void validate() {
        validateRuntimeTransport();
        validateModelHttp();
        if (environment.acceptsProfiles(Profiles.of("prod"))) {
            validateJavaOnlyRuntime();
            validateDatabase(true);
            requireBoolean("foodmate.security.cookie-secure", true, "FOODMATE_COOKIE_SECURE");
            validateActuatorExposure();
            validateRuntimeKeysIfEnabled();
        } else if (environment.acceptsProfiles(Profiles.of("dev"))) {
            validateDatabase(false);
        }
    }

    private void validateJavaOnlyRuntime() {
        requireBooleanWithDefault(
                "foodmate.runtime.java.enabled", true, true, "FOODMATE_JAVA_RUNTIME_ENABLED");
        requireBooleanWithDefault(
                "foodmate.knowledge.java.enabled", true, true, "FOODMATE_KNOWLEDGE_JAVA_ENABLED");
        requireBooleanWithDefault(
                "foodmate.runtime.legacy-http.enabled",
                false,
                false,
                "FOODMATE_RUNTIME_LEGACY_HTTP_ENABLED");
    }

    private void validateRuntimeTransport() {
        String configured = environment.getProperty("foodmate.runtime.transport");
        String transport = configured == null ? "rocketmq" : configured.trim();
        if (!RUNTIME_TRANSPORTS.contains(transport)) throw invalid("runtime transport");
        if (environment.acceptsProfiles(Profiles.of("prod")) && "disabled".equals(transport)) {
            throw invalid("runtime transport disabled in production");
        }
        if ("http".equals(transport)) validateHttpRuntimeBaseUrl();
    }

    private void validateHttpRuntimeBaseUrl() {
        String configured = value("foodmate.runtime.agent-base-url");
        if (configured.isBlank()) throw invalid("runtime agent base URL");
        try {
            URI uri = URI.create(configured);
            String scheme = uri.getScheme();
            if ((!"http".equals(scheme) && !"https".equals(scheme))
                    || uri.getHost() == null
                    || uri.getUserInfo() != null) {
                throw invalid("runtime agent base URL");
            }
        } catch (IllegalArgumentException exception) {
            throw invalid("runtime agent base URL");
        }
    }

    private void validateModelHttp() {
        if (!Boolean.parseBoolean(value("foodmate.model.http.enabled"))) return;
        boolean production = environment.acceptsProfiles(Profiles.of("prod"));
        validateModelBaseUrl(
                "foodmate.model.http.base-url", value("foodmate.model.http.base-url"), production);
        String embeddingBaseUrl = value("foodmate.model.http.embedding-base-url");
        if (!embeddingBaseUrl.isBlank()) {
            validateModelBaseUrl(
                    "foodmate.model.http.embedding-base-url", embeddingBaseUrl, production);
        }
        requireNonBlank("foodmate.model.http.provider-code");
        validateOptionalLong("foodmate.model.http.request-timeout-ms", 1);
        validateOptionalInteger("foodmate.model.http.max-retries", 0);
        validateOptionalLong("foodmate.model.http.retry-backoff-ms", 0);
        validateOptionalInteger("foodmate.model.http.circuit-failure-threshold", 1);
        validateOptionalLong("foodmate.model.http.circuit-open-ms", 1);
        if (production) {
            requireNonBlank("foodmate.model.http.api-key");
            requireNonBlank("foodmate.model.http.embedding-api-key");
        }
    }

    private void validateModelBaseUrl(String property, String configured, boolean production) {
        if (configured.isBlank()) throw invalid(property);
        try {
            URI uri = URI.create(configured);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (!uri.isAbsolute()
                    || (!"http".equals(scheme) && !"https".equals(scheme))
                    || host == null
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null) {
                throw invalid(property);
            }
            if (production && isProductionLocalModelHost(host)) {
                throw invalid(property + " host");
            }
        } catch (IllegalArgumentException exception) {
            throw invalid(property);
        }
    }

    private static boolean isProductionLocalModelHost(String host) {
        String normalized = host.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return PRODUCTION_LOCAL_MODEL_HOSTS.contains(normalized);
    }

    private void validateOptionalInteger(String property, int minimum) {
        String configured = value(property);
        if (configured.isBlank()) return;
        try {
            if (Integer.parseInt(configured) < minimum) throw invalid(property);
        } catch (NumberFormatException exception) {
            throw invalid(property);
        }
    }

    private void validateOptionalLong(String property, long minimum) {
        String configured = value(property);
        if (configured.isBlank()) return;
        try {
            if (Long.parseLong(configured) < minimum) throw invalid(property);
        } catch (NumberFormatException exception) {
            throw invalid(property);
        }
    }

    private void validateDatabase(boolean production) {
        String url = value("spring.datasource.url");
        String username = value("spring.datasource.username");
        String password = value("spring.datasource.password");
        if (url.isBlank() || username.isBlank() || password.isBlank()) {
            throw invalid("database configuration");
        }
        if (production) {
            String lowerUrl = url.toLowerCase(Locale.ROOT);
            if (lowerUrl.contains("localhost")
                    || lowerUrl.contains("127.0.0.1")
                    || lowerUrl.contains("socketfactory")) {
                throw invalid("database host");
            }
            if ("postgres".equalsIgnoreCase(username) && "postgres".equalsIgnoreCase(password)) {
                throw invalid("database default credentials");
            }
        }
    }

    private void validateActuatorExposure() {
        String exposure = value("management.endpoints.web.exposure.include");
        for (String endpoint : exposure.split(",")) {
            if ("*".equals(endpoint.trim())) throw invalid("management endpoint exposure");
        }
    }

    private void validateRuntimeKeysIfEnabled() {
        if (!Boolean.parseBoolean(value("foodmate.runtime.service-jwt.enabled"))) return;
        requireNonBlank("foodmate.runtime.service-jwt.java-private-key");
        requireNonBlank("foodmate.runtime.service-jwt.java-kid");
        parsePrivateKey(value("foodmate.runtime.service-jwt.java-private-key"));
        parseKeyRing(
                "foodmate.runtime.service-jwt.java-public-keys",
                "foodmate.runtime.service-jwt.java-kid",
                "foodmate.runtime.service-jwt.java-public-key");
    }

    private void requireBoolean(String property, boolean expected, String label) {
        if (Boolean.parseBoolean(value(property)) != expected) throw invalid(label);
    }

    private void requireBooleanWithDefault(
            String property, boolean expected, boolean defaultValue, String label) {
        String configured = environment.getProperty(property);
        if (configured == null || configured.isBlank()) {
            if (defaultValue != expected) throw invalid(label);
            return;
        }
        String normalized = configured.trim();
        if (!"true".equalsIgnoreCase(normalized) && !"false".equalsIgnoreCase(normalized)) {
            throw invalid(label);
        }
        if (Boolean.parseBoolean(normalized) != expected) throw invalid(label);
    }

    private void requireNonBlank(String property) {
        if (value(property).isBlank()) throw invalid(property);
    }

    private void parseKeyRing(
            String ringProperty, String legacyKidProperty, String legacyKeyProperty) {
        String ring = value(ringProperty);
        String legacyKey = value(legacyKeyProperty);
        if (ring.isBlank() && legacyKey.isBlank()) throw invalid(ringProperty);
        try {
            var keys = ServiceJwt.parsePublicKeyRing(ring, value(legacyKidProperty), legacyKey);
            if (keys.isEmpty()) throw invalid(ringProperty);
            if (!ring.isBlank() && !keys.containsExact(value(legacyKidProperty))) {
                throw invalid("runtime current public key is missing from key ring");
            }
            keys.forEachKey(M03ConfigurationValidator::parsePublicKey);
        } catch (IllegalArgumentException exception) {
            throw invalid("runtime public key ring format");
        }
    }

    private String value(String property) {
        String value = environment.getProperty(property);
        return value == null ? "" : value.trim();
    }

    private static void parsePrivateKey(String value) {
        try {
            KeyFactory.getInstance("Ed25519")
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(value)));
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw invalid("runtime private key format");
        }
    }

    private static void parsePublicKey(String value) {
        try {
            KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(value)));
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw invalid("runtime public key format");
        }
    }

    private static IllegalStateException invalid(String category) {
        return new IllegalStateException("M0-3 configuration invalid: " + category);
    }
}
