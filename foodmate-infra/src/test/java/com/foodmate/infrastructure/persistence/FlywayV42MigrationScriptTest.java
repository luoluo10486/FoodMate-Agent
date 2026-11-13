package com.foodmate.infrastructure.persistence;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** 校验取消 deadline 迁移只追加持久化事实，并提供只读配套检查。 */
class FlywayV42MigrationScriptTest {
    private static final Path ROOT = Path.of("..", "script", "sql", "FoodMate");

    @Test
    void migrationAddsAndBackfillsCancellationDeadline() throws Exception {
        String migration =
                Files.readString(ROOT.resolve("migration/V42__m1_3_cancel_deadline.sql"));

        assertTrue(migration.contains("deadline_at TIMESTAMPTZ"));
        assertTrue(migration.contains("requested_at + INTERVAL '30 seconds'"));
        assertTrue(migration.contains("ALTER COLUMN deadline_at SET NOT NULL"));
        assertTrue(migration.contains("idx_agent_run_cancellations_status_deadline"));
        assertTrue(migration.contains("取消请求等待 Runtime 收敛的绝对截止时间"));
        assertFalse(migration.matches("(?is).*\\b(TRUNCATE|DELETE\\s+FROM|DROP\\s+TABLE)\\b.*"));
    }

    @Test
    void companionFilesAreReadOnly() throws Exception {
        String validation =
                Files.readString(
                        ROOT.resolve("validation/V42__m1_3_cancel_deadline_validation.sql"));
        String rollback =
                Files.readString(ROOT.resolve("rollback/R42__m1_3_cancel_deadline_precheck.sql"));

        assertTrue(validation.contains("invalid_deadline_rows"));
        assertTrue(rollback.contains("active_cancellation_rows"));
        assertFalse(rollback.matches("(?is).*\\b(TRUNCATE|DELETE\\s+FROM|DROP\\s+TABLE)\\b.*"));
    }
}
