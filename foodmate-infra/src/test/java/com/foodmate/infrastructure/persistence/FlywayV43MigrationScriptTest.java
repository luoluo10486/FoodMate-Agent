package com.foodmate.infrastructure.persistence;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** 校验 Java-only Runtime 的 RocketMQ Outbox 缺省传输迁移及其只读配套文件。 */
class FlywayV43MigrationScriptTest {
    private static final Path ROOT = Path.of("..", "script", "sql", "FoodMate");

    @Test
    void migrationChangesOnlyTheOutboxTransportDefault() throws Exception {
        String migration =
                Files.readString(
                        ROOT.resolve("migration/V43__m1_4_rocketmq_transport_default.sql"));

        assertTrue(migration.contains("ALTER COLUMN transport SET DEFAULT 'rocketmq'"));
        assertTrue(migration.contains("Java Runtime 为 rocketmq"));
        assertFalse(migration.matches("(?is).*\\b(TRUNCATE|DELETE\\s+FROM|DROP\\s+TABLE)\\b.*"));
    }

    @Test
    void companionFilesAreReadOnly() throws Exception {
        String validation =
                Files.readString(
                        ROOT.resolve(
                                "validation/V43__m1_4_rocketmq_transport_default_validation.sql"));
        String rollback =
                Files.readString(
                        ROOT.resolve("rollback/R43__m1_4_rocketmq_transport_default_precheck.sql"));

        assertTrue(validation.contains("column_default"));
        assertTrue(validation.contains("invalid_transport_rows"));
        assertTrue(rollback.contains("pending_rocketmq_rows"));
        assertFalse(
                rollback.matches(
                        "(?is).*\\b(TRUNCATE|DELETE\\s+FROM|DROP\\s+TABLE|ALTER\\s+TABLE)\\b.*"));
    }
}
