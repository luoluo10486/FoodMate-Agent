-- M1-4：Java-only 正式 Runtime 使用 RocketMQ，修正 Outbox 新记录的传输缺省值。
-- 只修改列默认值，不回写或重标记已有 dispatch 事实。

ALTER TABLE runtime_dispatch_outbox
    ALTER COLUMN transport SET DEFAULT 'rocketmq';

COMMENT ON COLUMN runtime_dispatch_outbox.transport IS
    'dispatch 实际传输通道：正式 Java Runtime 为 rocketmq，历史 HTTP 兼容记录保留 http。';
