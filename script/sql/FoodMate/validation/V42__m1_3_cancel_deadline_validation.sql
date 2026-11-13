-- V42 只读校验：取消请求必须保存非空、可追溯的绝对 deadline。

SELECT column_name, data_type, is_nullable
  FROM information_schema.columns
 WHERE table_schema = 'public'
   AND table_name = 'agent_run_cancellations'
   AND column_name = 'deadline_at';

SELECT indexname
  FROM pg_indexes
 WHERE schemaname = 'public'
   AND tablename = 'agent_run_cancellations'
   AND indexname = 'idx_agent_run_cancellations_status_deadline';

SELECT COUNT(*) AS invalid_deadline_rows
  FROM agent_run_cancellations
 WHERE deadline_at IS NULL
    OR deadline_at < requested_at;
