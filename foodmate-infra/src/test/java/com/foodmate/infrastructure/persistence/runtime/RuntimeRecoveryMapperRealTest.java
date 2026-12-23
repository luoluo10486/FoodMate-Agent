package com.foodmate.infrastructure.persistence.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** 使用真实 PostgreSQL 验证恢复查询的构造参数映射。 */
@Testcontainers
@EnabledIfSystemProperty(named = "docker.available", matches = "true")
class RuntimeRecoveryMapperRealTest {
    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void mapsPayloadAndRetryBudgetFromLockedRun() throws Exception {
        try (var connection =
                        DriverManager.getConnection(
                                postgres.getJdbcUrl(),
                                postgres.getUsername(),
                                postgres.getPassword());
                var statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TEMP TABLE agent_runs (
                        agent_run_id bigint, status text, session_id bigint, active_dispatch_id bigint,
                        created_by bigint, is_deleted boolean);
                    CREATE TEMP TABLE sessions (session_id bigint, user_id bigint, is_deleted boolean);
                    CREATE TEMP TABLE agent_run_dispatches (
                        agent_run_dispatch_id bigint, dispatch_id text, attempt integer,
                        active_epoch bigint, deadline_at timestamptz);
                    CREATE TEMP TABLE runtime_dispatch_outbox (
                        agent_run_dispatch_id bigint, payload_json jsonb);
                    CREATE TEMP TABLE agent_run_budget_snapshots (
                        agent_run_id bigint, revision integer, max_step_retries integer);
                    CREATE TEMP TABLE runtime_event_inbox_v2 (
                        agent_run_id bigint, dispatch_id text, event_type text,
                        payload_json jsonb, event_seq bigint);
                    CREATE TEMP TABLE runtime_tool_proposal_inbox (
                        proposal_id text, request_hash text, status text,
                        payload_json jsonb, result_json jsonb, completed_at timestamptz);
                    INSERT INTO agent_runs VALUES (7, 'waiting_user', 8, 9, 10, false);
                    INSERT INTO sessions VALUES (8, 10, false);
                    INSERT INTO agent_run_dispatches VALUES
                        (9, 'dispatch-1', 2, 3, '2026-01-02T03:04:05Z');
                    INSERT INTO runtime_dispatch_outbox VALUES (9, '{"run_id":"7"}');
                    INSERT INTO agent_run_budget_snapshots VALUES (7, 5, 4);
                    INSERT INTO runtime_event_inbox_v2 VALUES
                        (7, 'dispatch-1', 'run.failed', '{"retryable":true}', 1);
                    INSERT INTO runtime_tool_proposal_inbox
                        (proposal_id, request_hash, status, payload_json, result_json) VALUES (
                        'proposal-1', 'hash-1', 'completed',
                        '{"run_id":"7","schema_version":"v1","proposal_type":"tool",
                          "tool_name":"food_log_writer","input":{"meal_type":"breakfast","items":[]},
                          "payload":{"invocation_id":"inv-1"}}',
                        '{"status":"confirmation_required","confirmation_ref":"42",
                          "rows":[{"nutrition_preview_key":"preview-42"}]}');
                    """);

            var dataSource =
                    new UnpooledDataSource(
                            "org.postgresql.Driver",
                            postgres.getJdbcUrl(),
                            postgres.getUsername(),
                            postgres.getPassword());
            var configuration =
                    new Configuration(
                            new Environment("test", new JdbcTransactionFactory(), dataSource));
            configuration.addMapper(RuntimeRecoveryMapper.class);
            var factory = new SqlSessionFactoryBuilder().build(configuration);
            try (var session = factory.openSession(connection)) {
                var mapper = session.getMapper(RuntimeRecoveryMapper.class);
                var run = mapper.lockRun(7, 10);
                assertEquals("waiting_user", run.status());
                assertEquals(8, run.sessionId());
                assertEquals(9, run.dispatchRowId());
                assertEquals("dispatch-1", run.previousDispatchId());
                assertEquals(2, run.previousAttempt());
                assertEquals(3, run.previousEpoch());
                assertEquals(Instant.parse("2026-01-02T03:04:05Z"), run.deadline());
                assertEquals(5, run.budgetRevision());
                assertTrue(run.payload().contains("\"run_id\""));
                assertTrue(run.retryableFailure());
                assertEquals(4, run.maxStepRetries());
                var proposals = mapper.confirmedProposalPayloads(7, List.of("42"));
                assertEquals(1, proposals.size());
                var proposal = new ObjectMapper().readTree(proposals.getFirst());
                assertEquals("42", proposal.path("confirmation_ref").asText());
                assertFalse(proposal.path("input").has("nutrition_preview_key"));
            }
        }
    }
}
