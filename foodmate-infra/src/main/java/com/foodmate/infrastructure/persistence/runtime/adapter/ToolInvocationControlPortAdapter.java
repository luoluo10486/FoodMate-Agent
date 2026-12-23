package com.foodmate.infrastructure.persistence.runtime.adapter;

import com.foodmate.application.runtime.port.out.ToolInvocationControlPort;
import com.foodmate.application.runtime.port.out.ToolInvocationControlPort.Claim;
import com.foodmate.application.runtime.port.out.ToolInvocationControlPort.Completion;
import com.foodmate.application.runtime.port.out.ToolInvocationControlPort.Fence;
import com.foodmate.application.runtime.port.out.ToolInvocationControlPort.Invocation;
import com.foodmate.shared.id.IdGenerator;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** PostgreSQL invocation 控制面：Run 行锁、唯一幂等键和单执行者 lease 均在数据库内裁决。 */
@Repository
@Profile({"local", "prod"})
public class ToolInvocationControlPortAdapter implements ToolInvocationControlPort {
    private static final String TOOL_TABLE = "tool_calls";
    private static final String SQL_TABLE = "sql_query_audits";

    private final JdbcTemplate jdbc;
    private final IdGenerator ids;

    public ToolInvocationControlPortAdapter(JdbcTemplate jdbc, IdGenerator ids) {
        this.jdbc = jdbc;
        this.ids = ids;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Claim claim(Invocation invocation) {
        RunSnapshot run = lockRun(invocation.runId());
        if (run == null) return Claim.rejected(Decision.CANCELLED, "RUN_NOT_FOUND", "Run 不存在");

        Fence fence = resolveFence(run, invocation);
        Existing existing = findExisting(invocation);
        if (existing != null) {
            if (!invocation.requestHash().equals(existing.requestHash()))
                return Claim.rejected(
                        Decision.CONFLICT,
                        invocation.kind() == Kind.SQL
                                ? "SQL_IDEMPOTENCY_CONFLICT"
                                : "TOOL_IDEMPOTENCY_CONFLICT",
                        "同一 invocation 的 request hash 不一致");
            if (isTerminal(existing.executionState()))
                return Claim.replay(
                        existing.recordId(), fence, existing.resultJson(), existing.resultStatus());
            if (existing.executionState().equals("leased") && !leaseExpired(existing.leaseUntil()))
                return Claim.rejected(Decision.BUSY, "RUNTIME_UNAVAILABLE", "invocation 正在执行");
            if (existing.executionState().equals("leased")
                    && !(invocation.retryable() && invocation.idempotent()))
                return Claim.rejected(Decision.BUSY, "RUNTIME_UNAVAILABLE", "不可接管非幂等 lease");
            if (!runAdmits(run, fence, invocation))
                return Claim.rejected(Decision.CANCELLED, "RUN_CANCELLED", "Run fence 已失效");
            String owner = ownerToken();
            if (claimLease(invocation.kind(), existing.recordId(), owner, leaseUntil(invocation))
                    != 1)
                return Claim.rejected(Decision.BUSY, "RUNTIME_UNAVAILABLE", "invocation 领取竞争失败");
            return Claim.claimed(existing.recordId(), owner, fence);
        }

        if (!runAdmits(run, fence, invocation))
            return Claim.rejected(Decision.CANCELLED, "RUN_CANCELLED", "Run 不允许创建 invocation");
        long recordId = ids.nextId();
        insertPending(invocation, run, fence, recordId);
        String owner = ownerToken();
        if (claimLease(invocation.kind(), recordId, owner, leaseUntil(invocation)) != 1)
            throw new IllegalStateException("新建 invocation 后无法领取 lease");
        return Claim.claimed(recordId, owner, fence);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Completion complete(Completion completion) {
        String table = table(completion.kind());
        String status = persistedStatus(completion.kind(), completion.status());
        String executionState = executionState(completion.status());
        String errorColumn = completion.kind() == Kind.TOOL ? "error_code" : "reject_reason";
        // 只有 SQL 审计表保存行数，普通工具调用表没有该列。
        String rowCountUpdate = completion.kind() == Kind.SQL ? ",row_count=?" : "";
        List<Object> parameters = new ArrayList<>();
        parameters.add(status);
        parameters.add(executionState);
        parameters.add(completion.status());
        parameters.add(completion.resultHash());
        parameters.add(completion.resultJson());
        if (completion.kind() == Kind.SQL) parameters.add(completion.rowCount());
        parameters.add(completion.errorCode());
        parameters.add(completion.traceId());
        parameters.add(completion.recordId());
        parameters.add(completion.ownerToken());
        int updated =
                jdbc.update(
                        "UPDATE "
                                + table
                                + " t SET status=?,execution_state=?,result_status=?,result_hash=?,result_json=CAST(? AS jsonb)"
                                + rowCountUpdate
                                + ","
                                + errorColumn
                                + "=?,latency_ms=COALESCE(latency_ms,0),trace_id=?,owner_token=NULL,lease_until=NULL,updated_at=CURRENT_TIMESTAMP "
                                + "WHERE t."
                                + idColumn(completion.kind())
                                + "=? AND t.owner_token=? AND t.execution_state='leased' "
                                + "AND EXISTS (SELECT 1 FROM agent_runs r WHERE r.agent_run_id=t.agent_run_id AND r.admission_state='open' AND r.status NOT IN ('completed','failed','cancelled','superseded') AND r.admission_epoch=t.admission_epoch AND r.cancellation_epoch=t.cancellation_epoch AND (t.dispatch_fencing_token IS NULL OR EXISTS (SELECT 1 FROM agent_run_dispatches d WHERE d.agent_run_dispatch_id=r.active_dispatch_id AND d.dispatch_arbitration_state='active' AND d.fencing_token=t.dispatch_fencing_token)))",
                        parameters.toArray());
        if (updated == 1) return completion;

        int cancelled =
                jdbc.update(
                        "UPDATE "
                                + table
                                + " SET status='cancelled',execution_state='cancelled',result_status='cancelled',"
                                + errorColumn
                                + "='RUN_CANCELLED',owner_token=NULL,lease_until=NULL,updated_at=CURRENT_TIMESTAMP WHERE "
                                + idColumn(completion.kind())
                                + "=? AND owner_token=? AND execution_state='leased'",
                        completion.recordId(),
                        completion.ownerToken());
        if (cancelled == 1)
            return new Completion(
                    completion.kind(),
                    completion.recordId(),
                    completion.runId(),
                    null,
                    completion.fence(),
                    "cancelled",
                    "RUN_CANCELLED",
                    null,
                    null,
                    null,
                    completion.traceId());
        throw new IllegalStateException("invocation fence changed before result commit");
    }

    private RunSnapshot lockRun(long runId) {
        List<RunSnapshot> rows =
                jdbc.query(
                        "SELECT agent_run_id,admission_state,admission_epoch,cancellation_epoch,status,active_dispatch_id FROM agent_runs WHERE agent_run_id=? AND is_deleted=FALSE FOR UPDATE",
                        statement -> statement.setLong(1, runId),
                        (rs, ignored) ->
                                new RunSnapshot(
                                        rs.getLong("agent_run_id"),
                                        rs.getString("admission_state"),
                                        rs.getLong("admission_epoch"),
                                        rs.getLong("cancellation_epoch"),
                                        rs.getString("status"),
                                        (Long) rs.getObject("active_dispatch_id")));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private Fence resolveFence(RunSnapshot run, Invocation invocation) {
        if (run.activeDispatchId() == null)
            return new Fence(run.admissionEpoch(), run.cancellationEpoch(), null, null);
        List<DispatchSnapshot> rows =
                jdbc.query(
                        "SELECT dispatch_id,fencing_token,attempt FROM agent_run_dispatches WHERE agent_run_dispatch_id=? AND dispatch_arbitration_state='active'",
                        statement -> statement.setLong(1, run.activeDispatchId()),
                        (rs, ignored) ->
                                new DispatchSnapshot(
                                        rs.getString("dispatch_id"),
                                        rs.getString("fencing_token"),
                                        rs.getInt("attempt")));
        if (rows.isEmpty())
            return new Fence(run.admissionEpoch(), run.cancellationEpoch(), null, null);
        DispatchSnapshot dispatch = rows.getFirst();
        return new Fence(
                run.admissionEpoch(),
                run.cancellationEpoch(),
                dispatch.dispatchId(),
                dispatch.fencingToken());
    }

    private boolean runAdmits(RunSnapshot run, Fence fence, Invocation invocation) {
        if (!"open".equals(run.admissionState()) || isTerminal(run.status())) return false;
        if (invocation.dispatchId() != null
                && (!invocation.dispatchId().equals(fence.dispatchId())
                        || (invocation.attempt() > 0
                                && !sameAttempt(invocation.attempt(), fence.dispatchId(), run))))
            return false;
        return true;
    }

    private boolean sameAttempt(int attempt, String dispatchId, RunSnapshot run) {
        if (dispatchId == null || run.activeDispatchId() == null) return false;
        Integer current =
                jdbc.queryForObject(
                        "SELECT attempt FROM agent_run_dispatches WHERE agent_run_dispatch_id=?",
                        Integer.class,
                        run.activeDispatchId());
        return current != null && current == attempt;
    }

    private Existing findExisting(Invocation invocation) {
        String table = table(invocation.kind());
        String idColumn = idColumn(invocation.kind());
        String sql =
                "SELECT "
                        + idColumn
                        + " AS record_id,request_hash,execution_state,lease_until,result_json::text AS result_json,result_status FROM "
                        + table
                        + " WHERE agent_run_id=? AND is_deleted=FALSE AND (invocation_id=? OR idempotency_key=?) FOR UPDATE";
        List<Existing> rows =
                jdbc.query(
                        sql,
                        statement -> {
                            statement.setLong(1, invocation.runId());
                            statement.setString(2, invocation.invocationId());
                            statement.setString(3, invocation.effectiveIdempotencyKey());
                        },
                        (rs, ignored) ->
                                new Existing(
                                        rs.getLong("record_id"),
                                        rs.getString("request_hash"),
                                        rs.getString("execution_state"),
                                        rs.getTimestamp("lease_until"),
                                        rs.getString("result_json"),
                                        rs.getString("result_status")));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private void insertPending(Invocation invocation, RunSnapshot run, Fence fence, long recordId) {
        if (invocation.kind() == Kind.TOOL) {
            jdbc.update(
                    "INSERT INTO tool_calls(tool_call_id,agent_run_id,tool_name,tool_version,invocation_id,idempotency_key,input_json,output_json,status,execution_state,request_hash,admission_epoch,cancellation_epoch,dispatch_fencing_token,deadline_at,policy_decision,created_by,updated_by) VALUES (?,?,?,?,?,?,CAST(? AS jsonb),'{}'::jsonb,'running','pending',?,?,?,?,?,'allow',0,0)",
                    recordId,
                    invocation.runId(),
                    invocation.toolName(),
                    invocation.toolVersion(),
                    invocation.invocationId(),
                    invocation.effectiveIdempotencyKey(),
                    invocation.inputJson(),
                    invocation.requestHash(),
                    fence.admissionEpoch(),
                    fence.cancellationEpoch(),
                    fence.fencingToken(),
                    Timestamp.from(invocation.deadlineAt()));
            return;
        }
        jdbc.update(
                "INSERT INTO sql_query_audits(sql_audit_id,session_id,agent_run_id,datasource_id,original_question,sql_text,status,execution_state,request_hash,admission_epoch,cancellation_epoch,dispatch_fencing_token,deadline_at,policy_decision,created_by,updated_by) VALUES (?,?,?,?,?,?,'validated','pending',?,?,?,?,?,'allow',0,0)",
                recordId,
                invocation.sessionId(),
                invocation.runId(),
                invocation.datasourceId(),
                invocation.inputJson(),
                invocation.statement(),
                invocation.requestHash(),
                fence.admissionEpoch(),
                fence.cancellationEpoch(),
                fence.fencingToken(),
                Timestamp.from(invocation.deadlineAt()));
    }

    private int claimLease(Kind kind, long recordId, String ownerToken, Instant leaseUntil) {
        String table = table(kind);
        String status = kind == Kind.TOOL ? "running" : "validated";
        return jdbc.update(
                "UPDATE "
                        + table
                        + " SET execution_state='leased',status=?,owner_token=?,lease_until=?,updated_at=CURRENT_TIMESTAMP WHERE "
                        + idColumn(kind)
                        + "=? AND (execution_state='pending' OR (execution_state='leased' AND lease_until<CURRENT_TIMESTAMP))",
                status,
                ownerToken,
                Timestamp.from(leaseUntil),
                recordId);
    }

    private static boolean leaseExpired(Timestamp leaseUntil) {
        return leaseUntil == null || leaseUntil.toInstant().isBefore(Instant.now());
    }

    private static Instant leaseUntil(Invocation invocation) {
        Instant deadline =
                invocation.deadlineAt() == null
                        ? Instant.now().plusSeconds(30)
                        : invocation.deadlineAt();
        Instant cap = Instant.now().plusSeconds(30);
        return deadline.isBefore(cap) ? deadline : cap;
    }

    private static String ownerToken() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static String table(Kind kind) {
        return kind == Kind.TOOL ? TOOL_TABLE : SQL_TABLE;
    }

    private static String idColumn(Kind kind) {
        return kind == Kind.TOOL ? "tool_call_id" : "sql_audit_id";
    }

    private static boolean isTerminal(String state) {
        return "succeeded".equals(state) || "failed".equals(state) || "cancelled".equals(state);
    }

    private static String persistedStatus(Kind kind, String status) {
        if ("success".equals(status) || "succeeded".equals(status))
            return kind == Kind.TOOL ? "success" : "executed";
        if ("cancelled".equals(status)) return kind == Kind.TOOL ? "cancelled" : "rejected";
        return kind == Kind.TOOL ? "failed" : "rejected";
    }

    private static String executionState(String status) {
        if ("success".equals(status) || "succeeded".equals(status)) return "succeeded";
        if ("cancelled".equals(status)) return "cancelled";
        return "failed";
    }

    private record RunSnapshot(
            long runId,
            String admissionState,
            long admissionEpoch,
            long cancellationEpoch,
            String status,
            Long activeDispatchId) {}

    private record DispatchSnapshot(String dispatchId, String fencingToken, int attempt) {}

    private record Existing(
            long recordId,
            String requestHash,
            String executionState,
            Timestamp leaseUntil,
            String resultJson,
            String resultStatus) {}
}
