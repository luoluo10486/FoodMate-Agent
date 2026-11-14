package com.foodmate.infrastructure.persistence;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** 校验 Java-only Runtime 表注释迁移只改元数据，并提供只读配套检查。 */
class FlywayV44MigrationScriptTest {
    private static final Path ROOT = Path.of("..", "script", "sql", "FoodMate");

    @Test
    void migrationAlignsRuntimeCommentsWithoutChangingData() throws Exception {
        String migration =
                Files.readString(
                        ROOT.resolve("migration/V44__m1_4_java_runtime_schema_comments.sql"));

        assertTrue(migration.contains("COMMENT ON TABLE runtime_runs"));
        assertTrue(migration.contains("Java Agent Runtime"));
        assertTrue(migration.contains("COMMENT ON TABLE knowledge_index_outbox"));
        assertTrue(migration.contains("Atomic Java Runtime"));
        assertFalse(
                migration.matches(
                        "(?is).*\\b(TRUNCATE|DELETE\\s+FROM|DROP\\s+TABLE|ALTER\\s+TABLE)\\b.*"));
    }

    @Test
    void companionFilesAreReadOnlyAndCheckLegacyComments() throws Exception {
        String validation =
                Files.readString(
                        ROOT.resolve(
                                "validation/V44__m1_4_java_runtime_schema_comments_validation.sql"));
        String rollback =
                Files.readString(
                        ROOT.resolve(
                                "rollback/R44__m1_4_java_runtime_schema_comments_precheck.sql"));

        assertTrue(validation.contains("invalid_java_runtime_comments"));
        assertTrue(validation.contains("python"));
        assertTrue(rollback.contains("legacy_runtime_comment_rows"));
        assertFalse(
                rollback.matches(
                        "(?is).*\\b(TRUNCATE|DELETE\\s+FROM|DROP\\s+TABLE|ALTER\\s+TABLE|COMMENT\\s+ON)\\b.*"));
    }
}
