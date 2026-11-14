-- V43 只读校验：确认 Outbox 新记录默认使用 RocketMQ，且既有传输事实仍在允许集合内。

SELECT table_name, column_name, column_default
  FROM information_schema.columns
 WHERE table_schema = 'public'
   AND table_name = 'runtime_dispatch_outbox'
   AND column_name = 'transport';

SELECT COUNT(*) AS invalid_transport_rows
  FROM runtime_dispatch_outbox
 WHERE transport NOT IN ('http', 'rocketmq');
