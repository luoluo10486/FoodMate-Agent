-- V44 回滚前只读检查：确认仍有历史 Python 运行时注释的表数量。
-- 本文件不执行 COMMENT、ALTER 或任何数据修改；如需回滚，必须由发布负责人评审后人工执行。

WITH runtime_comments AS (
    SELECT c.relname AS table_name,
           obj_description(c.oid, 'pg_class') AS table_comment
      FROM pg_class c
      JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'public'
       AND c.relname IN ('runtime_runs', 'knowledge_index_outbox')
       AND c.relkind IN ('r', 'p')
)
SELECT COUNT(*) AS legacy_runtime_comment_rows
  FROM runtime_comments
 WHERE table_comment ILIKE '%python%';

WITH runtime_comments AS (
    SELECT c.relname AS table_name,
           obj_description(c.oid, 'pg_class') AS table_comment
      FROM pg_class c
      JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'public'
       AND c.relname IN ('runtime_runs', 'knowledge_index_outbox')
       AND c.relkind IN ('r', 'p')
)
SELECT table_name, table_comment
  FROM runtime_comments
 ORDER BY table_name;
