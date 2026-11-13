-- V42 回滚前只读检查：确认没有请求依赖新增 deadline 后，再由发布负责人评审反向变更。

SELECT COUNT(*) AS active_cancellation_rows
  FROM agent_run_cancellations
 WHERE status IN ('requested', 'dispatched', 'acknowledged');

SELECT COUNT(*) AS deadline_rows
  FROM agent_run_cancellations
 WHERE deadline_at IS NOT NULL;

SELECT indexname
  FROM pg_indexes
 WHERE schemaname = 'public'
   AND tablename = 'agent_run_cancellations'
   AND indexname = 'idx_agent_run_cancellations_status_deadline';

-- 该文件不执行 DROP；迁移回滚必须由发布负责人依据上述结果编写窗口内脚本。
