package com.foodmate.bootstrap.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.foodmate.application.account.service.UserAccountService;
import com.foodmate.application.runtime.port.out.CancellationRepository.PendingCancellation;
import com.foodmate.application.runtime.port.out.RuntimeClientPort;
import com.foodmate.application.runtime.service.AgentRunCommandService;
import com.foodmate.application.runtime.service.RuntimeCancellationService;
import com.foodmate.infrastructure.persistence.runtime.CancellationMapper;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

/** M1-3：验证取消请求的绝对 deadline 在真实 PostgreSQL 中落库并驱动过期对账。 */
@SpringBootTest(
        properties = {
            "foodmate.runtime.transport=disabled",
            "foodmate.runtime.admission.enabled=false",
            "foodmate.runtime.cancel-poll-ms=3600000",
            "foodmate.runtime.admission.reconcile-ms=3600000",
            "foodmate.runtime.dispatch-poll-ms=3600000",
            "foodmate.runtime.dlq-reconcile-ms=3600000",
            "FOODMATE_AGENT_CANCEL_DEADLINE_SECONDS=17"
        })
@ActiveProfiles("local")
@Import(M14CancellationDeadlineE2ETest.RuntimeTestConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIfSystemProperty(named = "foodmate.local-e2e", matches = "true")
class M14CancellationDeadlineE2ETest {
    @Autowired UserAccountService accounts;
    @Autowired AgentRunCommandService runs;
    @Autowired RuntimeCancellationService cancellations;
    @Autowired CancellationMapper cancellationMapper;
    @Autowired JdbcTemplate jdbc;

    private long userId;
    private long sessionId;
    private long runId;

    @AfterEach
    void cleanTemporaryFacts() {
        if (runId > 0) {
            // 先移除 Run 的所有子事实，再解除 agent_runs 对 dispatch/message 的反向引用。
            deleteRunRows("agent_feedback");
            deleteRunRows("agent_run_tool_skips");
            deleteRunRows("agent_run_sse_outbox");
            deleteRunRows("agent_run_cancellations");
            deleteRunRows("runtime_error_inbox");
            deleteRunRows("runtime_event_inbox_v2");
            deleteRunRows("runtime_event_rejections");
            deleteRunRows("runtime_dispatch_outbox");
            deleteRunRows("agent_run_budget_extensions");
            deleteRunRows("agent_run_budget_snapshots");
            deleteRunRows("tool_calls");
            deleteRunRows("sql_query_audits");
            deleteRunRows("analysis_reports");
            deleteRunRows("approval_requests");
            jdbc.update(
                    "UPDATE agent_runs SET active_dispatch_id=NULL,user_message_id=NULL,parent_run_id=NULL,superseded_by_run_id=NULL WHERE agent_run_id=?",
                    runId);
            jdbc.update("UPDATE messages SET agent_run_id=NULL WHERE agent_run_id=?", runId);
            jdbc.update("DELETE FROM agent_run_dispatches WHERE agent_run_id=?", runId);
            jdbc.update("DELETE FROM messages WHERE session_id=?", sessionId);
            jdbc.update("DELETE FROM agent_runs WHERE agent_run_id=?", runId);
        }
        if (sessionId > 0) jdbc.update("DELETE FROM sessions WHERE session_id=?", sessionId);
        if (userId > 0) {
            jdbc.update("DELETE FROM operation_audits WHERE operator_id=?", userId);
            jdbc.update("DELETE FROM user_auth_sessions WHERE user_id=?", userId);
            jdbc.update("DELETE FROM auth_refresh_tokens WHERE user_id=?", userId);
            jdbc.update("DELETE FROM user_profiles WHERE user_id=?", userId);
            jdbc.update("DELETE FROM users WHERE user_id=?", userId);
        }
    }

    @Test
    void persistedDeadlineIsUsedByRealCancellationMapper() {
        String username = "m14cancel_" + UUID.randomUUID().toString().replace("-", "");
        userId =
                accounts.register(username, username + "@example.com", "password123", "M14 Cancel")
                        .userId();
        sessionId = accounts.createSession(userId, "m14 cancellation", "agent").sessionId();
        AgentRunCommandService.RunCreation creation =
                runs.createUserMessageRunDetails(userId, sessionId, "1 + 1", "trace-m14-cancel");
        runId = Long.parseLong(creation.runId());

        RuntimeCancellationService.CancelResult result =
                cancellations.request(userId, creation.runId(), "user_requested");

        assertEquals("requested", result.status());
        assertFalse(result.terminal());
        assertEquals(
                17,
                jdbc.queryForObject(
                        "SELECT EXTRACT(EPOCH FROM (deadline_at - requested_at))::integer FROM agent_run_cancellations WHERE agent_run_id=?",
                        Integer.class,
                        runId));
        long cancellationId =
                jdbc.queryForObject(
                        "SELECT cancellation_id FROM agent_run_cancellations WHERE agent_run_id=?",
                        Long.class,
                        runId);

        jdbc.update(
                "UPDATE agent_run_cancellations SET deadline_at=CURRENT_TIMESTAMP-INTERVAL '1 second' WHERE cancellation_id=?",
                cancellationId);
        List<PendingCancellation> expired = cancellationMapper.findDrainExpired(10);

        assertTrue(
                expired.stream().anyMatch(row -> row.id() == cancellationId),
                "按持久化 deadline 过期的取消请求必须进入 drain 查询");
    }

    private void deleteRunRows(String table) {
        jdbc.update("DELETE FROM " + table + " WHERE agent_run_id=?", runId);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RuntimeTestConfiguration {
        @Bean
        RuntimeClientPort testRuntimeClient() {
            return new RuntimeClientPort() {
                @Override
                public Response dispatch(com.foodmate.shared.runtime.V1RunCommand command) {
                    return new Response(202, "{}", "test-dispatch");
                }

                @Override
                public Response cancel(com.foodmate.shared.runtime.V1CancelCommand command) {
                    return new Response(202, "{}", "test-cancel");
                }

                @Override
                public Response skip(com.foodmate.shared.runtime.V1SkipCommand command) {
                    return new Response(202, "{}", "test-skip");
                }
            };
        }
    }
}
