-- V43 回滚前只读检查：确认没有待发送的 RocketMQ Outbox 记录依赖该默认值。

SELECT COUNT(*) AS pending_rocketmq_rows
  FROM runtime_dispatch_outbox
 WHERE status IN ('pending', 'queued', 'leased')
   AND transport = 'rocketmq';

SELECT table_name, column_name, column_default
  FROM information_schema.columns
 WHERE table_schema = 'public'
   AND table_name = 'runtime_dispatch_outbox'
   AND column_name = 'transport';

-- 该文件不执行 ALTER；回滚默认值必须由发布负责人依据上述结果评审并执行。
