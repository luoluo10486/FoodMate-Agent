package com.foodmate.infrastructure.persistence;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** 校验 Tool/SQL invocation 控制迁移只增加幂等和 lease 事实，不删除历史数据。 */
class FlywayV41MigrationScriptTest {
    private static final Path ROOT = Path.of("..", "script", "sql", "FoodMate");

    @Test
    void migrationAddsInvocationFencingAndUniqueKeys() throws Exception {
        String migration =
                Files.readString(
                        ROOT.resolve("migration/V41__m2_2_tool_sql_invocation_control.sql"));

        assertTrue(migration.contains("invocation_id"));
        assertTrue(migration.contains("request_hash"));
        assertTrue(migration.contains("execution_state"));
        assertTrue(migration.contains("owner_token"));
        assertTrue(migration.contains("admission_epoch"));
        assertTrue(migration.contains("dispatch_fencing_token"));
        assertTrue(migration.contains("uk_tool_calls_run_invocation"));
        assertTrue(migration.contains("uk_sql_query_audits_run_idempotency"));
        assertFalse(migration.matches("(?is).*\\b(TRUNCATE|DELETE\\s+FROM|DROP\\s+TABLE)\\b.*"));
    }

    @Test
    void companionFilesAreReadOnly() throws Exception {
        String validation =
                Files.readString(
                        ROOT.resolve(
                                "validation/V41__m2_2_tool_sql_invocation_control_validation.sql"));
        String rollback =
                Files.readString(
                        ROOT.resolve(
                                "rollback/R41__m2_2_tool_sql_invocation_control_precheck.sql"));

        assertTrue(validation.contains("uk_tool_calls_run_invocation"));
        assertTrue(validation.contains("chk_sql_query_audits_invocation_lease"));
        assertTrue(rollback.contains("leased_count"));
        assertFalse(rollback.matches("(?is).*\\b(TRUNCATE|DELETE\\s+FROM|DROP\\s+TABLE)\\b.*"));
    }
}
