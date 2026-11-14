# FoodMate

## Security checks

Run the local high-confidence secret and repository hygiene check with:

```powershell
.\script\security\security-scan.ps1
```

Optional dependency checks are explicit because they may need network access and vulnerability
databases: add `-RunNpmAudit` or `-RunMavenDependencyCheck`. Maven dependency-check uses a
180-second timeout by default; a timeout or non-zero exit fails the scan instead of being reported
as passed. Override it with `-MavenDependencyCheckTimeoutSeconds` when the target environment
needs a different bound. Use `-MavenDependencyCheckOffline` for an explicitly cached database run;
use `-MavenDependencyCheckDataDirectory` to isolate the cache when the shared Maven data directory
has a stale update lock. Offline mode still fails when the local vulnerability database is missing.
Use `-Strict` in a CI/security gate so missing scanners are failures. Never put real provider keys
in the repository; use an ignored `.env` file or the runtime secret store.

FoodMate 是面向饮食记录、营养分析与备餐规划的任务型 Agent 产品。它不提供医疗诊断、治疗、处方或紧急健康决策；涉及高风险健康判断时，系统应安全降级并提示用户咨询医生或注册营养师。

## 项目架构

![FoodMate 当前架构](./docxs/架构/图/FoodMate当前架构.svg)

核心边界：

- `foodmate-ui` 负责用户界面、认证交互、SSE 展示以及追问/写确认状态。
- Java 控制面是用户、授权、饮食业务数据、工具执行、写确认和审计的唯一权威。
- Java Agent Runtime 负责受控 Agent 编排、模型适配、RAG Worker 与结果组装，不能直连 FoodMate 业务数据库；当前运行时迁移的边界和阶段见 [Java Agent Runtime 改造实施方案](./docxs/架构/Java-Agent-Runtime改造实施方案.md)。LangGraph 只属于未落地的历史预研状态，当前状态机使用 Java 固定节点实现。
- PostgreSQL 是业务真值；Redis 保存协调、租约和 checkpoint 等技术状态；RocketMQ 提供至少一次异步传输。

![FoodMate Agent 运行闭环](./docxs/架构/图/FoodMateAgent运行闭环.svg)

完整的边界、状态机、预算、Eval、写确认与退回规则见：[Java Agent Runtime 改造实施方案](./docxs/架构/Java-Agent-Runtime改造实施方案.md)、[架构总览](./docxs/架构/架构总览.md)、[M1-5 实施方案](./docxs/项目/M1-5核心饮食业务与写确认实施方案.md)、[ADR-0005](./docxs/决策/ADR-0005-RocketMQ异步主通道.md)。秋招面试可直接使用：[FoodMate 秋招面试资料](./docxs/面试/FoodMate秋招面试资料.md)。

## 当前真实状态（2026-11-13）

以下仅记录已经运行验证的事实；“已实现”不等于已经完成完整生产闭环。

> **公共知识索引状态口径**：D174 已将正式批次 `354847677655027712` 的 9 份 WHO 资料按 K2 规则使用真实 `local + openai-compatible` 重建，9/9 条目为 `indexed`，PostgreSQL 活动 chunk `49`，Milvus `foodmate_knowledge_chunks_qwen3_embedding_0_6b` 中对应实体 `49` 个，Java 公共检索返回安全引用；Embedding 使用 `Qwen/Qwen3-Embedding-0.6B`，供应商回报 `3,088` token、成本 `0.00021616 CNY`。随后通过幂等发布补发可见性投影，Milvus 对应实体全部为 `published`。D174 还完成一次真实 Chat AgentRun，`run.completed` 返回 `4` 条 WHO 引用，Chat 路由为 `cloud_primary/deepseek-ai/DeepSeek-V4-Flash`。这只证明本地单次业务闭环，不代表长稳、性能或生产治理完成。

| 范围 | 已验证事实 |
|---|---|
| 本地基础设施 | Docker 中 PostgreSQL、Redis、MinIO、Milvus、RocketMQ NameServer/Broker 均可 healthy；M2-1 `local-stub` 不依赖 Milvus。 |
| M1-2/M1-3 基础链路 | PostgreSQL E2E 已验证注册、登录、Cookie/CSRF、会话创建、消息持久化和读取；Java 控制面 -> Java Runtime -> SSE 最小闭环已验证。 |
| 异步传输 | Java PostgreSQL Outbox -> RocketMQ -> Consumer 的真实 E2E 已验证 envelope、`request_hash`、`dispatch_id` 与 `run_id`。 |
| Tool/SQL 闭环 | Proposal -> Java Tool Gateway -> 只读 SQL / 审计 -> Result 的真实 E2E 已验证；SQL 失败会记录 `SQL_EXECUTION_FAILED`，重复 Proposal 不重复执行。 |
| SQL Agent 饮食分析 | 已补齐今日热量、近 7 天蛋白质、指定食材出现次数、按实际餐次执行统计的计划完成度和按未勾选明细统计的购物缺项；缺少时间/食材、字段不支持和空结果均有明确澄清或安全空态，Java 继续执行 SQL Schema、用户范围、AST、LIMIT 和审计校验。 |
| M1-5 饮食业务 | 饮食记录创建、查询、编辑、删除、恢复，today/7d/30d 分析，餐食计划生命周期和购物清单已接入 Java/SQL/API；本地 PostgreSQL 当前有 1,000 条 approved/official USDA 食材和 1,518 条 approved USDA foodPortion 换算，规范键、来源 ID 和换算规则均通过校验，matched/pending 分支保持可用。饮食记录与复合菜现在共享中文单位归一化，候选界面展示每 100g 营养摘要。 |
| K4 营养候选确认 | 已完成业务切片 | `GET /api/nutrition-foods/search` 返回受限候选；中文烹饪前缀会归一化，多个生熟/部位候选不会自动猜测，饮食写入支持显式 `nutrition_food_id` 或 `pending_confirmation`；V34 已在本地 PostgreSQL 执行并通过校验。 |
| 营养语义索引 | 1,000 条 approved/official 目录已通过真实 Qwen Embedding 建立独立 Milvus 集合 `foodmate_nutrition_foods`；Runtime 营养检索只返回候选 ID，饮食写入和营养数值仍回源 PostgreSQL 精确匹配。 |
| M1-5 写确认 | `meal_plan.save_plan` 和 `food_log_writer` 的 create/update/delete/restore 已完成 Proposal -> Confirm -> Execute；reject、failed、superseded、revision 冲突、失败回滚/审计和幂等重放已通过真实 PostgreSQL HTTP/RocketMQ 回归。 |
| Agent、Eval 与 RAG | `run.eval_decided`、预算、checkpoint、continuation、追问和安全降级已进入 Java Runtime；公共知识库的批量上传、异步索引、发布可见性和 `public_published` 安全引用代码已完成。Java Worker 支持 Tika、Embedding、内存索引和可选 Milvus；真实 Chat/Embedding 已有单次 Docker provider smoke 和 RAG 业务闭环证据，真实依赖长稳、正式价格审计和生产 RAG 治理仍未完成。 |
| 结构化记忆与上下文 | 已支持稳定偏好、忌口、预算、烹饪能力、用餐时间和回答偏好候选；自然表达覆盖“更倾向于”“不太喜欢”“每天不超过”“每餐以内”“之后用中文”等形式。Java 对来源、类型、敏感内容、同 key 冲突和上下文过滤负责，按意图白名单注入最近 8 条有效消息、摘要和最多 8 条长期记忆。修改、确认和删除会使摘要失效，非法过期时间 fail-closed。今天/这周等一次性要求、完整计划、营养目标和医疗事实不会进入普通长期记忆。 |
| R6 记忆真实回读 | `real-memory-e2e.ps1` 已通过真实 Java `/api/memories` + PostgreSQL 业务验收：修改后的新值可见，过期和删除后的记录均从 API 与 Java 上下文过滤中排除，`memory.update`/`memory.delete` 审计事实闭合；不调用 Chat/Embedding。 |
| 恢复与 M1-6 本地门禁 | 已验证 Runtime readiness、Redis AOF 探针恢复、RocketMQ 重启/Topic 初始化、双 JVM 有界读取和 Java 重启回读；Java、PostgreSQL、Redis、RocketMQ 重启，Outbox/Inbox ACK 丢失，重复 Proposal/Event 和 SSE `Last-Event-ID` 回放共 9 个场景均通过硬门禁，队列基线无增长且无重复副作用。 |
| 前端 | G1-G6 页面代码边界、追问/确认/失败/取消/SSE 状态、真实管理查询和知识库批次/RAG 引用接入已完成；真实聊天历史会话现在会恢复最近 Run 并回放终态引用，管理端 R7 已补齐服务端分页和筛选。2026-09-08 已实际浏览复核饮食记录、摄入分析、餐食规划、知识库、记忆管理和管理概览，桌面关键控件可见，移动视口未发现页面级横向溢出。D182 前端全量业务门禁为 `46` 个测试文件、`306/306` 通过，typecheck 和 build 通过。 |
| M3 数据保留治理 | 管理 API、legal hold、清理 preflight、任务依赖与结果对账的业务门禁已复核；2026-09-08 定向测试 `30/30` 通过。默认硬删除关闭，未执行现有数据实际清理；生产备份/回滚、真实依赖清理演练和运维门禁后置。 |
| Java 回归 | 2026-11-13 全量 `mvnw.cmd -B -ntp verify -Palibaba-code-style` 通过：Shared 15、Application 355、Infrastructure 146（跳过 26 个环境依赖测试）、API 100、Bootstrap 71（跳过 42 个环境依赖测试）；Spotless、Alibaba Checkstyle 和 ArchUnit 均通过。 |
| 本轮容器复核 | Java `foodmate`、PostgreSQL、Redis、RocketMQ、MinIO 和 Milvus 均保持 healthy；readiness 顶层为 `UP`，PostgreSQL/MinIO/Redis/RocketMQ 依赖均为 `UP`，Redis admission active/queue permit 均为 `0`。 |
| Java-only 安全 | Secret 扫描和密钥预检均通过：tracked/working-tree Secret 命中为 `0`，tracked 环境文件为 `0`；本地 JWT 关闭只记录为跳过项，未宣称生产密钥轮换完成。 |

当前不能宣称完成的内容：

- 真实云 embedding/Chat 的长稳、生产 RAG 质量/容量和统一生产 Trace/指标治理。
- 营养目录的人工营养学复核和生产级目录治理仍未完成；复合菜基础闭环已完成，但当前数据库中的本轮复合菜测试记录已全部软删除，不能当作正式可用菜品。当前本地目录已导入 1,000 条可追溯 USDA 食材。
- 生产资源上的长时间压测、P95/P99 容量结论、跨节点故障切换、PostgreSQL 进程故障和持续业务 Agent 流量验证；当前 9 场景证据只覆盖本机单节点 Docker 的受控重启和消息事实重放。
- 供应商正式价格表核准、账单抽样对账、人工 Eval 校准样本、成本异常告警和完整生产监控治理。
- 真实付费 embedding/模型的长稳与成本对账、生产浏览器兼容矩阵和发布级知识库运维验收。

## 2026-09-06 业务闭环收口复核

- 管理端真实模式已覆盖工具注册表、工具调用、用户详情、知识库批次和运行治理的加载中、空数据、接口错误与重试；真实接口无 fixture 回退。知识库批次仍使用真实上传、详情、SSE、失败重试、发布、下线、恢复和软删除接口。
- 聊天页真实模式已消费 `run.completed.citations`，引用区域可展开；SSE 重连继续使用 `Last-Event-ID` 去重。饮食记录、餐食计划、公共知识库 RAG、只读 SQL Agent 和管理核心切片均以业务正确性作为当前完成口径。
- 本次前端集中复核命令为 `cd foodmate-ui; npm.cmd test -- --maxWorkers=1` 和 `npm.cmd run build`，分别得到 `43/43` 测试文件、`264/264` 测试通过及 Vite 构建通过。单 worker 是本机资源受限时的稳定复核方式，不代表性能结论。
- 2026-09-08 D172 集中业务门禁（迁移前双运行时历史快照）：Java `foodmate-shared`/`foodmate-application`/`foodmate-infra`/`foodmate-api` 合计 `457` tests，失败/错误 `0`，Infrastructure 条件跳过 `20`；当时的 Python `246 passed、2 skipped、2 warnings、6 subtests passed`；前端 `46` 个测试文件、`303 passed`，typecheck、build 和 Docker Compose config 均通过。该记录只代表当时的业务正确性，不代表当前 Java-only 构建或生产可靠性；当前门禁以《Java-Agent-Runtime 改造实施方案》为准。
- 性能压测、长稳、依赖重启、ACK 丢失、重复投递、生产容量、备份恢复、Kubernetes、发布回滚和正式生产监控仍明确后置。

## 本地启动

### 1. 启动基础设施

先参考 [`docker/.env.example`](./docker/.env.example) 补齐本地根目录 `.env`，尤其是 MinIO 管理员凭据；不要把真实云模型密钥提交到仓库。

```powershell
docker compose --env-file .env -f docker/compose.yml up -d
docker compose --env-file .env -f docker/compose.yml ps
```

`rocketmq-namesrv` 与 `rocketmq-broker` 分别是名称服务和消息存储/投递节点；Java Runtime 使用 RocketMQ remoting 客户端，不再部署 Proxy。

### 2. 启动 Java 控制面

```powershell
.\mvnw.cmd -pl foodmate-bootstrap -am package
& java -jar '.\foodmate-bootstrap\target\foodmate-bootstrap-0.1.0-SNAPSHOT.jar' '--spring.profiles.active=local'
```

`local` 连接本地真实 PostgreSQL 等基础设施；`local-stub` 只用于不依赖真实基础设施的兼容/开发场景。

```powershell
Invoke-WebRequest http://localhost:8080/actuator/health
```

### 3. 启动前端

```powershell
cd foodmate-ui
npm install
npm run dev
```

### 4. 运行已使用的验证命令

```powershell
.\mvnw.cmd verify
.\mvnw.cmd -pl foodmate-bootstrap -am '-Dfoodmate.local-e2e=true' '-Dtest=LocalPostgresE2ETest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -pl foodmate-bootstrap -am '-Dfoodmate.local-mq-e2e=true' '-Dtest=M14ProposalResultE2ETest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -pl foodmate-bootstrap -am '-Dfoodmate.local-e2e=true' '-Dtest=M14RuntimeCheckpointRecoveryE2ETest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -pl foodmate-bootstrap -am '-Dfoodmate.local-mq-e2e=true' '-Dtest=M15FoodLogWriterHttpE2ETest,M15FoodLogWriterProposalResultE2ETest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

M14 RocketMQ 消费端测试必须加入 Compose 的 `foodmate` 网络运行，避免宿主机 JVM 无法解析 Broker 广播的 Docker 服务名：

```powershell
docker run --rm --network foodmate `
  --env-file .env `
  -v "${PWD}:/workspace" `
  -v "$env:USERPROFILE\.m2:/root/.m2" `
  -w /workspace `
  -e SPRING_PROFILES_ACTIVE=local `
  -e DB_URL=jdbc:postgresql://foodmate-postgres:5432/FoodMate `
  -e REDIS_URL=redis://:foodmate-redis-change-me@foodmate-redis:6379 `
  -e MINIO_ENDPOINT=http://foodmate-minio:9000 `
  -e FOODMATE_AGENT_TRANSPORT=rocketmq `
  -e FOODMATE_AGENT_ADMISSION_ENABLED=false `
  -e FOODMATE_ROCKETMQ_NAMESRV_ADDR=foodmate-rocketmq-namesrv:9876 `
  -e RUNTIME_SERVICE_JWT_ENABLED=false `
  maven:3.9.11-eclipse-temurin-21 `
  mvn -pl foodmate-bootstrap -am '-Dfoodmate.local-mq-e2e=true' '-Dtest=M14RocketMqTransportE2ETest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

## 文档

[文档索引](./docxs/文档索引.md) 是唯一导航入口。发生冲突时，以实际代码、迁移和测试事实优先；当前内部消息以 V1 契约和 Java Runtime 实现为准，双运行时文档只保留迁移历史。

## 2026-09-02 历史进度补充

- D112（2026-09-02）使用当时有效的历史凭据验证 Docker `agent-runtime` 的 `BAAI/bge-m3` 与 `Qwen/Qwen3-Embedding-0.6B` 均返回 1024 维向量，容器 readiness 正常并恢复为 Qwen profile。切换到 BGE 必须使用 BGE 专用 collection、重新创建容器并重新索引，不能混写两个模型的向量；该结果是历史凭据下的单次协议/业务证据，不代表当前密钥或生产能力。
- D114（2026-09-02）使用当前本地凭据复验两个 Docker Embedding profile，供应商均返回 HTTP 401 `Unauthorized`，响应摘要为 `Api key is invalid`。Runtime、配置和 readiness 正常，但当前密钥需要在 SiliconFlow 控制台确认有效性或轮换后再复验；未自动换回旧密钥，也未继续重复请求。
- D109-D111 已确认 Docker Python 入口为 `python runtime_server.py`，容器 Python 为 `3.12.14`，宿主端口为 `9002 -> 9000`，live/readiness 均返回 HTTP 200；安全扫描和显式 `-EnvFile .env` 预检通过。当前本地 JWT 服务开关关闭，JWT 重叠轮换检查按脚本规则跳过。
- Docker `agent-runtime` 支持通过 `FOODMATE_DOCKER_HTTP_PROXY`、`FOODMATE_DOCKER_HTTPS_PROXY` 显式配置外部代理，并用 `FOODMATE_DOCKER_NO_PROXY` 隔离 Compose 内部服务；默认不启用代理，未配置可用出站路径时真实请求保持 fail-closed。
- M1-5 的饮食记录、营养分析、餐食计划、购物清单和写确认核心范围已进入真实 Java/SQL/API 链路；`food_log_writer` 已覆盖 create/update/delete/restore，并完成 HTTP 与 RocketMQ 各 11/11 跨进程回归；当前本地目录含 1,000 条 approved/official USDA 食材和 1,518 条 approved foodPortions 换算规则，V32/V33 validation 已通过。
- Agent 运行路径已支持 `run.eval_decided`、预算、checkpoint、continuation、追问和审批确认；写入仍由 Java 授权和执行，Python/模型不直连业务库。
- M1-6 已完成本地 Actuator/metrics 配置回归、Runtime readiness、Redis AOF 探针恢复、RocketMQ 重启恢复、双 JVM 有界读取和 Java 重启回读；生产故障矩阵和容量门禁仍待目标环境执行。
- M2-1 已在 Docker 应用容器中复验 `local-stub` Redis 索引和 local deterministic Milvus 路径，并于 D134 完成当前配置下真实 Embedding + Milvus + Chat 的单次业务闭环，覆盖批次上传、RocketMQ 索引、结果回写、显式发布/下线/恢复、用户检索、AgentRun 引用和批次 SSE；D112/D114 保留历史凭据的协议证据与 401 边界。
- Python 使用项目 `agent-runtime/.venv` 的全量 pytest 为 `189 passed、2 skipped、6 subtests passed`；前端此前记录为 `38` 个测试文件、`236/237` 通过，D137 对 `RunsTab` 两个测试文件定向验证为 `4/4` 通过，完整 Vitest 套件未在本轮重跑，typecheck/build 通过。local RAG Worker 启动前会等待 Milvus `/healthz`，stub 模式不会探测 Milvus；这些结果不等于生产人工校准、统一指标系统或长期稳定性结论。
- 营养目录 V8 已新增 USDA 食材 `12/12` 和 `foodPortions` 规则 `12/12`；V8 validation 的无效食材、无效规则、食材外键不匹配和规则形状错误均为 `0`。当前本地目录为 `60` 条 approved 食材、`60` 条 approved USDA foodPortion 规则、`75` 条精确质量换算，active conversion 合计 `135` 条；V8 定向 Java 测试为 `2/2` 通过。

## 2026-09-06 历史中间记录：真实营养目录基线

- 使用 USDA FoodData Central SR Legacy 数据集生成 V33 目录，清单记录源文件 SHA-256、筛选数量、分类分布和版本快照；原始压缩包未保留在仓库或数据库中。
- V32 结构契约与 V33 seed 已在本地 Docker PostgreSQL `FoodMate` 执行；当前活动数据为 `1,000` 条 approved/official 食材和 `1,518` 条 approved foodPortion 换算。
- V33 validation：活动食材与规范键均为 `1,000`，活动换算与食材/单位组合均为 `1,518`，非法目录值、重复规范键、非法换算值均为 `0`；rollback 前置检查显示本版本暂无饮食明细引用。
- 重新筛选时淘汰的旧生成记录仅做软删除（食材 `9` 条、换算 `12` 条），没有执行 `TRUNCATE` 或宽泛删除；清理前备份保存在 Git 忽略目录 `script/sql/FoodMate/backups/`。
- 本条记录对应营养目录重建阶段；当时只完成目录数据基线，不调用真实 Chat/Embedding，不写入 Milvus。后续 D134 已补充真实 M2-1 云业务闭环，当前状态以文档顶部“当前真实状态”为准。

## 2026-09-06 本地容器与账号复核

- `docker compose --env-file .env -f docker/compose.yml build foodmate` 构建成功；随后仅重建 `foodmate` 应用容器，未重建依赖服务、迁移数据库或清理数据卷。
- `foodmate` 容器启动后 readiness 返回 HTTP 200，Docker health 状态为 `healthy`；使用开发管理员 `admin@foodmate.local` 和已确认的本地密码完成登录，返回 admin 角色和会话 Cookie。
- 数据库只读复核：明确的 `codex_*` 探针账号为 `0`，管理员账号为 `1` 且密码字段仍为 BCrypt 哈希；营养目录为 `1,009` 条，知识库文档为 `3` 条，知识导入批次为 `1` 条。
- 本轮没有执行性能压测、组件重启矩阵、ACK/重复投递故障注入、备份恢复、生产操作或发布回滚；未把 Docker 启动复核扩展为完整 M1-6 故障验收。

## 2026-09-06 本地测试事实清理

- 工具注册表已复核为 7 个正式工具，`e2e_tool_*` 测试残留和无引用注册均为 0；工具用途、注册表查看入口和具体执行事实入口见 [`工具注册与执行链路说明`](./docxs/实现/工具注册与执行链路说明.md)。
- 本地公共知识 RAG 的历史测试向量和 stub 索引已按保护脚本处理，当前公共 Milvus 可检索记录为 0；D167 的 6 个物理实体保留在集合中并统一标记为 `deleted=true`，对应 PostgreSQL 历史 chunk 保留但因文档软删除不可检索，Redis `foodmate:rag:stub:chunks` 为 0。Milvus 集合定义保留，便于后续重新导入正式知识；物理删除需走保留清理任务。
- 营养目录 Milvus `foodmate_nutrition_foods` 保持 1,000 条真实向量，PostgreSQL 营养食材和单位换算参考数据保持可用；本轮未清理营养数据。
- 外部索引生命周期由 Java 知识 Worker 和 M3 保留治理链路负责；本地清理使用管理员保留任务的 dry-run/确认流程，不使用 `docker compose down -v`。

## M1-5 / M1-6 收尾边界

已完成本地真实基础链路、跨进程 checkpoint 恢复、RocketMQ Proposal/Result、Eval Gate、饮食记录与餐食计划、M2-1 公共知识库 RAG、M2-2 Tool/SQL、M2-3 管理核心切片、写确认和本地营养目录扩展。当前仍不能宣称生产完成：真实云模型/embedding 长时间稳定性、生产资源长压与容量结论、队列防饥饿、多实例业务流量、完整依赖故障矩阵、正式价格/账单对账，以及人工校准驱动的生产 Eval 指标告警仍需在目标环境执行。

## 2026-09-06 历史中间记录：K1 正式公共知识库资料基线

- 新增 9 份 WHO 中文公共营养资料及 `manifest.json`，每份资料均保留来源、版本、检索日期和 SHA-256；未保留临时下载包，未发现重复或敏感信息。
- 批次 `354847677655027712` 已完成 `9/9` 条目索引和显式发布，PostgreSQL 共 58 个有效 chunk，Redis `foodmate:rag:stub:chunks` 共 58 条，metadata 均为公共已发布当前版本。
- 业务检索和批次 SSE 回放已实际核验；完全随机查询返回 0 条，SSE 18 条事件以首游标回放得到 17 条后续事件。这里的“真实 Embedding、Milvus 写入未执行”仅指 K1 这轮；后续 D134 已完成真实云 RAG 业务闭环，性能压测和故障矩阵仍未执行。

## 2026-09-06 历史中间记录：K2 知识切分与检索质量

- 知识切分已支持完整 Markdown 标题路径、段落优先合并、句末边界拆分和有限重叠，默认目标 `700` 字符、硬上限 `1000` 字符、重叠 `80` 字符；`embedding_id` 仍按文档、版本和序号稳定生成。
- stub/Redis stub 关键词检索同时覆盖标题、章节和正文，中文分词支持单字主题和二元短语；检索边界保持候选最多 12、重排最多 6、最终引用最多 4、每文档最多 2 条。
- K2 业务测试 `70 passed`、`4` 个子断言通过。现有正式批次未重复重索引，数据库和 Redis 的 58 个 chunk 仍为 K1 快照；该阶段的真实向量结论由后续记录覆盖，性能和故障矩阵仍后置。

## 2026-09-06 K3 结构化记忆与上下文

- Python 通过确定性规则提取喜欢、不喜欢/忌口、预算、烹饪能力、用餐时间和交互偏好，写入候选的只是短结构化值和用户消息来源 ID；一次性请求、计划、营养目标和高影响健康事实会被拦截。
- Java 对同一 `memory_type + memory_key` 的相同 JSON 做幂等去重，不同值写为 `conflict`；用户确认后同 key 其他活动值转为 `rejected`。手动修改要求 JSON 对象，并会触发摘要失效和重建边界。
- Python ContextBuilder 和 Java 查询共同执行意图白名单、确认状态、未过期、未删除、来源抑制、最近 8 条消息及最多 8 条长期记忆约束。
- K3 业务测试：Python `57 passed`；Java `16/16`；未执行真实云服务、性能压测、组件重启、ACK/重复投递故障矩阵或备份恢复。

## 2026-09-11 K3 自然表达与临时要求过滤

- Python 记忆候选规则补充“我更倾向于清淡饮食”“我不太喜欢香菜”“平时我喜欢吃鱼”“我的预算每天不超过 80 元”“每餐预算控制在 30 元以内”“我只会做简单的家常菜”“之后请用中文回答”等自然表达，仍只生成短结构化值。
- 一次性时间词扩展为今天、这次/本次、本周/这周、今晚、明天、昨天、当前和现在；“这周晚餐吃什么”“今天晚餐不要放香菜”等请求不会进入长期记忆。助手消息仍不能作为候选来源。
- 定向记忆测试为 `7 passed`、`3` 个子断言；同步正式 WHO 资料状态后的公共资料校验为 `12 passed`、`3` 个子断言。Java 白名单、冲突、确认、删除和摘要失效边界未改变。
- 本轮仍不执行性能压测、长稳、依赖重启、ACK/重复投递故障注入、备份恢复或生产操作。

## 2026-09-08 R6 记忆修改后的下一轮生效

- `V1RunCommand.MemoryContext` 和 Java AgentRun 查询结果携带确认状态、过期时间和删除标记；Java 仍是授权事实来源，Python 只做防御性收窄。
- Runtime 对已删除、已过期和无法解析过期时间的记忆不注入 Context；过期边界使用受控时间验证，避免等待真实时间或暴露完整 Prompt。
- Python 记忆上下文测试 `61 passed`，Java Shared/Application/Infrastructure 定向测试和构建 `15/15` 通过；D162 使用真实 Java API + PostgreSQL 验证修改、过期、删除、上下文过滤和统一审计。本轮未调用真实付费模型/Embedding，未执行故障/性能测试。

## 2026-09-06 K5 SQL Agent 饮食分析覆盖

- SQL Planner 现在支持今日热量、近 7 天蛋白质、指定食材出现次数、基于稳定计划餐次与有效饮食记录的实际执行完成度和基于未勾选明细的购物缺项统计；指定早餐、午餐或晚餐时，食材次数统计会保留餐次过滤。
- 缺少时间范围、食材名称歧义或不支持的营养字段会进入明确澄清；数据库返回空结果时说明数据为空原因，不把空结果伪装成数值或趋势。
- 计划读取和购物清单读取进入只读 SQL Agent；计划生成、保存和饮食写入仍经过原有确认流程。Java 继续执行结构化计划校验、JSqlParser 用户范围/软删除注入、只读和 LIMIT 约束，并记录 SQL 专用审计。
- 本轮业务验证：Python `87 passed`；Java `SqlQueryPlanValidatorTest` 与 `JSqlParserQueryGuardTest` 共 `12/12`；未执行性能压测、依赖重启、ACK/重复投递故障注入或生产验证。
