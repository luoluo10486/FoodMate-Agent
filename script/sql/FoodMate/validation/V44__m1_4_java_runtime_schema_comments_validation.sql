-- V44 只读校验：运行时表注释必须指向当前 Java Runtime，不能残留 Python 运行时归属。

WITH runtime_comments AS (
    SELECT c.relname AS table_name,
           obj_description(c.oid, 'pg_class') AS table_comment
      FROM pg_class c
      JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'public'
       AND c.relname IN ('runtime_runs', 'knowledge_index_outbox')
       AND c.relkind IN ('r', 'p')
)
SELECT COUNT(*) AS invalid_java_runtime_comments
  FROM runtime_comments
 WHERE table_comment IS NULL
    OR table_comment ILIKE '%python%'
    OR table_comment NOT ILIKE '%java%';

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
