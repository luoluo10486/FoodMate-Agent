# Java Agent Runtime 迁移基线

## 1. 基线目的

本文记录 Java Runtime 改造开始前从仓库实际代码和配置提取的事实。后续每个大阶段的行为对比、测试和提交都以本文记录的协议和基础设施名称为准；发现事实变化时，先更新本文和实施方案，再继续编码。

采集基线时的 Git 分支为 `main`。当前 Maven 根工程实际包含：

```text
foodmate-shared
foodmate-application
foodmate-infra
foodmate-api
foodmate-bootstrap
```

## 2. Runtime 边界

### 2.1 迁移前 Python 入口

代码位置：

- `agent-runtime/runtime_server.py`：HTTP server、V1 run/cancel/skip、事件发布和恢复；
- `agent-runtime/agent_core.py`：实际编排逻辑和自定义 `WorkflowGraph`；
- `agent-runtime/mq_runtime.py`：RocketMQ、Redis checkpoint、inbox 和 proposal result；
- `agent-runtime/model_provider.py`：provider 路由、重试、fallback、价格和用量；
- `agent-runtime/knowledge_worker.py`：知识索引、可见性和清理；
- `agent-runtime/knowledge_rag.py`、`nutrition_catalog_rag.py`：检索和向量处理。

`agent-runtime/langgraph_adapter.py` 仅在测试中调用 `build_graph()`，迁移前 Runtime 主入口没有调用它；Java 迁移不实现 LangGraph 兼容层，当前 Java 状态机也不依赖 LangGraph。

### 2.2 Java 当前入口

Java 已经具备以下控制面能力：

- `foodmate-application`：`RuntimeDispatchPublisher`、`RuntimeEventMessageProcessor`、`RuntimeProposalMessageProcessor`、恢复、取消、工具注册和工具网关；
- `foodmate-infra`：`V1RocketMqRuntimeClient`、`RocketMqMessagePublisher`、事件/提案持久化适配器；
- `foodmate-bootstrap`：RocketMQ producer、Java 事件/提案 consumer 和 Runtime 配置；
- `foodmate-api`：AgentRun 查询、取消、恢复、skip 和 SSE 接口。

因此 Phase 1 只需要补齐 Java Runtime 的命令消费、执行和事件生产，不重新设计 Java 控制面协议。

## 3. V1 协议基线

协议类型由 `foodmate-shared/src/main/java/com/foodmate/shared/runtime` 定义：

| 类型 | 方向 | 必须保持的字段 |
| --- | --- | --- |
| `V1RunCommand` | Java → Runtime | `schema_version`、`run_id`、`dispatch_id`、`attempt`、`request_id`、`trace_id`、`request_hash`、`deadline_at`、`message`、`authorized_context`、`runtime_options` |
| `V1CancelCommand` | Java → Runtime | `run_id`、`dispatch_id`、`attempt`、`cancel_id`、`request_hash`、`deadline_at`、`reason` |
| `V1SkipCommand` | Java → Runtime | `run_id`、`dispatch_id`、`proposal_id`、`invocation_id`、`proposal_request_hash`、`reason` |
| `V1RunEvent` | Runtime → Java | `run_id`、`dispatch_id`、`attempt`、`event_id`、`event_seq`、`request_id`、`trace_id`、`request_hash`、`event_type`、`payload` |
| `V1ToolProposal` | Runtime → Java | `proposal_id`、`request_hash`、`run_id`、`proposal_type`、`requires_confirmation`、`tool_name`、`input`、`payload` |
| `V1ToolResult` | Java → Runtime | `proposal_id`、`request_hash`、`run_id`、`invocation_id`、`status`、`error_code`、`rows`；Phase 2 增加可选 `task_id`、`skippable` |

Java 构造器当前强制 `schema_version=v1`，run/dispatch/request/hash/event_id 等标识不能为空，`attempt` 和 `event_seq` 必须为正数。

### 3.1 命令最小样例

以下样例只用于协议测试，不代表真实凭据或真实用户数据：

```json
{
  "schema_version": "v1",
  "run_id": "1001",
  "dispatch_id": "dispatch-1001-1",
  "attempt": 1,
  "request_id": "request-1001",
  "trace_id": "trace-1001",
  "request_hash": "sha256:fixture",
  "deadline_at": "2026-11-09T12:00:30Z",
  "message": {
    "message_id": "message-1001",
    "content": "帮我计算今天的早餐热量",
    "attachments": []
  },
  "authorized_context": {
    "session_id": "session-1001",
    "timezone": "Asia/Shanghai",
    "locale": "zh-CN",
    "tool_contract_version": "v1",
    "recent_messages": [],
    "session_summary": null,
    "long_term_memories": [],
    "sql_read_request": null,
    "knowledge_scope": "private",
    "food_log_writer_authorized": false,
    "meal_plan_writer_authorized": false
  },
  "runtime_options": {
    "prompt_set_version": "foodmate-m1-4-deterministic-v1",
    "max_steps": 12,
    "stream_answer": true,
    "budget_snapshot": {
      "max_total_tokens": 12000,
      "max_cost_cny": 5,
      "max_step_retries": 2,
      "max_replans": 1,
      "max_answer_rewrites": 1,
      "max_total_steps": 12,
      "max_model_calls": 12,
      "queue_timeout_seconds": 30,
      "execution_timeout_seconds": 120,
      "node_timeout_seconds": 30,
      "waiting_user_timeout_seconds": 900,
      "revision": 1,
      "config_version": "fixture-v1"
    }
  },
  "recovery_context": null
}
```

### 3.2 事件序列基线

deterministic 最小成功路径预期产生连续的 `event_seq`：

```text
1 run.accepted
2 run.routed
3 run.context_assembled
4 run.tasks_planned
5 run.task_started       (多意图场景才出现)
6 run.model_usage       (模型路径才出现)
7 run.eval_decided
8 run.completed
```

取消和失败路径使用 `run.cancel_acknowledged`、`run.cancelled` 或 `run.failed` 终止。工具路径额外包含 `run.tool_started`、`run.tool_finished`、`run.checkpoint_saved` 和等待确认/结果事件。实际序列以同一 dispatch 内连续递增为硬约束，Java `EventInbox` 已拒绝重复、乱序和 gap。

## 4. 错误码基线

当前 Python 和 Java 代码已出现的稳定码包括：

```text
RUNTIME_CONTRACT_INVALID
RUNTIME_AUTH_INVALID
RUNTIME_STATE_CONFLICT
RUNTIME_DISPATCH_IDEMPOTENCY_CONFLICT
RUNTIME_EVENT_IDEMPOTENCY_CONFLICT
RUNTIME_EVENT_OUT_OF_ORDER
RUNTIME_EVENT_GAP
RUNTIME_COORDINATION_UNAVAILABLE
RUNTIME_DEADLINE_EXCEEDED
RUNTIME_EXECUTION_FAILED
RUNTIME_MQ_STARTUP_FAILED
RUNTIME_INBOX_KIND_INVALID
RUNTIME_SKIP_COMMAND_INVALID
RUNTIME_SKIP_IDEMPOTENCY_CONFLICT
RUNTIME_SKIP_STATE_CONFLICT
RUNTIME_STREAM_CONFIG_INVALID
TOOL_RUNTIME_UNAVAILABLE
TOOL_EXECUTION_FAILED
TOOL_STEP_SKIPPED
MODEL_PROVIDER_UNAVAILABLE
MODEL_PROVIDER_REJECTED
MODEL_PROVIDER_INVALID_RESPONSE
MODEL_RATE_LIMIT
MODEL_TIMEOUT
MODEL_ALIAS_INVALID
MODEL_PRICE_UNCONFIGURED
```

Java 新增错误码前必须先判断是否可以复用已有码；跨边界错误禁止直接暴露 provider 原始错误文本。

## 5. RocketMQ 基线

### 5.1 Topic

| 用途 | Topic |
| --- | --- |
| Java → Runtime command | `foodmate-agent-command-v1` |
| Runtime → Java event | `foodmate-agent-event-v1` |
| Runtime → Java tool proposal | `foodmate-agent-proposal-v1` |
| Java → Runtime tool result | `foodmate-agent-result-v1` |
| Knowledge index | `foodmate-knowledge-index-v1` |
| Knowledge index result | `foodmate-knowledge-index-result-v1` |
| Knowledge visibility | `foodmate-knowledge-visibility-v1` |
| Knowledge purge | `foodmate-knowledge-purge-v1` |
| Knowledge purge result | `foodmate-knowledge-purge-result-v1` |

Topic 和 consumer group 只允许 `[a-zA-Z0-9_-]+`；禁止点号。该约束由 `RocketMqSettings` 校验。

### 5.2 当前 consumer group

当前 Java event/proposal/result group：

```text
foodmate-java-agent-event-v1
foodmate-java-agent-proposal-v1
foodmate-java-agent-result-v1
foodmate-java-knowledge-index-result-v1
foodmate-java-knowledge-purge-result-v1
```

Phase 4 新增的 Java knowledge Worker group：

```text
foodmate-java-knowledge-index-v1
foodmate-java-knowledge-visibility-v1
foodmate-java-knowledge-purge-v1
```

Java knowledge group 在 Phase 4 灰度时由 `FOODMATE_KNOWLEDGE_JAVA_ENABLED` 控制，Phase 5 起默认启用，作为正式消息消费者。

迁移前 Python command/result/knowledge group（已从当前部署删除，仅作历史对账）：

```text
foodmate-python-agent-command-v1
foodmate-python-agent-result-v1
foodmate-python-knowledge-index-v1
foodmate-python-knowledge-visibility-v1
foodmate-python-knowledge-purge-v1
```

Phase 5 已完成 Java group 切换；当前正式 command/event/proposal/result/knowledge 消费均由 Java 负责，不再与 Python group 并行消费。

## 6. HTTP 和健康检查基线

迁移前 Python Runtime 容器端口为 `9000`，宿主映射默认 `9002`。V1 内部路径历史上包括：

```text
POST /foodmate/internal/v1/runs
POST /foodmate/internal/v1/runs/{run_id}/cancel
POST /foodmate/internal/v1/runs/{run_id}/tool-proposals/{proposal_id}/skip
GET  /foodmate/internal/health/live
GET  /foodmate/internal/health/ready
```

Java Phase 1 保持路径和响应状态码兼容，先在 `foodmate-api` 增加 internal controller，再决定同进程端口还是独立 Java Runtime 端口。readiness 至少包含：

- Runtime consumer/producer 状态；
- Redis checkpoint 状态；
- 必要时的模型 provider 状态；
- 配置合法性。

## 7. 配置基线

当前配置来源主要是 `docker/.env.example` 和 `docker/compose.yml`：

| 配置组 | 当前用途 | Java 迁移策略 |
| --- | --- | --- |
| `FOODMATE_AGENT_*` | Runtime 预算、stream、恢复和容器参数 | 第一阶段保留名称，映射到 Java properties |
| `FOODMATE_JAVA_RUNTIME_ENABLED` | Java Runtime 正式开关 | Compose 默认 `true`；关闭只用于显式回滚或契约排查 |
| `FOODMATE_MODEL_PROVIDER_*` | Chat provider 和价格 | 迁移到 infra provider adapter |
| `FOODMATE_RAG_*` | Embedding、Milvus、collection 和限额 | Java RAG adapter；`FOODMATE_RAG_JAVA_INDEX_BACKEND` 默认 `memory`，显式 `milvus` 才创建 Milvus 客户端 |
| `FOODMATE_ROCKETMQ_*` | NameServer、topic、group | 保留 topic，增加 Java Runtime group |
| `RUNTIME_JAVA_*` | Java service JWT | Java 私钥、公钥和 kid 是默认运行时配置；旧 HTTP 兼容通道单独使用 legacy key |
| `FOODMATE_KNOWLEDGE_*` | MinIO、Java 知识 Worker | `FOODMATE_KNOWLEDGE_JAVA_ENABLED` 默认 `true` |

根目录 `.env`、任何历史 Runtime `.env` 和真实 API key 不进入基线文档或 Git。

## 8. Phase 0 结论

Phase 0 已冻结以下事实：

1. 迁移前 Python 主流程是自定义固定工作流，不需要迁移 LangGraph；当前 Java 使用固定状态机；
2. Java 已有完整控制面和大部分事件/工具接收端；
3. Phase 1 的最小新增范围是 Java Runtime 命令入口、状态执行器、事件生产器、取消处理、幂等和健康检查；
4. 迁移期间必须保持 V1 字段、topic、事件序列和稳定错误码；
5. Phase 5 切换后 Java 使用正式消费组；旧 Python 消费组不再属于当前部署，回滚只能切换 Java 版本和配置。

Phase 1 实现已经落在以下 Java 入口：

- `JavaRuntimeCommandServiceImpl`：deterministic run/cancel 事件生产；
- `JavaRuntimeCommandMessageProcessor`：RocketMQ V1 命令解析和错误分类；
- `RuntimeRocketMqConfiguration#javaRuntimeCommandConsumer`：Java command consumer；
- `JavaRuntimeController`：V1 HTTP 兼容入口和 live/ready 检查。

Phase 1 验收补充：

- 健康接口返回 `JavaRuntimeHealthResponse`，不再使用控制器 `Map`，满足 API typed payload 和 ArchUnit 边界规则。
- `JavaRuntimeAcceptedResponse` 使用 `SnakeCaseStrategy`，保证 HTTP 接受响应继续输出 `run_id`、`dispatch_id` 等 V1 字段。
- Phase 5 默认配置 `FOODMATE_JAVA_RUNTIME_ENABLED=true`；Java command group 为 `foodmate-java-agent-command-v1`，不再与 Python group 并行。

## 9. Phase 2 首个迭代基线增量

本次实际代码已把 Java Runtime 从协议壳推进到固定状态机和工具结果回环：

- `foodmate-application/src/main/java/com/foodmate/application/runtime/engine/` 提供 Runtime 节点、执行上下文和状态机；工具执行仍由既有 `ToolGatewayService` 仲裁。
- `JavaRuntimeResultMessageProcessor` 消费 `foodmate-agent-result-v1`，与 `RuntimeProposalMessageProcessor` 形成 proposal/result 回环；结果按 `proposal_id` 幂等处理。
- `V1RunCommand.AuthorizedContext` 支持 calculator、food log、meal plan、plan validator 请求的可选结构化字段；缺失字段仍序列化为兼容的旧协议形态。
- checkpoint 事件使用 `tool_wait` 节点和任务 ID 集合，跳过事件允许 `WAITING_RESULT -> SKIPPED`；完整多任务恢复和确认后的跨 dispatch 接回留在下一迭代。
- `docker/.env.example`、`docker/compose.yml` 和 `docker/rocketmq/init-topics.sh` 已登记 Java result consumer group，避免 RocketMQ 禁止自动建组时启动失败。

## 10. Phase 3 模型治理基线增量

Phase 3 已在 Java application/infra 固化模型端口和治理事实：

- `ChatModelPort`、`EmbeddingPort`、`ModelInvocationService` 和 `ModelGovernanceService` 统一 provider、route、价格版本、预算快照、重试/fallback、熔断和用量审计；deterministic provider 默认不访问网络。
- `OpenAiCompatibleModelClient` 在 infra 中实现 Chat/Embedding HTTP 适配，按 deadline、重试和熔断策略处理供应商故障；API key 只进入请求头，不进入日志、错误文本或 `run.model_usage`。
- `RuntimeModelNodeService` 将 planner/composer/eval 作为固定状态机节点接入受治理模型，模型输出必须通过任务计划、答案和评估结果校验；无效输出回退到确定性结果。
- 默认 `FOODMATE_RUNTIME_MODEL_ENABLED=false`、HTTP provider 关闭；checkpoint 模型累计用量恢复已由 `ec5d923b` 固化，真实 provider smoke 仍属于后续门禁。

## 11. Phase 4 RAG 和知识 Worker 基线增量

本阶段已落地的 Java 入口和协议事实：

- `KnowledgeDocumentParser` 使用 Tika 解析 PDF/DOCX，严格 UTF-8 读取 Markdown/TXT，校验文件签名、安全标记、正文上限和 PII；当前不做 OCR。
- `KnowledgeChunker` 按标题和章节路径生成稳定 chunk 顺序、embedding ID 和受限文本；`KnowledgeIndexWorkerService` 负责 MinIO 读取、Embedding 批处理、token/cost 限制、维度校验和 upsert。
- `KnowledgeVectorIndexPort` 是 application 出口端口；`MemoryKnowledgeVectorIndex` 是默认本地实现，`MilvusKnowledgeVectorIndex` 使用 Milvus Java SDK 2.6.9，collection 主键为 `embedding_id`，向量字段为 `vector`，metadata 使用动态字段并校验 embedding identity。
- Java consumers 为 `KnowledgeIndexWorkerMessageProcessor`、`KnowledgeVisibilityMessageProcessor` 和 `KnowledgePurgeWorkerMessageProcessor`，对应 topic 沿用知识索引、可见性和 purge 契约；结果分别发布到 `foodmate-knowledge-index-result-v1` 和 `foodmate-knowledge-purge-result-v1`。
- `KnowledgeSearchService` 继续在检索结果上执行 PostgreSQL 公共发布状态复核，输出字段保持 `document_id`、`citation_id`、`title`、`version`、`section_path`、`snippet`；nutrition catalog 使用既有独立集合和实现。

Phase 4 配置事实：

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `FOODMATE_KNOWLEDGE_JAVA_ENABLED` | `true` | Java knowledge consumers 总开关；关闭只用于显式回滚或契约排查 |
| `FOODMATE_RAG_JAVA_INDEX_BACKEND` | `memory` | 本地默认内存索引；`milvus` 才创建 Milvus 客户端 |
| `FOODMATE_RAG_MODE` | `stub` | Milvus adapter 要求显式 `local` |
| `FOODMATE_RAG_EMBEDDING_MODEL` | `deterministic-local-v1` | Embedding identity 的一部分 |
| `FOODMATE_RAG_DETERMINISTIC_DIMENSION` | `64` | Java application.yml 默认向量维度 |
| `FOODMATE_RAG_MILVUS_COLLECTION` | `foodmate_knowledge_chunks` | Java Milvus collection 默认名 |

Phase 4 验证结果：

- `KnowledgeDocumentParserTest`、`KnowledgeChunkerTest`、`KnowledgeIndexWorkerServiceTest` 和 `KnowledgeWorkerMessageProcessorTest` 共 9 项通过。
- `foodmate-application`、`foodmate-infra`、`foodmate-bootstrap` 的受影响编译通过；application 测试只依赖 `KnowledgeVectorIndexPort` mock，不反向依赖 infra。
- 全量 `verify -Palibaba-code-style` 已通过：shared 15、application 312、infra 127（跳过 20 个环境依赖测试）、api 100、bootstrap 64（跳过 42 个环境依赖测试），Spotless、Alibaba Checkstyle 和 ArchUnit 均通过。
- 本地未启动真实 Milvus、RocketMQ 和 MinIO，因此真实 schema/消息/对象存储 smoke 需要在 Phase 5 灰度环境执行。

## 12. Phase 5 Java 正式切换基线增量

Phase 5 以 `main` 分支当前实现为准，后端正式运行边界已经收敛为 Java：

主实现提交：`d56c311e chore(deploy): 切换Java运行时并清理Python依赖`。

- `docker/compose.yml` 只保留 Java `foodmate` 应用容器及 PostgreSQL、Redis、RocketMQ、MinIO、Milvus 依赖；`agent-runtime`、RocketMQ Proxy、Python Dockerfile 和 Python 专用启动资源已删除。
- `FOODMATE_JAVA_RUNTIME_ENABLED=true`、`FOODMATE_KNOWLEDGE_JAVA_ENABLED=true` 为 Compose 和 Java application 默认值。正式 Java group 为 `foodmate-java-agent-command-v1`、`foodmate-java-agent-event-v1`、`foodmate-java-agent-proposal-v1`、`foodmate-java-agent-result-v1` 及三组 Java knowledge worker group。
- `RUNTIME_JAVA_PRIVATE_KEY`、`RUNTIME_JAVA_PUBLIC_KEY`、`RUNTIME_JAVA_PUBLIC_KEYS` 和 `RUNTIME_JAVA_KID` 是 Java service JWT 的默认配置。legacy HTTP 兼容入口只在显式开启并提供 legacy key 时工作，供回滚和契约测试使用，不属于 Compose 默认主通道。
- Runtime readiness、deterministic E2E、付费门禁、真实业务预检和安全扫描均指向 Java 容器；Embedding/Chat smoke 通过 Java 容器读取配置，不再调用 Python SDK 或 Python Runtime。
- 营养目录的 PostgreSQL 精确匹配、营养快照和单位换算继续由 Java 负责。原 Python 语义索引入口已删除；恢复营养向量索引前必须先实现 Java application/infra 独立端口、collection 契约和重建测试。
- 当前工作区的可执行入口不再依赖 Python。历史 ADR、执行记录和迁移前验证中的 Python 事实只作为历史证据，不代表当前部署或回滚目标。

Phase 5 验证边界：

- 已执行 Java 格式化、全量 `mvnw.cmd verify -Palibaba-code-style`、PowerShell AST、Compose 配置校验和安全扫描；shared 15、application 312、infra 127（跳过 20 个环境依赖测试）、api 100、bootstrap 64（跳过 42 个环境依赖测试），Spotless、Alibaba Checkstyle、ArchUnit 和安全扫描均通过。主实现提交为 `d56c311e`。
- 本机 Docker daemon 不可用时，不把 RocketMQ、Milvus、MinIO 真实 smoke 或容器内云模型请求标记为通过；这些命令必须在可用 Docker 环境补跑并登记。

## 13. Phase 2/3 运行时可靠性基线增量

主实现提交：`ec5d923b feat(runtime): 完善等待超时与预算恢复`。

- waiting-user 超时由 Java `RuntimeAdmissionReconciler` 定时执行，依据 active dispatch 的最新等待事件和最新预算快照裁决，失败码为 `RUNTIME_WAITING_USER_TIMEOUT`；裁决后释放 dispatch/outbox/permit 并写入 `run.failed` SSE 事件。
- 失败重试从 `agent_run_budget_snapshots.max_step_retries` 读取限制，已使用 retry 次数为 `previous_attempt - 1`；超过限制返回 `RUNTIME_RETRY_LIMIT_EXCEEDED`，不会创建新 dispatch。旧测试构造器未提供该字段时仅作为兼容 fixture 使用，生产映射始终读取数据库快照。
- `run.checkpoint_saved.payload_json` 现在可带 `model_totals` 对象：`model_calls`、`total_tokens`、`cost_cny`。Java 恢复服务将其复制到下一次 `recovery_context`，状态机恢复为 `ModelBudgetGuard.Totals`；旧 checkpoint 缺少对象时按零值启动。
- 预算扩展仍由既有 `BudgetExtensionService` 和 `BudgetExtensionRepository` 负责确认摘要、快照 revision、幂等重试和新 dispatch 入队；本阶段只校正等待超时、失败重试上限和 checkpoint 模型累计恢复。
- 本阶段没有增加 schema migration；现有 `runtime_event_inbox_v2`、`agent_run_budget_snapshots` 和 `RuntimeRecoveryRepository` 已提供所需持久化事实，因此没有重复增加 `RuntimeCheckpointPort`。

验证结果：`RuntimeRecoveryServiceTest` 8 项、`RuntimeStateMachineTest` 6 项通过；全量 `mvnw.cmd verify -Palibaba-code-style` 通过，shared 15、application 313、infra 127（跳过 20 个环境依赖测试）、api 100、bootstrap 64（跳过 42 个环境依赖测试），Spotless、Alibaba Checkstyle 和 ArchUnit 均通过。Docker daemon 不可用，真实 RocketMQ、Milvus、MinIO 和云模型 smoke 未执行。

## 14. M2-2 Tool/SQL invocation 控制面基线增量

当前 Java Tool Gateway 已在执行边界携带 `request_hash`、`invocation_id`、`idempotency_key`、`dispatch_id` 和 `attempt`。application 只依赖 `ToolInvocationControlPort`，不直接依赖数据库；infra 的 `ToolInvocationControlPortAdapter` 在 PostgreSQL 中锁定 Run，保存 admission/cancellation epoch 和 active dispatch fencing token，并以独立事务创建 lease、提交终态或拒绝过期 fence。

`V41__m2_2_tool_sql_invocation_control.sql` 为 `tool_calls` 和 `sql_query_audits` 追加请求/结果摘要、唯一幂等索引、pending/leased/terminal 执行状态、owner token、deadline 和 fence 快照。历史终态按已有 status 回填；`unknown` 不作为可重放终态，必须人工对账。V41 validation 和 rollback 文件只读，不执行删除或回滚结构。

本轮 application 定向测试覆盖 SQL 审计 claim 复用、完成事实重放、lease 竞争错误码；infra migration 契约测试覆盖新增列、索引、约束和只读 companion。2026-11-12 已在本地 Docker PostgreSQL `FoodMate` 数据卷执行 V41 并通过 validation：新增字段、索引和约束全部存在，历史 `tool_calls=29`、`sql_query_audits=128` 保留，当前 leased invocation 为 `0`。迁移后的 Java `cloud_primary / deepseek-ai/DeepSeek-V4-Flash` 配置预检和 SQL Agent 脚本契约检查通过，但真实业务请求需要管理员会话，当前未执行付费 E2E；容器已恢复 `.env` 默认的付费关闭状态。任何其他启用新 Java 镜像的环境仍必须先执行 V41 并通过 validation。

## 15. Redis 准入过期租约恢复基线增量

JVM 异常退出时，Redis active lease 会自然过期，不能依赖原进程发送 release 事件。Java `RuntimeAdmissionReconciler` 现在每轮定时调用 `AgentAdmissionService.promoteQueued()`；Redis Lua promotion 先清除过期 active 成员和过期 queued permit，再按 global/user 容量原子提升 queued Run 并创建新 lease。`releaseAndPromote` 与定时 promotion 复用同一候选处理逻辑，避免两条路径产生不同的容量判断。

Redis promotion 完成后，Reconciler 以幂等方式调用 PostgreSQL `promoteOutboxes`；如果 JVM 在 Redis 与 PostgreSQL 之间停止，后续 `reconcilePromotedQueueRows()` 会依据 Redis active permit 补写 outbox。该迭代没有新增数据库迁移，也没有改变 V1 消息字段、Run 状态或 Redis key 结构。

2026-11-12 在本地 Docker Redis logical DB 15 执行 `M14AdmissionConcurrencyE2ETest`，`10/10` 通过，新增场景验证 active lease 过期后不发送 release 事件仍可提升 queued Run，且 active/global 计数和旧 permit 清理符合预期。该结果是单 Redis 本地恢复证据，不代表生产级长压、多实例容量、Redis 故障注入或长期防饥饿已完成。

## 16. 超时终态竞态的 promotion outbox 补偿

`RuntimeAdmissionReconciler.fail` 在 `failRun` 返回 `0` 时表示 Run 已由其他事务完成终态裁决，但该路径仍需要释放 Redis 准入。若 `releaseAndPromote` 在释放过程中提升了 queued Run，Reconciler 现在立即调用 `promoteOutboxes` 补写 promotion outbox；这与定时过期租约 promotion 的幂等写入规则一致，避免 Redis permit 与 PostgreSQL Outbox 事实短暂分叉。

新增 `RuntimeAdmissionReconcilerTest.terminalRaceStillPublishesPromotedOutbox` 覆盖该竞态。2026-11-12 定向测试 `1/1`、application 全量 `347/347`、全量 `verify -Palibaba-code-style` 和 Docker Compose healthy 检查均通过。

## 17. Runtime 自动恢复低基数指标

`RuntimeCheckpointRecoveryReconciler` 继续使用 `FOODMATE_AGENT_AUTO_RECOVERY_ENABLED` 作为显式开关。本轮为 stale `tool_wait` checkpoint 扫描增加 `AgentOperationMetrics`：批次当前深度写入 `foodmate.agent.queue.depth`，每个候选以固定标签记录 `accepted/candidate`，恢复成功记录 `success/recovered`，校验拒绝记录 `failed/recovery_error`，并对单候选恢复记录耗时百分位。标签不包含 `run_id`、digest、异常正文或其它动态业务值。

新增 `RuntimeCheckpointRecoveryReconcilerTest` 覆盖两候选一成功一拒绝的指标计数、队列深度和关闭开关不读取存储；2026-11-12 定向测试 `5/5`、application 全量 `349/349`、全量 `verify -Palibaba-code-style` 均通过。生产启用开关、告警阈值和长时间故障恢复仍需单独验收。

## 18. Redis admission 深度快照与低基数指标

`AdmissionCoordinationPort.snapshot` 和 `AgentAdmissionService.snapshot` 只返回 Redis global active 与 queued 的数量。Redis adapter 使用原子 Lua 脚本清理过期 active 成员和过期 queued permit 后计算深度，避免 Reconciler 读取到已过期租约或排队许可。

`RuntimeAdmissionReconciler` 在 promotion 对账后写入 `foodmate.agent.queue.depth`：`transport=local`、`operation=admission`、`result=leased|pending`、`reason=queue_depth`。指标标签不包含 Run、用户、Session 或 Redis key 等动态业务标识；协调不可用时沿用已有忽略并继续数据库超时扫描的路径。本轮没有新增 migration，也没有改变 permit key、Run 状态或 V1 消息字段。

新增应用测试覆盖 active/queued 快照指标，真实 Redis `M14AdmissionConcurrencyE2ETest` 新增过期清理快照场景。生产级长压、多实例容量、Redis 故障注入和长期防饥饿仍未由本轮证据覆盖。

2026-11-12 验证：应用定向测试 `5/5`、application 全量 `350/350`、真实 Redis `M14AdmissionConcurrencyE2ETest` `11/11` 通过；全量 `verify -Palibaba-code-style` 的 shared `15`、infra `141`（跳过 `24` 个环境依赖测试）、api `100`、bootstrap `64`（跳过 `42` 个环境依赖测试）均通过，Spotless、Alibaba Checkstyle 和 ArchUnit 通过。Docker Compose 依赖保持 healthy。

## 19. 取消 drain 超时收敛基线增量

本轮提交在 Java 控制面补齐取消 drain 的最终收敛：

- `CancellationRepository.findDrainExpired` 只读取状态为 `requested`、`dispatched`、`acknowledged` 且 Run 仍为非终态的记录；以 `requested_at` 加环境超时作为扫描边界。
- `RuntimeAdmissionReconciler` 先执行 `failRun(RUNTIME_CANCEL_DRAIN_TIMEOUT)`、dispatch/outbox 失效、`run.failed` SSE outbox 和 Redis release/promotion，再幂等执行 cancellation `markFailed`。`failRun` 已由 boolean 结果区分“本次事务赢得终态”与“其他事务已先裁决”，避免错误覆盖取消记录。
- 合法 `run.completed`、`run.failed`、`run.cancelled` 事件都会调用 `resolveCancel`；`run.cancel_acknowledged` 仍保持中间态。
- 未新增 migration；当前实现复用 V4 已有 `requested_at` 和 `failed` 状态。取消 deadline 没有单独落列，生产切换前必须验证配置漂移、消息延迟、Runtime 异常和多实例竞争。

定向证据：`RuntimeAdmissionReconcilerTest` `3/3`，`CancellationMapperContractTest` 与 `V1RuntimeEventMapperContractTest` 共 `4/4` 通过。生产级长稳、跨实例取消竞态和 Broker/Runtime 故障注入仍属于后续门禁。

