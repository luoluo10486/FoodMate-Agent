-- V41 回滚前只读检查：必须先确认无 leased invocation，且业务已停止使用新增字段。

SELECT 'tool_calls' AS table_name, COUNT(*) AS leased_count
  FROM tool_calls
 WHERE execution_state = 'leased'
UNION ALL
SELECT 'sql_query_audits' AS table_name, COUNT(*) AS leased_count
  FROM sql_query_audits
 WHERE execution_state = 'leased';

SELECT COUNT(*) AS tool_invocation_rows
  FROM tool_calls
 WHERE invocation_id IS NOT NULL OR idempotency_key IS NOT NULL;

SELECT COUNT(*) AS sql_invocation_rows
  FROM sql_query_audits
 WHERE invocation_id IS NOT NULL OR idempotency_key IS NOT NULL;

-- 该文件不执行 DROP；迁移回滚必须由发布负责人依据上述结果编写窗口内脚本。
