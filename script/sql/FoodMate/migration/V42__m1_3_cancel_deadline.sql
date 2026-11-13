-- M1-3：持久化取消请求的绝对 drain deadline，避免重启或配置变化重新解释历史请求。
-- 只增加列、索引和注释；历史取消请求按既有 requested_at + 30 秒语义回填。

ALTER TABLE agent_run_cancellations
    ADD COLUMN IF NOT EXISTS deadline_at TIMESTAMPTZ;

UPDATE agent_run_cancellations
   SET deadline_at = requested_at + INTERVAL '30 seconds'
 WHERE deadline_at IS NULL;

ALTER TABLE agent_run_cancellations
    ALTER COLUMN deadline_at SET NOT NULL;

CREATE INDEX IF NOT EXISTS idx_agent_run_cancellations_status_deadline
    ON agent_run_cancellations (status, deadline_at);

COMMENT ON COLUMN agent_run_cancellations.deadline_at IS '取消请求等待 Runtime 收敛的绝对截止时间。';
