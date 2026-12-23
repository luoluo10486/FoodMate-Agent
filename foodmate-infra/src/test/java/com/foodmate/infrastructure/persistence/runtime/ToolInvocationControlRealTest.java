package com.foodmate.infrastructure.persistence.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.foodmate.application.runtime.port.out.ToolInvocationControlPort.Completion;
import com.foodmate.application.runtime.port.out.ToolInvocationControlPort.Fence;
import com.foodmate.application.runtime.port.out.ToolInvocationControlPort.Kind;
import com.foodmate.infrastructure.persistence.runtime.adapter.ToolInvocationControlPortAdapter;
import java.sql.DriverManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** 验证工具和 SQL 结果分别写入各自的 PostgreSQL 表。 */
@Testcontainers
@EnabledIfSystemProperty(named = "docker.available", matches = "true")
class ToolInvocationControlRealTest {
    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void completesToolAndSqlWithoutLosingTheirFence() throws Exception {
        try (var connection =
                        DriverManager.getConnection(
                                postgres.getJdbcUrl(),
                                postgres.getUsername(),
                                postgres.getPassword());
                var statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TEMP TABLE agent_runs (
                        agent_run_id bigint, admission_state text, status text,
                        admission_epoch bigint, cancellation_epoch bigint, active_dispatch_id bigint);
                    CREATE TEMP TABLE agent_run_dispatches (
                        agent_run_dispatch_id bigint, dispatch_arbitration_state text, fencing_token text);
                    CREATE TEMP TABLE tool_calls (
                        tool_call_id bigint, agent_run_id bigint, status text, execution_state text,
                        result_status text, result_hash text, result_json jsonb, error_code text,
                        latency_ms bigint, trace_id text, owner_token text, lease_until timestamptz,
                        updated_at timestamptz, admission_epoch bigint, cancellation_epoch bigint,
                        dispatch_fencing_token text);
                    CREATE TEMP TABLE sql_query_audits (
                        sql_audit_id bigint, agent_run_id bigint, status text, execution_state text,
                        result_status text, result_hash text, result_json jsonb, reject_reason text,
                        row_count integer, latency_ms bigint, trace_id text, owner_token text,
                        lease_until timestamptz, updated_at timestamptz, admission_epoch bigint,
                        cancellation_epoch bigint, dispatch_fencing_token text);
                    INSERT INTO agent_runs VALUES (7, 'open', 'executing', 1, 2, 3);
                    INSERT INTO agent_run_dispatches VALUES (3, 'active', 'fence');
                    INSERT INTO tool_calls
                        (tool_call_id, agent_run_id, execution_state, owner_token,
                         admission_epoch, cancellation_epoch, dispatch_fencing_token)
                        VALUES (4, 7, 'leased', 'owner', 1, 2, 'fence');
                    INSERT INTO sql_query_audits
                        (sql_audit_id, agent_run_id, execution_state, owner_token,
                         admission_epoch, cancellation_epoch, dispatch_fencing_token)
                        VALUES (5, 7, 'leased', 'owner', 1, 2, 'fence');
                    """);
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            var adapter = new ToolInvocationControlPortAdapter(jdbc, () -> 99L);
            var fence = new Fence(1, 2, "dispatch", "fence");
            adapter.complete(
                    new Completion(
                            Kind.TOOL, 4, 7, "owner", fence, "succeeded", null, "{}", "h", 2, "t"));
            adapter.complete(
                    new Completion(
                            Kind.SQL, 5, 7, "owner", fence, "succeeded", null, "{}", "h", 2, "t"));
            assertEquals(
                    "succeeded",
                    jdbc.queryForObject("SELECT execution_state FROM tool_calls", String.class));
            assertNull(jdbc.queryForObject("SELECT owner_token FROM tool_calls", String.class));
            assertEquals(
                    "succeeded",
                    jdbc.queryForObject(
                            "SELECT execution_state FROM sql_query_audits", String.class));
            assertEquals(
                    2,
                    jdbc.queryForObject("SELECT row_count FROM sql_query_audits", Integer.class));
        }
    }
}
