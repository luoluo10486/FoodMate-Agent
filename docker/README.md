# FoodMate 本地基础设施

`compose.yml` 是本项目本地基础设施的统一入口。PostgreSQL、Redis 和 MinIO 是三个独立容器，加入同一个 `foodmate` 网络并由同一个 Compose 项目管理；它们不应合并成单个容器。

从项目根目录启动：

```powershell
docker compose --env-file .env -f docker/compose.yml up -d
docker compose --env-file .env -f docker/compose.yml ps
```

首次启动后创建私有头像/导出 Bucket（已在当前本地环境执行）：

```powershell
docker run --rm --network foodmate `
  -e MC_HOST_local="http://${MINIO_ROOT_USER}:${MINIO_ROOT_PASSWORD}@foodmate-minio:9000" `
  minio/mc:latest mb --ignore-existing local/${MINIO_BUCKET}
```

Bucket 保持 private；应用只使用短时签名 URL，不把永久 MinIO 地址写入数据库。

停止服务但保留数据：

```powershell
docker compose --env-file .env -f docker/compose.yml down
```

默认数据卷为 `foodmate-postgres-data`、`foodmate-redis-data` 和 `foodmate-minio-data`。数据库 DDL 仍按 `script/sql/FoodMate` 下的人工 SQL 执行，Compose 不会自动启用 Flyway 或自动修改业务表。

配置模板见 `.env.example`。真实 `.env` 只保存在本机并被 Git 忽略。

## 应用容器

构建并启动 Java 控制面与 Java Agent Runtime：

```powershell
docker compose --env-file .env -f docker/compose.yml up -d --build foodmate
docker compose --env-file .env -f docker/compose.yml ps foodmate
docker compose --env-file .env -f docker/compose.yml logs -f foodmate
```

Java 容器使用 `local` profile，Runtime 和知识 Worker 由同一 Java 进程装配。按示例配置中的 deterministic 路由启动时，不会调用付费模型或 Embedding 服务；若启用 Java HTTP provider，分析请求会调用配置的云模型。应用容器不会自动执行 `script/sql/FoodMate` 迁移，迁移必须按版本人工执行并记录。

三个旧 HTTP Runtime 兼容入口（JavaRuntime、Gateway、Proposal）默认关闭。Compose 通过
`FOODMATE_RUNTIME_LEGACY_HTTP_ENABLED=false` 保持 Java 控制面只暴露正式
RocketMQ 业务通道；MQ 不可用时不会自动回退 HTTP。只有兼容契约测试或人工回滚窗口
才允许在当前 PowerShell 或被忽略的 `.env` 中显式设置为 `true`，并在窗口结束后重新创建
`foodmate` 容器恢复关闭状态：

```powershell
$env:FOODMATE_RUNTIME_LEGACY_HTTP_ENABLED = "true"
docker compose --env-file .env -f docker/compose.yml up -d --force-recreate foodmate

# 契约测试或人工回滚窗口结束后
$env:FOODMATE_RUNTIME_LEGACY_HTTP_ENABLED = "false"
docker compose --env-file .env -f docker/compose.yml up -d --force-recreate foodmate
Remove-Item Env:FOODMATE_RUNTIME_LEGACY_HTTP_ENABLED -ErrorAction SilentlyContinue
```

开启窗口时必须记录开启时间、调用方、回滚原因和关闭结果，不得将该开关作为默认部署参数。

容器内 readiness：

```powershell
Invoke-WebRequest http://localhost:8080/actuator/health/readiness
Invoke-WebRequest http://localhost:8080/actuator/health/readiness
```

readiness 组包含 `readinessState` 和 `foodmateReadiness`：PostgreSQL 与 MinIO 始终检查；开启 Redis admission 时检查 Redis `PING`；使用 RocketMQ transport 时检查 command Topic 的可发布队列。未启用的依赖显示为 `SKIPPED`，已启用依赖不可用时顶层 `status` 为 `DOWN`。Compose 健康检查只接受响应顶层 `status=UP`。

本地 `local` profile 默认暴露 `/actuator/metrics` 和 `/actuator/prometheus`，指标标签只包含固定的 `application`。`prod` profile 默认只暴露 `health,info`；需要接入内部监控时，必须同时设置 `FOODMATE_MANAGEMENT_ENDPOINTS=health,info,prometheus` 和 `FOODMATE_MANAGEMENT_PROMETHEUS_ENABLED=true`，并在部署网络层限制抓取来源。不要使用 `*` 暴露全部 Actuator 端点。

### Prometheus 告警

仓库提供默认告警规则 `docker/prometheus/foodmate-agent-runtime-alerts.yml`，覆盖 Eval 失败率、Eval 降级率、Eval P95 延迟、待处理队列深度和 Agent 操作失败率。规则使用 `application`、`transport`、`operation` 等既有低基数标签，不读取或要求业务请求标识；失败率表达式带有低流量保护，避免单个失败请求在无流量窗口内触发告警。

外部 Prometheus 部署时，将该文件加入 `rule_files`，并让 Prometheus 通过内部网络抓取生产应用的 `/actuator/prometheus`。生产应用必须同时设置 `FOODMATE_MANAGEMENT_ENDPOINTS=health,info,prometheus` 和 `FOODMATE_MANAGEMENT_PROMETHEUS_ENABLED=true`，再由网络 ACL 限制抓取来源；Compose 不会自动启动 Prometheus 或自动加载告警规则。规则中的阈值是上线前的默认运维基线，必须结合 staging 基线、业务峰值和容量演练调整，不能单独作为生产发布通过证据。

规则契约可在仓库根目录执行：

```powershell
pwsh -NoProfile -File script/ops/prometheus-alert-rules.tests.ps1
```

本地只做静态契约检查；若环境安装了 `promtool`，脚本会额外执行 `promtool check rules`。告警触发后的第一步应查看 readiness、应用日志、操作失败原因和队列所属操作，再按发布/故障手册处理；不得通过删除数据卷、清空队列或绕过 Java Runtime 解决积压。

### 模型成本账单抽样对账

供应商账单抽样对账入口为 `script/ops/model-cost-billing-reconciliation.ps1`。输入 CSV 必须包含 `provider_code`、`model_name`、`price_version`、`currency`、`billed_cost`、`period_start` 和 `period_end`；脚本按 provider/model/price_version/currency 与 PostgreSQL `model_usage_logs` 的成功/降级调用聚合比较，并检查对应价格版本和 `model.price.create` 成功审计是否存在。金额差异使用显式 `-Tolerance`，默认 `0.01`，不把四舍五入差异静默当作一致。

先只做账单文件预检：

```powershell
pwsh -NoProfile -File script/ops/model-cost-billing-reconciliation.ps1 `
  -BillingFile .\billing-sample.csv `
  -From 2026-11-01T00:00:00Z `
  -To 2026-11-02T00:00:00Z `
  -ValidateOnly
```

目标环境执行只读对账时移除 `-ValidateOnly`，脚本默认只连接本地 `foodmate-postgres` 和 `FoodMate` 数据库，并拒绝 production/staging 数据库名；退出码为 `0` 才表示所有样本匹配，`2` 表示需要人工处理。脚本不打印账单原文、Prompt、用户标识或密钥，不执行迁移、写入、删除、清空队列或修改 Docker 数据卷。真实账单文件、供应商后台授权和人工复核结论不得提交仓库。

契约检查：

```powershell
pwsh -NoProfile -File script/ops/model-cost-billing-reconciliation.tests.ps1
```

Java Runtime 的 planner、composer、eval 和 SQL 只复用 Java 模型治理路由；默认使用 deterministic provider。要启用真实 LLM，请在被忽略的根目录 `.env` 中设置 `FOODMATE_DOCKER_MODEL_HTTP_ENABLED=true`、provider/model、端点、API Key 和已审计价格配置。宿主机的同名非 Docker 变量不会自动进入容器，容器也不会从源码或镜像读取凭据。

应用容器不会自动执行数据库迁移。启动前应确认 V16-V29 已按 `script/sql/FoodMate` 的顺序实际执行，启动后检查 Java readiness，以及应用日志中的 Outbox/Runtime/Knowledge Worker 状态。修改 Java 源码后必须重新执行 `up -d --build foodmate`，仅重启不会更新镜像内容。停止时使用 `docker compose ... down` 保留数据卷，除非明确需要销毁本地卷并另行确认。

### M3 清理执行门禁

数据库、对象和向量硬删除由 Java 清理执行器负责，但必须同时满足策略表的
`hard_delete_enabled=true`、`FOODMATE_RETENTION_EXECUTION_ENABLED=true` 和
`FOODMATE_RETENTION_EXECUTION_BACKUP_VERIFIED=true`。最后一个开关只能在
`script/sql/FoodMate/backup-restore.ps1` 完成非生产本地数据库备份、隔离库恢复和
`validation.sql` 校验后设置；默认值为 `false`。未完成备份证明时，执行器不会领取
任何清理任务。修改开关后使用 `up -d --force-recreate foodmate`，不要只执行
`restart`。

## M2-1 RAG

默认 `FOODMATE_DOCKER_RAG_MODE=stub`，只使用 Redis 隔离前缀保存确定性关键词索引，不连接 Milvus，也不读取 embedding API Key。Docker Compose 宿主侧统一使用 `FOODMATE_DOCKER_RAG_*`，避免根目录 `.env` 中的非 Docker 配置意外进入容器。

需要验证向量索引业务路径时，使用 `FOODMATE_DOCKER_RAG_MODE=local` 和
`FOODMATE_DOCKER_RAG_EMBEDDING_PROVIDER=deterministic`。此模式使用本地确定性向量并写入 Compose 的 Milvus：

```powershell
docker compose --env-file .env -f docker/compose.yml up -d milvus
```

无需真实模型或付费 embedding 服务。Compose 网络内的 Java Runtime 使用
`http://milvus:19530`；宿主机启动的 Java 进程则使用
`http://localhost:19530`。Milvus 集合维度必须与 Embedding 请求维度一致；已有集合维度不一致时会失败关闭。

local 模式的 Java 索引消费者会在订阅索引 Topic 前探测 Milvus 的
`/healthz`（默认从 `FOODMATE_RAG_MILVUS_URI` 的 `19530` 端口推导为 `9091`），
直到 readiness 成功或达到 `FOODMATE_RAG_MILVUS_READY_TIMEOUT_SECONDS`；stub 模式不执行该探测。
自定义探针地址时设置 `FOODMATE_RAG_MILVUS_HEALTH_URL`。

Compose 还会把 local 模式所需的预算、价格版本、Embedding 向量维度和 deterministic 向量维度分别传入
`foodmate`。默认仍是 `stub`，因此不启动 Milvus 也不会连接它；切换到
`local` 时必须显式启动 Milvus，并保持 collection 名称与隔离环境一致：

```powershell
$env:FOODMATE_DOCKER_RAG_MODE = "local"
$env:FOODMATE_DOCKER_RAG_EMBEDDING_PROVIDER = "deterministic"
$env:FOODMATE_DOCKER_RAG_MILVUS_URI = "http://milvus:19530"
$env:FOODMATE_DOCKER_RAG_MILVUS_COLLECTION = "foodmate_knowledge_chunks_local"
docker compose --env-file .env -f docker/compose.yml up -d milvus foodmate
```

切换真实 OpenAI-compatible embedding 时，将 `FOODMATE_DOCKER_RAG_EMBEDDING_PROVIDER` 改为 `openai-compatible`，并显式配置 Java RAG adapter 所需的 endpoint、API Key、model、预算和价格版本；缺少任一配置不会回退到 stub 或 deterministic。Java Knowledge Worker 由 `foodmate` 服务启动，Compose 不自动执行数据库迁移。

如果 Docker Desktop 所在网络要求通过出站代理访问 SiliconFlow，可只给
`foodmate` 配置 `FOODMATE_DOCKER_HTTP_PROXY` 和
`FOODMATE_DOCKER_HTTPS_PROXY`，并保留 `FOODMATE_DOCKER_NO_PROXY` 中的 Compose
服务名。代理默认留空；不要把代理凭据写入 Git，也不要把代理用于 PostgreSQL、Redis、
RocketMQ、MinIO 或 Milvus 的内部访问。修改后使用 `up -d --force-recreate foodmate`，
再执行带 `-ExecuteRequest` 的 smoke 才会验证真实请求。

SiliconFlow 可使用 `BAAI/bge-m3` 或 `Qwen/Qwen3-Embedding-0.6B`。分别设置 `FOODMATE_DOCKER_RAG_EMBEDDING_PROFILE=bge-m3` 或 `qwen3-embedding-0.6b`，这两个已验证 profile 默认使用 1024 维；其他 OpenAI-compatible 模型必须设置准确的 `FOODMATE_DOCKER_RAG_EMBEDDING_DIMENSIONS`。deterministic provider 只读取 `FOODMATE_DOCKER_RAG_DETERMINISTIC_DIMENSION`。为不同模型使用独立的 `FOODMATE_DOCKER_RAG_MILVUS_COLLECTION`；Embedding 的 `FOODMATE_DOCKER_RAG_EMBEDDING_API_KEY` 必须在被忽略的本地 `.env` 或 Secret Store 中单独显式配置，不能从 Chat provider 变量继承，也不能提交到仓库。请求维度和已有 Milvus collection schema 必须一致，切换模型时必须切换 collection 并重新索引。

Java `foodmate` 容器 smoke 入口会先检查 Java readiness 和容器内的 RAG profile，也可以只验证一个 profile：

```powershell
 .\script\local\siliconflow-docker-embedding-smoke.ps1 -EmbeddingProfile bge-m3
 .\script\local\siliconflow-docker-embedding-smoke.ps1 -EmbeddingProfile qwen3-embedding-0.6b
```

该入口从 `foodmate` Java 容器环境读取 endpoint、model 和 API Key，不打印密钥，也不接受命令行密钥参数；真实调用前必须使用已轮换的供应商密钥。`-ExecuteRequest` 只验证 OpenAI-compatible `/embeddings` 协议，不绕过 Java Runtime 的模型治理。

当前验证口径（2026-11-13）：Java `foodmate` 容器已完成 `Qwen/Qwen3-Embedding-0.6B` 真实 Embedding provider smoke，并在正式公共知识批次中完成 Embedding -> Milvus -> Java 结果回写 -> 发布可见性 -> 公共检索闭环；Chat provider smoke 同步通过。该证据只证明本机单次请求和受控业务闭环，不代表供应商长稳、正式价格/账单对账或生产 RAG 治理完成。D112/D114 的历史凭据和 401 结果保留为历史审计事实，不能与当前成功证据混用。

#### Docker 真实密钥注入与重建

根目录 `.env` 只作为 Compose 的非敏感配置输入。真实密钥不要写入仓库或复制到命令行参数；在 Windows 本地联调时，可以仅注入当前 PowerShell 进程，Compose 会优先使用进程环境变量：

```powershell
$secureEmbeddingKey = Read-Host "SiliconFlow Embedding API Key" -AsSecureString
$embeddingKeyPtr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureEmbeddingKey)
try {
    $env:FOODMATE_DOCKER_RAG_EMBEDDING_API_KEY = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($embeddingKeyPtr)
} finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($embeddingKeyPtr)
}

docker compose --env-file .env -f docker/compose.yml up -d --build --force-recreate foodmate
Invoke-WebRequest http://localhost:8080/actuator/health/readiness

Remove-Item Env:FOODMATE_DOCKER_RAG_EMBEDDING_API_KEY
```

Chat 密钥使用独立的 `FOODMATE_DOCKER_MODEL_PROVIDER_CLOUD_PRIMARY_API_KEY` 注入，不能复用 Embedding 密钥。修改 `.env` 或进程变量后必须重新创建 `foodmate`；单独 `restart` 不会更新容器环境变量。可用 `docker inspect foodmate` 检查 RAG mode、model 和 collection，但不要输出任何 `*_API_KEY`、密码或令牌。

真实业务闭环的付费调用必须单独开启 `FOODMATE_DOCKER_PAID_EXECUTION_ENABLED=true`，并保持最多 4 个场景、累计 5 CNY、无 fallback/自动重试和云 provider 门禁。可先运行 `script/local/paid-cloud-preflight.ps1 -Scenario rag` 做非付费配置校验；只有显式传入 `-ExecutePaid` 才会在当前脚本进程内启用容器门禁并重建 Runtime。预检只输出模型、状态和配置是否存在，不输出密钥，也不等同于业务链路完成。

#### 真实 RAG 业务闭环验收入口

`script/local/real-rag-e2e.ps1` 是受限的 R1 业务验收入口，不承担压测、长稳、组件重启、ACK 丢失或重复投递故障矩阵。无参数执行只做 Compose、Java readiness、真实 RAG 配置和付费门禁预检，不登录、不上传文件、不调用云模型：

```powershell
.\script\local\real-rag-e2e.ps1
```

显式执行真实付费闭环前，管理员账号和密码只能注入当前 PowerShell 进程；不要作为脚本参数、命令行参数或日志内容传递。脚本会使用 `.env` 中已经配置的 Chat/Embedding Key，自动将 Docker 运行时置为真实 local 模式，单轮最多 1 个场景、预算上限 5 CNY、禁止自动重试，并在默认结束路径软删除本轮文档和会话：

```powershell
$env:FOODMATE_E2E_ADMIN_USERNAME = Read-Host "FoodMate admin username"
$securePassword = Read-Host "FoodMate admin password" -AsSecureString
$passwordPtr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($securePassword)
try {
    $env:FOODMATE_E2E_ADMIN_PASSWORD = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($passwordPtr)
} finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($passwordPtr)
}
try {
    .\script\local\real-rag-e2e.ps1 -ExecutePaid
} finally {
    Remove-Item Env:FOODMATE_E2E_ADMIN_USERNAME,Env:FOODMATE_E2E_ADMIN_PASSWORD -ErrorAction SilentlyContinue
}
```

入口会验证批次上传、Java Index Outbox/RocketMQ、Java 解析和真实 Embedding/Milvus、Java 结果回写、批次 SSE、显式发布、公共检索、真实 Chat AgentRun、`run.completed` 引用、SSE `Last-Event-ID` 回放，以及下线后的不可检索。默认使用 3 份隔离 Markdown 样例；也可通过 `-DocumentPaths` 传入 1 至 5 个不超过 20 MB 的 PDF/DOCX/Markdown/TXT 文件。脚本只输出脱敏状态、模型标识、数量和稳定错误摘要，不输出 API Key、密码、Prompt、回答、原文、对象键或供应商原始响应。

两个 Embedding profile 是互斥的运行配置，不会混写同一 collection。切换时先选择一个 profile 和对应 collection，重新创建 Runtime，并对需要检索的文档重新索引；旧 collection 可保留用于回滚或在确认无引用后单独清理。

#### 真实餐食计划业务闭环验收入口

`script/local/real-meal-plan-e2e.ps1` 是受限的 R3 业务验收入口。无参数执行只检查 Compose、Java readiness、Java Chat 的 `high` 档云路由和付费门禁，不登录、不创建 Run、不调用模型：

```powershell
.\script\local\real-meal-plan-e2e.ps1
```

真实执行必须显式传入 `-ExecutePaid`，管理员账号和密码只能从当前 PowerShell 进程的
`FOODMATE_E2E_ADMIN_USERNAME`、`FOODMATE_E2E_ADMIN_PASSWORD` 读取。入口固定为一个
`meal-plan` 场景，累计预算上限 5 CNY，关闭 fallback 和自动重试。它通过真实
`POST /api/chat/runs` 创建 AgentRun，然后读取
`GET /api/agent-runs/{runId}/stream`，断言云模型生成 `run.clarification_requested`、
`meal_plan.save_plan` 确认请求，再以同一份 `{"plan": ...}` 调用 approval confirm/execute。

```powershell
$env:FOODMATE_E2E_ADMIN_USERNAME = Read-Host "FoodMate admin username"
$securePassword = Read-Host "FoodMate admin password" -AsSecureString
$passwordPtr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($securePassword)
try {
    $env:FOODMATE_E2E_ADMIN_PASSWORD = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($passwordPtr)
} finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($passwordPtr)
}
try {
    .\script\local\real-meal-plan-e2e.ps1 -ExecutePaid
} finally {
    Remove-Item Env:FOODMATE_E2E_ADMIN_USERNAME,Env:FOODMATE_E2E_ADMIN_PASSWORD -ErrorAction SilentlyContinue
}
```

成功条件是 Java 返回 `saved` 的 `meal_plan`、已绑定的购物清单，以及从同一
AgentRun 的 SSE 回放得到唯一 `run.completed`，终态中的计划 ID 必须与 Java 执行结果一致。
默认只软删除本轮计划和自动创建的会话；`-KeepData` 仅用于明确需要保留业务证据的单轮执行。
入口是业务正确性检查，不执行压测、组件重启、ACK/重复投递故障注入、备份恢复或生产操作。

#### 真实饮食记录业务闭环验收入口

`script/local/real-food-log-e2e.ps1` 是受限的 R2 业务验收入口。无参数执行只检查 Compose、Java readiness、Java Chat 的 `high` 档云路由和付费门禁，不登录、不创建 Run、不调用模型：

```powershell
.\script\local\real-food-log-e2e.ps1
```

真实执行必须显式传入 `-ExecutePaid`，管理员凭据只能从当前 PowerShell 进程的
`FOODMATE_E2E_ADMIN_USERNAME`、`FOODMATE_E2E_ADMIN_PASSWORD` 读取。入口固定为一个
`food-log` 场景，累计预算上限 5 CNY，关闭 fallback 和自动重试。脚本通过真实
`POST /api/chat/runs` 创建 AgentRun，读取
`GET /api/agent-runs/{runId}/stream`，断言云模型生成 `food_log_writer` 的
`run.clarification_requested`，再将安全的餐食时间、餐次、备注和食材参数同时传给
approval confirm/execute。

成功条件是 Java 返回绑定当前 Run 的 `food_log`，至少一条食材营养状态为 `matched`，并从同一 Run 的 SSE 回放得到唯一 `run.completed`，终态中的记录 ID 必须与 Java 执行结果一致。默认只软删除本轮饮食记录和自动创建的会话；`-KeepData` 仅用于明确需要保留业务证据的单轮执行。入口是业务正确性检查，不执行压测、组件重启、ACK/重复投递故障注入、备份恢复或生产操作。

#### 真实 SQL Agent 业务闭环验收入口

`script/local/real-sql-agent-e2e.ps1` 是受限的 R4 只读 SQL Agent 验收入口。无参数执行只检查 Compose 配置、Java readiness、SQL Planner/Composer 的真实云路由和付费门禁，不登录、不创建 Run、不调用模型：

```powershell
.\script\local\real-sql-agent-e2e.ps1
```

真实执行必须显式传入 `-ExecutePaid`。管理员账号和密码只能从当前 PowerShell 进程的
`FOODMATE_E2E_ADMIN_USERNAME`、`FOODMATE_E2E_ADMIN_PASSWORD` 读取，不能作为脚本参数或写入日志。脚本固定一个 `sql-agent` 场景、累计预算上限 5 CNY、要求 `cloud_primary`、关闭 fallback 和自动重试；Chat Key 继续由本地忽略的 `.env` 供 Compose 注入：

```powershell
$env:FOODMATE_E2E_ADMIN_USERNAME = Read-Host "FoodMate admin username"
$securePassword = Read-Host "FoodMate admin password" -AsSecureString
$passwordPtr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($securePassword)
try {
    $env:FOODMATE_E2E_ADMIN_PASSWORD = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($passwordPtr)
} finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($passwordPtr)
}
try {
    .\script\local\real-sql-agent-e2e.ps1 -ExecutePaid
} finally {
    Remove-Item Env:FOODMATE_E2E_ADMIN_USERNAME,Env:FOODMATE_E2E_ADMIN_PASSWORD -ErrorAction SilentlyContinue
}
```

入口验证真实 Chat -> SQL Planner -> `time_parser`/`database_query` -> Java Schema/AST/用户范围/只读 Guard -> PostgreSQL SQL 审计 -> Composer -> `run.completed`/SSE，并使用 `Last-Event-ID` 回放终态。输出只包含脱敏状态、模型标识、工具名、审计计数和 SSE 数量，不包含 API Key、密码、Prompt、完整回答或 SQL 原文；默认只软删除本轮会话。该入口只验收业务正确性，不执行压测、组件重启、ACK/重复投递故障注入、备份恢复或生产操作。

## RocketMQ

`rocketmq-namesrv` + `rocketmq-broker` 是 Java 控制面与 Java Runtime 的异步主通道（[ADR-0005](../docxs/决策/ADR-0005-RocketMQ异步主通道.md)）。本地只部署单 NameServer + 单 Broker，不配置集群、TLS 或 ACL。

```powershell
docker compose --env-file .env -f docker/compose.yml up -d rocketmq-broker
docker compose --env-file .env -f docker/compose.yml up rocketmq-init
```

`rocketmq-init` 是一次性容器，创建 9 个业务 Topic 与 10 个 consumer group 后退出；可重复执行。它共享 Broker 的网络命名空间，因此 `mqadmin` 的 `127.0.0.1:10911` 与 Broker 注册到 NameServer 的地址一致。9 个业务 Topic 包含 4 个 Agent Topic、2 个知识索引 Topic、1 个可见性 Topic 和 2 个清理 Topic；清理 Topic 分别是 `foodmate-knowledge-purge-v1` 与 `foodmate-knowledge-purge-result-v1`。

初始化脚本默认有 300 秒总截止时间。`mqadmin` 的写操作默认限制为 30 秒，Topic/group/status 读取默认限制为 15 秒；超时先发送 `TERM`，3 秒后发送 `KILL`，并由退出陷阱清理临时文件。已存在的 Topic 和 consumer group 只做读取校验，不重复更新。可以在 `.env` 中调整 `FOODMATE_ROCKETMQ_INIT_TIMEOUT_SECONDS`、`FOODMATE_ROCKETMQ_MQADMIN_TIMEOUT_SECONDS`、`FOODMATE_ROCKETMQ_MQADMIN_READ_TIMEOUT_SECONDS` 和 `FOODMATE_ROCKETMQ_MQADMIN_KILL_GRACE_SECONDS`。脚本超过截止时间或最终 Topic 列表为空会以非零状态退出，`foodmate` 会继续保持在 `service_completed_successfully` 依赖门禁之后，不会误启动。

Broker 关闭了 `autoCreateTopicEnable` 与 `autoCreateSubscriptionGroup`，所以**消费组也必须预先创建**——用未登记的消费组订阅会静默收不到消息。其中 `foodmate-selftest-v1` 专供自动化测试，避免测试挪动 Java 正式消费组的位点。

三个约束容易踩坑：

1. **Topic 名不能带点号。** Broker 强制 `^[%|a-zA-Z0-9_-]+$`，`foodmate.agent.command.v1` 会被拒绝，因此契约统一使用 `foodmate-agent-command-v1` 这种连字符命名。
2. **数据目录属主。** 镜像里没有 `/home/rocketmq/{store,logs}`，Docker 建命名卷时用 root 创建目录，而进程以 uid 3000 运行。`rocketmq-prepare` 一次性容器负责 `chown`，namesrv/broker 依赖它成功退出后才启动。
3. **`brokerIP1` 必须匹配运行模式。** Compose 默认让 Java 容器使用 `foodmate-rocketmq-broker`，不要改成宿主机旧 IP。若 Java 改为宿主机运行，需要在当前 PowerShell 进程中显式设置 `FOODMATE_DOCKER_ROCKETMQ_BROKER_IP1` 为宿主机可达地址后再重建 Broker；不能填容器重启后变化的临时 IP。

M14 RocketMQ 传输测试的消费者也应在 `foodmate` 网络中启动。宿主机 JVM 会读取 NameServer 返回的 `brokerIP1`，默认值 `foodmate-rocketmq-broker` 只能在 Compose 网络内解析；不要用宿主机直接启动的 Maven 命令替代该测试。仓库根目录 `README.md` 提供了可复制的 Docker Maven 命令。

Broker 重启后消息保留（`foodmate-rocketmq-broker-store` 命名卷 + `SYNC_FLUSH`）：

```powershell
docker exec foodmate-rocketmq-broker sh -c "/home/rocketmq/rocketmq-5.2.0/bin/mqadmin topicStatus -n foodmate-rocketmq-namesrv:9876 -t foodmate-agent-command-v1"
```

重启前后 `Max Offset` 应保持一致。
