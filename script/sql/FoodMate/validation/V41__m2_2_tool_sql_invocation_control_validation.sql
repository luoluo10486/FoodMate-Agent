-- V41 校验：Tool/SQL invocation 控制列、唯一键和 lease CHECK 已存在。

SELECT table_name, column_name
  FROM information_schema.columns
 WHERE table_schema = 'public'
   AND table_name IN ('tool_calls', 'sql_query_audits')
   AND column_name IN (
       'invocation_id', 'idempotency_key', 'request_hash', 'result_hash',
       'result_json', 'execution_state', 'owner_token', 'lease_until',
       'admission_epoch', 'cancellation_epoch', 'dispatch_fencing_token',
       'deadline_at', 'policy_decision')
 ORDER BY table_name, column_name;

SELECT indexname
  FROM pg_indexes
 WHERE schemaname = 'public'
   AND indexname IN (
       'uk_tool_calls_run_invocation', 'uk_tool_calls_run_idempotency',
       'idx_tool_calls_lease', 'uk_sql_query_audits_run_invocation',
       'uk_sql_query_audits_run_idempotency', 'idx_sql_query_audits_lease')
 ORDER BY indexname;

SELECT conname
  FROM pg_constraint
 WHERE conname IN (
       'chk_tool_calls_execution_state', 'chk_tool_calls_invocation_lease',
       'chk_sql_query_audits_execution_state', 'chk_sql_query_audits_invocation_lease')
 ORDER BY conname;
