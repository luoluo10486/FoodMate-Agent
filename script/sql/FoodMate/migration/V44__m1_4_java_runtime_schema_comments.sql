-- M1-4：将运行时相关表注释收口为当前 Java-only 架构。
-- 只修改 PostgreSQL 元数据注释，不改动业务数据、列结构或运行事实。

COMMENT ON TABLE runtime_runs IS
    'Runtime 运行表，保存 Java Agent Runtime 的运行状态。';

COMMENT ON TABLE knowledge_index_outbox IS
    'Atomic Java Runtime knowledge indexing dispatch outbox.';
