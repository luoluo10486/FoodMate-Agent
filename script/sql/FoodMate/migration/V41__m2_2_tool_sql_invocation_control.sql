-- M2-2：为 Tool/SQL invocation 增加幂等事实、执行租约和 Run fence 快照。
-- 只追加列、索引和约束；V1 消息字段保持不变，历史记录按既有终态回填执行状态。

ALTER TABLE tool_calls
    ADD COLUMN IF NOT EXISTS invocation_id VARCHAR(128),
    ADD COLUMN IF NOT EXISTS idempotency_key VARCHAR(128),
    ADD COLUMN IF NOT EXISTS request_hash VARCHAR(128),
    ADD COLUMN IF NOT EXISTS result_hash VARCHAR(128),
    ADD COLUMN IF NOT EXISTS result_status VARCHAR(32),
    ADD COLUMN IF NOT EXISTS result_json JSONB,
    ADD COLUMN IF NOT EXISTS execution_state VARCHAR(16) NOT NULL DEFAULT 'pending',
    ADD COLUMN IF NOT EXISTS owner_token VARCHAR(128),
    ADD COLUMN IF NOT EXISTS lease_until TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS admission_epoch BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS cancellation_epoch BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS dispatch_fencing_token VARCHAR(128),
    ADD COLUMN IF NOT EXISTS deadline_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS policy_decision VARCHAR(32);

UPDATE tool_calls
   SET execution_state = CASE status
       WHEN 'success' THEN 'succeeded'
       WHEN 'cancelled' THEN 'cancelled'
       WHEN 'failed' THEN 'failed'
       WHEN 'timeout' THEN 'failed'
       ELSE 'pending'
   END,
       result_status = CASE status
       WHEN 'success' THEN 'success'
       WHEN 'cancelled' THEN 'cancelled'
       WHEN 'timeout' THEN 'timeout'
       WHEN 'failed' THEN 'failed'
       ELSE result_status
   END
 WHERE execution_state = 'pending';

ALTER TABLE sql_query_audits
    ADD COLUMN IF NOT EXISTS invocation_id VARCHAR(128),
    ADD COLUMN IF NOT EXISTS idempotency_key VARCHAR(128),
    ADD COLUMN IF NOT EXISTS request_hash VARCHAR(128),
    ADD COLUMN IF NOT EXISTS result_hash VARCHAR(128),
    ADD COLUMN IF NOT EXISTS result_status VARCHAR(32),
    ADD COLUMN IF NOT EXISTS result_json JSONB,
    ADD COLUMN IF NOT EXISTS execution_state VARCHAR(16) NOT NULL DEFAULT 'pending',
    ADD COLUMN IF NOT EXISTS owner_token VARCHAR(128),
    ADD COLUMN IF NOT EXISTS lease_until TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS admission_epoch BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS cancellation_epoch BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS dispatch_fencing_token VARCHAR(128),
    ADD COLUMN IF NOT EXISTS deadline_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS policy_decision VARCHAR(32);

UPDATE sql_query_audits
   SET execution_state = CASE status
       WHEN 'executed' THEN 'succeeded'
       WHEN 'rejected' THEN 'failed'
       ELSE 'pending'
   END,
       result_status = CASE status
       WHEN 'executed' THEN 'success'
       WHEN 'rejected' THEN 'failed'
       ELSE result_status
   END
 WHERE execution_state = 'pending';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_tool_calls_execution_state') THEN
        ALTER TABLE tool_calls ADD CONSTRAINT chk_tool_calls_execution_state
            CHECK (execution_state IN ('pending', 'leased', 'succeeded', 'failed', 'unknown', 'cancelled'));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_tool_calls_invocation_lease') THEN
        ALTER TABLE tool_calls ADD CONSTRAINT chk_tool_calls_invocation_lease
            CHECK ((execution_state = 'leased' AND owner_token IS NOT NULL AND lease_until IS NOT NULL)
                OR (execution_state <> 'leased' AND owner_token IS NULL AND lease_until IS NULL));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_sql_query_audits_execution_state') THEN
        ALTER TABLE sql_query_audits ADD CONSTRAINT chk_sql_query_audits_execution_state
            CHECK (execution_state IN ('pending', 'leased', 'succeeded', 'failed', 'unknown', 'cancelled'));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_sql_query_audits_invocation_lease') THEN
        ALTER TABLE sql_query_audits ADD CONSTRAINT chk_sql_query_audits_invocation_lease
            CHECK ((execution_state = 'leased' AND owner_token IS NOT NULL AND lease_until IS NOT NULL)
                OR (execution_state <> 'leased' AND owner_token IS NULL AND lease_until IS NULL));
    END IF;
END $$;

CREATE UNIQUE INDEX IF NOT EXISTS uk_tool_calls_run_invocation
    ON tool_calls (agent_run_id, invocation_id)
    WHERE invocation_id IS NOT NULL AND is_deleted = FALSE;
CREATE UNIQUE INDEX IF NOT EXISTS uk_tool_calls_run_idempotency
    ON tool_calls (agent_run_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL AND is_deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_tool_calls_lease
    ON tool_calls (execution_state, lease_until)
    WHERE execution_state = 'leased' AND is_deleted = FALSE;

CREATE UNIQUE INDEX IF NOT EXISTS uk_sql_query_audits_run_invocation
    ON sql_query_audits (agent_run_id, invocation_id)
    WHERE invocation_id IS NOT NULL AND is_deleted = FALSE;
CREATE UNIQUE INDEX IF NOT EXISTS uk_sql_query_audits_run_idempotency
    ON sql_query_audits (agent_run_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL AND is_deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_sql_query_audits_lease
    ON sql_query_audits (execution_state, lease_until)
    WHERE execution_state = 'leased' AND is_deleted = FALSE;

COMMENT ON COLUMN tool_calls.invocation_id IS 'Tool invocation 的稳定唯一标识。';
COMMENT ON COLUMN tool_calls.idempotency_key IS 'Tool invocation 的业务幂等键。';
COMMENT ON COLUMN tool_calls.request_hash IS 'Java 按固定 Proposal 摘要重算的请求摘要。';
COMMENT ON COLUMN tool_calls.result_hash IS '排除 meta.replayed 后的 ToolResult 摘要。';
COMMENT ON COLUMN tool_calls.result_json IS '完整脱敏 ToolResult，供同摘要请求重放。';
COMMENT ON COLUMN tool_calls.execution_state IS 'pending、leased、succeeded、failed、unknown 或 cancelled。';
COMMENT ON COLUMN tool_calls.owner_token IS '单执行者 lease owner，不进入消息协议。';
COMMENT ON COLUMN tool_calls.lease_until IS '执行租约到期时间。';
COMMENT ON COLUMN tool_calls.admission_epoch IS '创建 invocation 时复制的 Run admission epoch。';
COMMENT ON COLUMN tool_calls.cancellation_epoch IS '创建 invocation 时复制的 Run cancellation epoch。';
COMMENT ON COLUMN tool_calls.dispatch_fencing_token IS '创建 invocation 时复制的 active dispatch fence。';
COMMENT ON COLUMN tool_calls.deadline_at IS '本次 invocation 的绝对截止时间。';
COMMENT ON COLUMN tool_calls.policy_decision IS 'Java ToolPolicy 的最终裁决。';

COMMENT ON COLUMN sql_query_audits.invocation_id IS 'SQL invocation 的稳定唯一标识。';
COMMENT ON COLUMN sql_query_audits.idempotency_key IS 'SQL invocation 的业务幂等键。';
COMMENT ON COLUMN sql_query_audits.request_hash IS 'Java 按固定 SqlProposal 摘要重算的请求摘要。';
COMMENT ON COLUMN sql_query_audits.result_hash IS '排除 meta.replayed 后的 SqlResult 摘要。';
COMMENT ON COLUMN sql_query_audits.result_json IS '完整脱敏 SqlResult，供同摘要请求重放。';
COMMENT ON COLUMN sql_query_audits.execution_state IS 'pending、leased、succeeded、failed、unknown 或 cancelled。';
COMMENT ON COLUMN sql_query_audits.owner_token IS '单执行者 lease owner，不进入消息协议。';
COMMENT ON COLUMN sql_query_audits.lease_until IS '执行租约到期时间。';
COMMENT ON COLUMN sql_query_audits.admission_epoch IS '创建 invocation 时复制的 Run admission epoch。';
COMMENT ON COLUMN sql_query_audits.cancellation_epoch IS '创建 invocation 时复制的 Run cancellation epoch。';
COMMENT ON COLUMN sql_query_audits.dispatch_fencing_token IS '创建 invocation 时复制的 active dispatch fence。';
COMMENT ON COLUMN sql_query_audits.deadline_at IS '本次 SQL invocation 的绝对截止时间。';
COMMENT ON COLUMN sql_query_audits.policy_decision IS 'Java SQL Policy 的最终裁决。';
