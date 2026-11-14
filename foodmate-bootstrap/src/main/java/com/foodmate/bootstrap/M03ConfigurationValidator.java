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
    private final Environment environment;

    public M03ConfigurationValidator(Environment environment) {
        this.environment = environment;
    }

    @PostConstruct
    void validate() {
        validateRuntimeTransport();
        if (environment.acceptsProfiles(Profiles.of("prod"))) {
            validateDatabase(true);
            requireBoolean("foodmate.security.cookie-secure", true, "FOODMATE_COOKIE_SECURE");
            validateActuatorExposure();
            validateRuntimeKeysIfEnabled();
        } else if (environment.acceptsProfiles(Profiles.of("dev"))) {
            validateDatabase(false);
        }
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
