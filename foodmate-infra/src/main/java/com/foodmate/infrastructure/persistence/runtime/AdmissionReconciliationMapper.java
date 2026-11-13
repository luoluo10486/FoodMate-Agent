package com.foodmate.infrastructure.persistence.runtime;

import com.foodmate.application.runtime.port.out.AdmissionReconciliationRepository.RunRef;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AdmissionReconciliationMapper {
    @Select(
            "SELECT CAST(r.agent_run_id AS VARCHAR) FROM agent_runs r "
                    + "JOIN agent_run_dispatches d ON d.agent_run_id=r.agent_run_id "
                    + "WHERE r.is_deleted=FALSE AND d.dispatch_arbitration_state='active' "
                    + "AND r.status NOT IN ('completed','failed','cancelled','superseded') "
                    + "GROUP BY r.agent_run_id ORDER BY r.agent_run_id")
    List<String> findActiveAdmissionRunIds();

    @Select(
            "SELECT agent_run_id,run_id FROM runtime_dispatch_outbox WHERE status='queued' AND queued_at<=CURRENT_TIMESTAMP-(#{timeoutSeconds}*INTERVAL '1 second') ORDER BY queued_at LIMIT #{limit}")
    List<RunRef> findQueueExpired(
            @Param("timeoutSeconds") int timeoutSeconds, @Param("limit") int limit);

    @Select(
            "SELECT agent_run_id,run_id FROM runtime_dispatch_outbox WHERE status='queued' ORDER BY queued_at LIMIT #{limit}")
    List<RunRef> findQueued(@Param("limit") int limit);

    @Select(
            "SELECT d.agent_run_id,CAST(d.agent_run_id AS VARCHAR) AS run_id FROM agent_run_dispatches d JOIN agent_runs r ON r.agent_run_id=d.agent_run_id WHERE d.dispatch_arbitration_state='active' AND d.deadline_at<=CURRENT_TIMESTAMP AND r.status NOT IN ('completed','failed','cancelled','superseded','waiting_user') ORDER BY d.deadline_at LIMIT #{limit}")
    List<RunRef> findExecutionExpired(int limit);

    @Select(
            """
            WITH latest_waiting_event AS (
                SELECT DISTINCT ON (agent_run_id, dispatch_id)
                       agent_run_id, dispatch_id, attempt, occurred_at
                FROM runtime_event_inbox_v2
                WHERE event_type IN ('run.clarification_requested', 'run.task_waiting_confirmation')
                ORDER BY agent_run_id, dispatch_id, event_seq DESC
            )
            SELECT d.agent_run_id,CAST(d.agent_run_id AS VARCHAR) AS run_id
            FROM agent_runs r
            JOIN agent_run_dispatches d
              ON d.agent_run_dispatch_id=r.active_dispatch_id
             AND d.dispatch_arbitration_state='active'
            JOIN latest_waiting_event e
              ON e.agent_run_id=d.agent_run_id
             AND e.dispatch_id=d.dispatch_id
             AND e.attempt=d.attempt
            JOIN LATERAL (
                SELECT b.waiting_user_timeout_seconds
                FROM agent_run_budget_snapshots b
                WHERE b.agent_run_id=r.agent_run_id
                ORDER BY b.revision DESC
                LIMIT 1
            ) budget ON TRUE
            WHERE r.status='waiting_user'
              AND e.occurred_at <= CURRENT_TIMESTAMP
                  - (budget.waiting_user_timeout_seconds * INTERVAL '1 second')
            ORDER BY e.occurred_at
            LIMIT #{limit}
            """)
    List<RunRef> findWaitingUserExpired(int limit);

    @Update(
            "UPDATE agent_runs SET status='failed',error_code=#{code},result_json=CAST(#{resultJson} AS jsonb),updated_at=CURRENT_TIMESTAMP WHERE agent_run_id=#{agentRunId} AND status NOT IN ('completed','failed','cancelled','superseded')")
    int failRun(
            @Param("agentRunId") long agentRunId,
            @Param("code") String code,
            @Param("resultJson") String resultJson);

    @Update(
            "UPDATE agent_run_dispatches SET dispatch_arbitration_state='expired',status='expired',finished_at=COALESCE(finished_at,CURRENT_TIMESTAMP),updated_at=CURRENT_TIMESTAMP WHERE agent_run_id=#{agentRunId} AND dispatch_arbitration_state='active'")
    int expireDispatches(long agentRunId);

    @Update(
            "UPDATE runtime_dispatch_outbox SET status=CASE WHEN status='queued' THEN 'failed' ELSE 'expired' END,owner_token=NULL,lease_until=NULL,last_error=#{code},updated_at=CURRENT_TIMESTAMP WHERE agent_run_id=#{agentRunId} AND status IN ('queued','pending','leased')")
    int failOutboxes(@Param("agentRunId") long agentRunId, @Param("code") String code);

    @Select(
            "SELECT sse_last_stream_seq+1 FROM agent_runs WHERE agent_run_id=#{agentRunId} FOR UPDATE")
    Long nextSseSequence(long agentRunId);

    @Insert(
            "INSERT INTO agent_run_sse_outbox(agent_run_sse_outbox_id,agent_run_id,sse_event_id,stream_seq,source_event_key,event_type,payload_json) VALUES (#{eventId},#{agentRunId},#{sseEventId},#{sequence},#{sourceKey},'run.failed',CAST(#{payload} AS jsonb))")
    void insertFailedEvent(
            @Param("eventId") long eventId,
            @Param("agentRunId") long agentRunId,
            @Param("sseEventId") String sseEventId,
            @Param("sequence") long sequence,
            @Param("sourceKey") String sourceKey,
            @Param("payload") String payload);

    @Update(
            "UPDATE agent_runs SET sse_last_stream_seq=#{sequence} WHERE agent_run_id=#{agentRunId}")
    void updateSseSequence(@Param("agentRunId") long agentRunId, @Param("sequence") long sequence);

    @Update(
            "<script>UPDATE runtime_dispatch_outbox SET status='pending',queued_at=NULL,next_attempt_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP WHERE run_id IN <foreach collection='runIds' item='runId' open='(' separator=',' close=')'>#{runId}</foreach> AND status='queued'</script>")
    void promoteOutboxes(@Param("runIds") List<String> runIds);
}
