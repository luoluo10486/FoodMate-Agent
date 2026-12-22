# FoodMate Java Agent Runtime 改造实施方案

## 实施状态

- Phase 0 基线冻结：已完成，见 [Java Agent Runtime 迁移基线](./Java-Agent-Runtime迁移基线.md)，提交 `docs(架构): 固化Java运行时迁移基线`。
- Phase 1 Java Runtime 协议壳：已完成，提交说明为 `feat(runtime): 增加Java运行时协议壳`；已通过全量 reactor 验证和阿里代码规范门禁。
- Phase 2 状态机和工具链：已完成三个可运行迭代；首个迭代提交 `feat(runtime): 建立Agent状态机与工具回环`，恢复调度迭代提交 `feat(runtime): 完善Agent恢复调度`，可靠性迭代提交 `ec5d923b`（`feat(runtime): 完善等待超时与预算恢复`），并补充 checkpoint 形状修复（`fix(runtime): 拒绝损坏的模型预算快照`）。恢复任务计划、依赖串行推进、确认拒绝、确认后跨 dispatch 提案回放、等待用户超时和失败重试上限均已接入；预算扩展确认、快照追加、新 dispatch 入口及其专项契约测试均已落地，由既有 `BudgetExtensionService` 提供，本阶段未改变其业务约束。
- Phase 3 模型和成本治理：已完成 deterministic 端口、OpenAI-compatible HTTP provider，以及 Runtime planner/composer/eval 模型节点迭代。deterministic 提交说明为 `feat(model): 增加Java模型端口与预算治理`；HTTP 迭代提交说明为 `feat(model): 接入HTTP模型Provider与容错治理`；Runtime 模型节点迭代提交 `7a8ed889`，提交说明为 `feat(runtime): 接入受治理模型节点`；checkpoint 模型累计用量恢复随可靠性迭代提交 `ec5d923b` 固化。Chat/Embedding 端口、价格审计、单 Run 预算、HTTP deadline、重试、fallback、熔断、模型节点输出校验和 `run.model_usage` 发布均有契约测试；deterministic Runtime 节点及用量事件也已通过 HTTP/RocketMQ 持久化闭环。2026-11-12 已获授权并完成 Chat、Embedding 真实 provider smoke；本轮继续收敛模型节点 deadline 与失败终态事件顺序，并补充失败用量契约测试。
- Phase 4 RAG 和知识 Worker：实现已完成，提交说明为 `feat(rag): 迁移知识索引与检索Worker`。Java Worker 已覆盖 Tika 文档解析、Markdown 分块、Embedding 批处理、MinIO 读取、向量 upsert/search/delete、可见性投影、purge 结果和索引结果回写；默认使用内存索引，Milvus 通过显式 backend 配置启用。真实 MinIO 单 Worker smoke、memory backend 和 Milvus backend 下的管理端 HTTP、PostgreSQL Outbox、RocketMQ Knowledge Worker、索引结果回写、公开检索及禁用可见性的 deterministic 闭环均已通过；2026-11-12 已完成 `qwen3-embedding-0.6b` 真实 Embedding provider smoke，Chat 真实 smoke 同步通过。
- Phase 5 灰度切换和旧 Runtime 下线：已完成并通过本地提交前门禁，主实现提交 `d56c311e`，提交说明为 `chore(deploy): 切换Java运行时并清理Python依赖`；收尾提交 `42bcd3f7`，提交说明为 `chore(deploy): 清理未引用的Python运行时入口`。默认 Java Runtime/Knowledge Worker 已接管 Compose 正式链路，旧 Python Runtime、Proxy、专用镜像、脚本和未引用的 `agent-stub` 入口已移除；当前架构图、README 和测试入口已同步为 Java-only。
- Phase 5 后续可靠性运营增量：Runtime stale checkpoint 自动恢复已补充低基数指标和 application 契约测试；Redis admission 已补齐过期租约恢复、深度快照、终态竞态补偿和可复核的多实例/长压门禁；M1-6 本地 PostgreSQL、Redis、RocketMQ 和 Java Runtime 重启矩阵已验证 Java readiness、业务会话和队列基线恢复，并新增双 Java 实例共享 Redis admission、RocketMQ Runtime 状态和重启后 AgentRun 回读门禁；故障矩阵现在把场景失败、队列基线增长、重复副作用和 SSE 缺口作为硬门禁并返回非零退出码，完整 9 场景矩阵已通过；自动恢复仍由 `FOODMATE_AGENT_AUTO_RECOVERY_ENABLED` 显式开启，未改变默认关闭的安全边界。当前已完成一次隔离 PostgreSQL 备份恢复演练并通过只读结构校验，并补齐 Java readiness 的 PostgreSQL、Redis、MinIO 和 RocketMQ 依赖门禁；生产级故障注入、跨节点长稳、staging/production 参数验收和生产备份恢复仍需独立执行。
- 当前状态文档收口（2026-11-13）：README、Docker 运维说明、项目路线图和总 TODO 的当前入口已同步为 Java-only、9 场景故障矩阵和 Java-only 安全门禁；迁移前 Python/LangGraph 内容保留为历史审计事实，并在入口处明确禁止作为新增实现依据。生产长稳、跨节点容量、价格对账、生产 Secret/JWT 轮换和漏洞数据库扫描仍保持未完成边界。
- 取消可靠性收敛（2026-11-13）：取消请求的绝对 `deadline_at` 已纳入 Java application port、PostgreSQL V42 迁移和 Runtime cancel command；reconciler 按持久化 deadline 对账，重启或配置变化不会重新解释历史取消请求。V42 迁移脚本已新增，并已在本地 Docker PostgreSQL 按备份、临时恢复校验、迁移、validation 顺序落地；目标环境仍需按发布审批执行。
- JWT 轮换配置一致性收敛（2026-11-14）：生产启动校验现在要求 `RUNTIME_JAVA_KID` 在非空 `RUNTIME_JAVA_PUBLIC_KEYS` 公钥环中存在；旧单公钥兼容路径保留。该门禁只证明配置 fail-closed 和本地新旧密钥重叠校验，真实生产 Secret 替换、重叠窗口和回滚演练仍未完成。
- Eval 人工校准门禁收敛（2026-11-14）：新增离线 `eval-calibration-gate.ps1`，以只含版本标识、结果标签、评审人和延迟的 CSV 固化人工校准输入；脚本拒绝 Prompt/回答/评论/凭据等敏感列、重复样本和混用 provider/model/prompt/rubric/route/price 版本，并按样本数、自动与人工结果分歧率及可选 P95 延迟阈值输出 `passed` 或 `attention`。该门禁不访问数据库或供应商，不把本地样本校准结果写成生产质量结论。
- OWASP 扫描缓存边界收敛（2026-11-14）：`security-scan.ps1` 增加显式 `-MavenDependencyCheckOffline` 和 `-MavenDependencyCheckDataDirectory`；输出同时记录 `maven_dependency_check_mode` 与状态，离线模式不自动更新漏洞库，缓存缺失仍失败，隔离目录用于规避共享 Maven 数据目录的残留更新锁。未执行真实漏洞库更新，不把离线缺库或超时写成安全通过。
- Java 回答分片收敛（2026-11-14）：Java Runtime 已在 Eval 决策后发布 `run.answer_stream`，按 UTF-8 code point 和 `FOODMATE_AGENT_STREAM_CHUNK_MAX_BYTES` 切片，并按 `FOODMATE_AGENT_STREAM_CHUNK_INTERVAL_MS` 等待相邻分片；非法范围启动失败。简单请求和工具结果完成路径统一执行该契约，Eval 非 pass 不发布候选正文。
- Java Eval 质量观测收敛（2026-11-14）：Java Runtime 已对 `run.eval_decided` 和 Eval 相关模型失败事件记录低基数结果、原因和延迟指标；指标只保留 `pass/degrade/failed` 及固定失败原因，并在事件持久化与 SSE 序列更新成功后记录，避免无效事件提前计数。真实付费 Chat、Embedding、SQL Agent 门禁继续按授权跳过。
- 结构化反馈质量观测收敛（2026-11-14）：新建的 Agent 反馈已纳入 `foodmate.agent.eval.feedback` Counter，结果固定为 `helpful/unhelpful`，风险固定为 `normal/high`；只有反馈事实成功插入并完成成功审计后计数，幂等重放、并发复用和失败提交不重复计数。该指标仍使用现有 Micrometer 注册表，未宣称已完成统一指标后端、人工校准或生产告警。
- Eval 与模型版本快照收敛（2026-11-14，提交 `c9f6bd2e`）：Java Runtime 已在 `run.eval_decided`、`run.completed` 和成功/失败 `run.model_usage` 中固化 `eval_id`、`prompt_version`、`rubric_version`、`route_version`、`price_version`、`provider_code`、`model_name` 等可追溯字段；模型失败用量与成功用量复用同一版本元数据逻辑。该阶段不新增数据库迁移，不发起真实付费 provider 请求，反馈指标可从 Java 完成事实读取版本信息。
- 模型用量版本审计查询收敛（2026-11-14，提交 `1bb1ff42`）：`run.model_usage` 持久化时将 `eval_id`、`prompt_version`、`rubric_version` 与既有路由、价格、预算版本一并复制到 `usage_json`；模型治理只读汇总按完整版本维度分组，并通过管理 API 返回这些字段。该阶段不新增表字段、不回填历史记录，历史用量缺失的版本字段保持 `null`。
- 质量反馈审计阈值收敛（2026-11-14，提交 `910367ba`）：管理员运营审计报告新增 `agent_feedback` 质量窗口聚合，默认统计最近 60 分钟，允许配置范围为 1-10080 分钟；高风险反馈默认 1 条触发，不满意反馈默认 3 条触发，均拒绝非正数和超大值。报告新增 `quality_window_minutes`，检查项 `AGENT_FEEDBACK_QUALITY` 使用稳定原因码 `HIGH_RISK_FEEDBACK`、`UNHELPFUL_FEEDBACK_THRESHOLD`；只读查询过滤软删除事实，不新增表字段、不回填历史数据或改变反馈写入语义。
- 统一指标暴露收敛（2026-11-14）：Bootstrap 增加 Micrometer Prometheus registry；`local` profile 默认暴露 `/actuator/metrics` 和 `/actuator/prometheus`，`prod` profile 默认只暴露 `health,info`，必须同时设置 `FOODMATE_MANAGEMENT_ENDPOINTS` 和 `FOODMATE_MANAGEMENT_PROMETHEUS_ENABLED=true` 才启用 Prometheus 抓取。生产启动校验拒绝 `*` 通配符暴露，部署文档要求通过网络 ACL 限制抓取来源；本轮不把本地端点当作生产监控平台、告警阈值或长稳容量证据。
- 模型成本完整性审计收敛（2026-11-14，代码提交 `f1b56c80`）：管理员运营审计报告新增 `MODEL_COST_INTEGRITY` 只读检查，按成功/降级模型调用聚合 Token、价格版本、成本非空性、成本非负性和币种一致性；非 deterministic provider 必须具备可回溯价格版本，deterministic provider 保留本地零成本例外。模型用量持久化摘要同步保存成本币种，报告只返回计数、最早问题时间和稳定原因码，不读取 Prompt、请求/响应正文、授权上下文或密钥。未新增数据库字段、迁移或历史回填；真实付费 provider 门禁按当前授权跳过。
- Prometheus 告警规则契约收敛（2026-11-14，代码提交 `210b9455`）：新增 `docker/prometheus/foodmate-agent-runtime-alerts.yml`，覆盖 Eval 失败/降级比例、Eval P95 延迟、固定标签队列深度和 Agent 操作失败比例；失败率带低流量保护，规则只使用既有低基数标签并保留 `for` 持续窗口。新增 `script/ops/prometheus-alert-rules.tests.ps1` 检查告警名称、指标、阈值、固定标签和敏感字段边界；Docker 与部署文档明确由外部 Prometheus 加载、生产 ACL 和 staging 校准要求。本轮不自动启动监控系统、不把本地规则检查视为生产告警或容量验收。
- 模型成本账单抽样对账契约收敛（2026-11-14，代码提交 `887f732b`）：新增 `script/ops/model-cost-billing-reconciliation.ps1` 只读入口和契约测试；结构化 CSV 按 provider/model/price_version/currency 与成功/降级模型用量聚合事实对比，检查成本缺失、币种差异、未匹配用量、价格版本和 `model.price.create` 成功审计证据。`-ValidateOnly` 只校验账单文件，真实查询默认拒绝 production/staging 数据库名并只通过 Docker PostgreSQL 执行 SELECT；任何差异返回 `attention` 和非零退出码。本轮不导入真实供应商账单、不修改数据库、不把本地空库结果写成对账完成。
- JWT 重叠轮换预检收敛（2026-11-14，代码提交 `760c8097`）：`secret-rotation-check.ps1` 在启用 Service JWT 时强制检查签发私钥、当前 `RUNTIME_JAVA_KID` 和公钥配置；支持旧的 `RUNTIME_JAVA_PUBLIC_KEY` 单键兼容路径，`-RequireJwtOverlap` 则要求至少两把 `RUNTIME_JAVA_PUBLIC_KEYS` 公钥且当前 `kid` 在环中。新增失败分支和兼容路径契约测试，真实生产 Secret 替换、旧键撤销和回滚窗口仍需目标环境证据。
- Java Runtime HTTP 缺省装配收口（2026-11-14，提交 `728d3b93`）：`RuntimeClientConfiguration.v1RuntimeClient` 仅在显式设置 `foodmate.runtime.transport=http` 时装配，`matchIfMissing=false`，缺少传输属性时不再隐式回退 HTTP；新增 `RuntimeTransportConfigurationTest` 锁定该条件。显式 HTTP 仍保留给兼容测试和回滚窗口，正式 Java-only 链路继续使用 RocketMQ。
- Java Runtime 传输配置 fail-closed 收口（2026-11-14，提交 `03be92c7`）：`M03ConfigurationValidator` 只接受 `rocketmq`、`http` 和受控测试用 `disabled`，缺少属性按正式默认 `rocketmq` 处理，未知或大小写不一致的值直接拒绝启动，生产环境禁止 `disabled`；`RuntimeRocketMqConfiguration` 以 `matchIfMissing=true` 锁定 RocketMQ 缺省装配。
- Java Runtime Outbox 默认传输迁移收口（2026-11-14，提交 `2b320ab4`）：新增人工迁移 V43，将 `runtime_dispatch_outbox.transport` 的新记录默认值从历史 HTTP 兼容值改为 `rocketmq`；只读 validation/rollback precheck 和脚本契约测试已补齐，既有传输事实不回写，迁移未在本轮执行。
- 历史双运行时决策收口（2026-11-14）：总设计文档第 15 节改为 Java Agent Runtime 当前技术栈，第 21-23 节和 ADR-0001/0002 明确标记为迁移前历史；新增实现、配置和部署不再从 Python/LangGraph 双运行时内容推导。
- 当前文档入口 Java-only 收口（2026-11-14）：多意图编排计划、测试策略和前后端接口闭环计划已在入口处明确 Java Runtime、固定 Java 状态机和 RocketMQ 当前边界；其中 Python Runtime、双运行时和 LangGraph 内容保留为历史审计记录，不能作为当前启动、测试、部署或发布依据。
- 历史长文档边界收口（2026-11-14）：README、部署与回滚、项目路线图、完整功能 TODO 和非生产业务计划已将迁移前 Python/LangGraph/双运行时章节标记为历史审计；旧 Python 测试命令、健康端点和任务拆分不再作为当前启动、测试或发布入口。空的 `agent-runtime/`、`agent-stub/` 目录未被 Git 跟踪且不含源码，本轮不删除用户目录。
- 实施/参考文档入口 Java-only 收口（2026-11-14）：实现附录、面试资料、M1-3 方案、M2 执行计划、前后端接口矩阵、Agent 运行架构和外部接口契约已补充当前 Java 五模块职责；旧 Python/双运行时/Proxy 命令、路径和证据明确只作历史对账，不作为当前开发、联调或发布入口。当前 `main` 分支保持 Java-only，真实外部门禁仍按授权跳过。

- 知识 Worker 确定性门禁收敛（2026-11-14，代码提交 `400d5b38`）：`deterministic-knowledge-e2e.ps1` 在临时 MinIO readiness 后使用签名 PUT 创建隔离 bucket，并显式清空 Compose 环境可能继承的 Chat/Embedding provider 地址和密钥；契约测试锁定这些边界。`VectorBackend=memory` 完整执行已通过，40 个数据库迁移、上传/索引/Outbox/公开检索/禁用可见性/删除链路均通过，临时资源无清理错误，成本为 0。真实 provider、漏洞库和其他付费/外部门禁继续按授权跳过。
- Milvus 确定性知识门禁复验（2026-11-14）：在现有 healthy Milvus 上使用唯一 collection `foodmate_knowledge_it_1aba8fb05b48` 完成同一 Java Knowledge Worker 上传、索引、公开检索、禁用可见性和删除清理闭环；40 个迁移、成本为 0、collection 清理和临时资源均无错误。该结果补齐本地 Milvus backend 证据，不替代真实 provider、生产容量或跨环境验收。
- 全量 Java 门禁复验（2026-11-14）：在当前 `main` 工作区重新执行 `mvnw.cmd -B -ntp verify -Palibaba-code-style`，Shared `15`、Application `367`、Infrastructure `151`（跳过 `26` 个环境依赖测试）、API `100`、Bootstrap `77`（跳过 `43` 个环境依赖测试）全部通过；Spotless、Alibaba Checkstyle `0 violations` 和 ArchUnit 通过。该复验不包含真实 provider、付费 SQL Agent、在线 OWASP 漏洞库、生产长稳或跨节点验收，按当前授权继续保留为后续边界。
- Legacy HTTP 兼容入口显式开关（2026-11-14，提交 `cac303ac`）：`RuntimeGatewayController` 和 `RuntimeProposalController` 增加 `foodmate.runtime.legacy-http.enabled` 条件装配，Compose 与 `application.yml` 默认关闭；只有兼容契约测试或人工回滚窗口才允许显式设置 `FOODMATE_RUNTIME_LEGACY_HTTP_ENABLED=true`。RocketMQ 仍是默认业务通道，新增默认关闭守卫测试和兼容测试显式开关配置；全量 Java 门禁继续通过。
- Java Runtime HTTP 兼容面统一收口（2026-11-14，提交 `c1d377ab`）：`JavaRuntimeController` 同样纳入 `foodmate.runtime.legacy-http.enabled` 条件装配，默认 Compose 不再注册三类 Runtime HTTP 兼容 Controller；V1 消息字段和 RocketMQ 主通道不变，默认关闭守卫测试扩展覆盖三类 Controller，Java-only 活跃契约注释同步移除 Python 运行时方向。
- Java Runtime 默认传输配置统一收口（2026-11-14，提交 `eea00b22`）：正式 `application.yml` 的运行时传输默认值为 `rocketmq`；Bootstrap readiness、Runtime dispatch/DLQ、Knowledge outbox 和 Data Retention publisher 的 8 个 `@Value` 注入点同步以 `rocketmq` 作为缺省值，避免配置缺失时误走 HTTP 语义。`local-stub`、HTTP 兼容测试和取消测试仍显式使用 `http` 或 `disabled`，未改变显式配置行为。
- 双 JVM 门禁默认传输收口（2026-11-14，提交 `1810c0d7`）：`m1-6-dual-jvm.ps1` 在未传入 `-IncludeAgentRun` 时显式使用 `foodmate.runtime.transport=disabled`，只有 AgentRun 多实例门禁才使用 RocketMQ；普通会话读取基线不再默认装配遗留 HTTP Runtime 客户端。契约测试锁定该分支，兼容 HTTP 仍只由显式 HTTP 测试/回滚窗口启用。
- Java-only Schema 注释迁移收口（2026-11-14，提交 `f1d9624b`）：新增 V44 只修改 `runtime_runs` 和 `knowledge_index_outbox` 的 PostgreSQL 表注释，消除现行数据库元数据中的 Python Runtime 归属；validation 检查缺失、非 Java 或残留 Python 注释，rollback 仅提供只读前置检查。V1/V6/V16 等已执行历史脚本不原地修改，升级环境需按备份、V44、validation 和台账顺序人工执行。
- 前端与 SQL 运维入口 Java-only 收口（2026-11-14，提交 `3c6b9eeb`）：Vite 开发代理注释改为 Java API 与双 JVM 端口边界，SQL 执行说明将公共知识索引维护职责明确归于 Java Worker；当前开发、联调和运维入口不再按 RocketMQ Proxy 或 Python SDK 说明操作。
- HTTP 兼容地址 fail-closed 收口（2026-11-14，提交 `2db1487b`）：`transport=http` 现在必须同时提供 `foodmate.runtime.agent-base-url`，并在启动期校验绝对 `http/https` 地址、主机和无用户信息；`local-stub` 明确使用本地地址，避免兼容配置合法但客户端 Bean 未装配。Java 内存/Milvus 向量索引标记为主端口实现，HTTP 知识搜索客户端只保留兼容候选，避免同一进程出现端口歧义。新增 M03 配置契约测试覆盖缺失、非法、合法和凭据型地址；RocketMQ 正式通道与默认关闭兼容入口不变。
- HTTP 兼容配置类显式装配（2026-11-14，提交 `fedd07f8`）：`RuntimeClientConfiguration` 整体仅在 `foodmate.runtime.transport=http` 时装配，遗留 `agent-base-url` 环境变量不会在 RocketMQ 正式通道下重新激活 HTTP Gateway/知识客户端；新增类级条件契约测试，继续保持 HTTP 客户端方法缺省不匹配。
- HTTP 兼容装配上下文门禁（2026-11-14，提交 `397dc891`）：使用 Spring `ApplicationContextRunner` 验证正式 `rocketmq` 携带遗留 `agent-base-url` 时不注册 HTTP Runtime、Gateway 和 Knowledge Search Bean，同时验证显式 `transport=http` 仍能装配三类兼容客户端。
- Java-only 部署入口回归门禁（2026-11-14，提交 `83570ac9`）：Compose、Java 镜像和 `script/local`/`script/ops` PowerShell 入口均有回归契约，禁止旧 Python Runtime、LangGraph 和 RocketMQ Proxy 重新进入当前执行链路；定向测试 `3/3`、全量 Java 规范门禁和 Compose 配置校验通过。

每次大阶段提交前必须更新本节状态、阶段产物、验证命令和提交 ID；后续实现以本文件和对应基线文档的最新内容为准。

## 1. 目标和边界

### 1.1 目标

将迁移前 Python `agent-runtime` 的实际能力迁移到 Java 21，使后端运行时只保留 Java 代码和 Java 构建/部署链路，同时保持前端和现有业务 API 兼容。

迁移完成后，Java 运行时负责：

- AgentRun 命令接收、幂等、取消和恢复；
- 固定的 Agent 工作流编排；
- 意图分类、任务规划、上下文组装和答案生成；
- 工具提案、工具结果、用户确认和重试；
- 模型路由、预算、用量和错误审计；
- RAG 检索、文档解析、Embedding 和知识索引 Worker；
- Runtime 事件、SSE 数据和 RocketMQ 消息处理。

### 1.2 不在本次范围内

- `foodmate-ui` 继续使用 React/TypeScript；
- PostgreSQL、Redis、RocketMQ、MinIO、Milvus 等基础设施不替换；
- 不引入 LangGraph。迁移前主流程使用 Python 自定义 `WorkflowGraph`；当前 Java 主流程使用固定状态机，LangGraph 仅作为历史预研事实保留，不进入运行时依赖；
- 不修改现有业务领域模型、数据库表结构和前端 API 字段，除非协议验证发现明确兼容性缺陷。

## 2. 当前系统基线

当前 Maven 实际构建五个模块：

| 模块 | 迁移职责 |
| --- | --- |
| `foodmate-shared` | 保留版本化命令、事件、工具提案、结果和错误码；不加入 Spring 依赖 |
| `foodmate-application` | 承载 Runtime 状态机、预算、恢复、工具编排、模型/RAG 端口 |
| `foodmate-infra` | 实现模型、Embedding、Milvus、Redis、RocketMQ、MinIO 和持久化适配器 |
| `foodmate-api` | 提供内部 Runtime HTTP 接口、健康检查和现有业务接口 |
| `foodmate-bootstrap` | 负责 Java Runtime Worker、配置、定时任务和容器启动 |

迁移前 Python 侧的原始能力边界包括：

- `runtime_server.py`：HTTP 入口、事件发送、恢复、取消和工具等待；
- `agent_core.py`：意图、规划、上下文、工具提案、评估和答案组装；
- `model_provider.py`：模型 provider、路由、fallback 和用量；
- `sql_planner.py`：SQL 规划和只读查询协议；
- `knowledge_rag.py`、`nutrition_catalog_rag.py`：检索、Embedding 和营养目录搜索；
- `knowledge_worker.py`：知识索引、可见性、清理和重试；
- `mq_runtime.py`：RocketMQ、Redis checkpoint 和消息恢复；
- `paid_execution.py`：付费执行约束和证据记录。

## 3. 目标架构

```mermaid
flowchart LR
  UI[React UI] --> API[foodmate-api]
  API --> APP[foodmate-application]
  APP --> RT[Java Agent Runtime]
  RT --> MODEL[Model/Embedding Ports]
  RT --> TOOLS[Java Tool Gateway]
  RT --> EVENTS[Runtime Event Service]
  MODEL --> PROVIDER[HTTP Model Providers]
  RT --> REDIS[(Redis checkpoint/lease)]
  RT --> MQ[(RocketMQ)]
  RT --> RAG[Milvus/MinIO RAG adapters]
  TOOLS --> DB[(PostgreSQL through infra adapters)]
```

第一阶段将 Java Runtime 与 `foodmate-bootstrap` 同进程运行，复用已有 application 服务。只有在压测证明需要隔离 CPU、内存或故障域时，才拆成独立 Java Runtime 进程；拆分时仍复用相同的 `foodmate-shared` 协议。

## 4. 关键设计

### 4.1 Runtime 状态机

Java 实现固定工作流，不允许模型动态添加节点或边：

```text
router
  -> planner
  -> context_assembler
  -> execution
  -> validator
  -> composer
  -> eval
  -> completed / waiting_confirmation / clarification / failed
```

状态机必须保存：

- `run_id`、`dispatch_id`、`attempt` 和 `request_hash`；
- 当前节点、已执行步骤和模型调用次数；
- 当前预算快照和模型快照；
- 已确认的工具提案和工具结果；
- checkpoint 版本、摘要和恢复摘要；
- 终态原因和可重试标记。

建议在 `foodmate-application/src/main/java/com/foodmate/application/runtime/` 下增加：

- `engine/JavaAgentRuntime.java`：Runtime 入口和生命周期；
- `engine/RuntimeStateMachine.java`：固定节点和状态转换；
- `engine/RuntimeExecutionContext.java`：不可变执行上下文；
- `engine/RuntimeNode.java`：节点接口；
- `engine/nodes/*`：Router、Planner、Execution、Validator、Composer、Eval；
- `engine/RuntimeCheckpointService.java`：checkpoint 读写和恢复校验；
- `port/out/ChatModelPort.java`、`EmbeddingPort.java`、`RuntimeCheckpointPort.java`；
- `messaging/JavaRuntimeCommandConsumer.java`：RocketMQ 命令消费者。

### 4.2 协议兼容

以下类型必须继续由 `foodmate-shared` 统一定义：

- `V1RunCommand`；
- `V1CancelCommand`；
- `V1SkipCommand`；
- `V1ToolProposal`；
- `V1ToolResult`；
- Runtime event envelope；
- recovery/checkpoint payload；
- 稳定错误码。

迁移期间禁止重新定义 Python 风格的 Map DTO。所有跨进程或消息边界使用 Java record 和 Jackson 显式字段名。

### 4.3 工具执行

Runtime 只生成和消费工具提案，不直接写业务表。工具执行统一调用已有 Java `ToolGatewayService`，由它负责：

- 工具注册表和 schema 校验；
- SQL AST 只读保护；
- 用户授权和确认；
- 幂等键和执行结果；
- 业务领域服务调用；
- 工具审计。

这样可以避免 Java Runtime 和 Java 控制面出现两套饮食业务规则。

### 4.4 模型适配

在 application 中定义模型端口，在 infra 中实现 provider：

```java
interface ChatModelPort {
  ChatCompletion complete(ChatRequest request);
}

interface EmbeddingPort {
  EmbeddingResult embed(List<String> texts);
}
```

适配器统一实现：

- connect/read timeout；
- 最大重试次数和退避；
- provider 错误到稳定错误码的映射；
- token、成本、延迟和 provider trace 记录；
- fallback provider；
- deadline 和预算检查；
- 敏感信息脱敏。

第一阶段只实现 deterministic provider，第二阶段接入当前生产使用的 HTTP provider，避免状态机、网络适配和真实模型问题同时出现。

### 4.5 RAG 和知识 Worker

知识处理拆成四个独立 application 用例：

1. 文档读取和规范化；
2. 文本切块和 hash；
3. Embedding 与 Milvus upsert/delete；
4. 可见性更新、失败重试和 DLQ 重放。

Worker 使用 RocketMQ 消息触发，使用数据库 outbox/inbox 和 item version 保证幂等。Java 版本必须沿用现有 collection 名称、向量维度、metadata 字段和状态值，避免重建索引时产生协议漂移。

## 5. 分阶段实施

### Phase 0：基线冻结（1 个迭代）

产物：

- V1 协议 JSON 样例集；
- Python 当前行为的事件序列和错误码快照；
- deterministic 场景清单；
- Java/Python 配置映射表；
- 当前 Docker、RocketMQ topic/group 和健康检查清单。

门禁：

- Java 现有模块测试通过；
- 协议样例可被 Java 反序列化并重新序列化；
- `request_hash` 在 Java 重算结果与现有样例一致。

### Phase 1：Java Runtime 协议壳（1 至 2 个迭代）

实现：

- Java Runtime HTTP internal endpoint；
- Java RocketMQ command consumer；
- live/readiness；
- command 幂等、取消和事件发布；
- deterministic `run.completed`、`run.failed` 和 `run.cancelled`；
- 与现有 Java `RuntimeEventMessageProcessor` 的回环测试。

本阶段实际产物：

- `JavaRuntimeCommandServiceImpl` 提供 deterministic run/cancel 事件链，沿用 V1 `event_seq`、`request_hash` 和稳定错误码；skip 在工具阶段前明确返回 `RUNTIME_STATE_CONFLICT`。
- `JavaRuntimeCommandMessageProcessor` 消费 RocketMQ command topic，按 `RunCommand`、`CancelCommand`、`SkipCommand` 分类处理 schema 错误和可重试错误。
- `JavaRuntimeController` 提供 V1 HTTP 兼容入口以及强类型 live/readiness 响应；服务 JWT 和 contract version 校验沿用现有安全契约。
- `RuntimeRocketMqConfiguration`、`application.yml`、Docker compose 和 `.env.example` 在阶段早期增加了 opt-in Java consumer/group；Phase 5 已切换为 Java 正式 consumer/group，Compose 默认启用 Java Runtime。
- 增加 application service、API controller 和事件序列测试，覆盖成功、deadline、cancel、skip、健康检查、snake_case 响应和重复事件投影路径。

验证命令：

```powershell
.\mvnw.cmd spotless:apply
.\mvnw.cmd -pl foodmate-api -am test
.\mvnw.cmd verify -Palibaba-code-style
```

结果：受影响模块测试 100 项通过；全量 reactor 测试通过（shared 14、application 289、infra 122、api 100、bootstrap 64，其中环境依赖测试按仓库规则跳过）；Spotless、Alibaba Checkstyle、ArchUnit 均通过。

验收：

- 一条 run 能产生连续 event sequence；
- 重复 dispatch 不产生重复终态；
- deadline、取消和非法 schema 返回稳定错误码；
- Java Runtime 重启后可以从 checkpoint 恢复。

### Phase 2：状态机和工具链（2 至 3 个迭代）

实现：

- router/planner/context/composer/eval 节点；
- 工具提案和工具结果等待；
- approval、skip、clarification、budget extension；
- SQL planner 与 AST guard 接入；
- 多任务串行调度和恢复。

本次迭代实际产物：

- `foodmate-application/.../runtime/engine/RuntimeStateMachine` 固化 `router -> planner -> context_assembler -> execution -> tool_wait -> composer -> eval` 顺序；节点只能沿固定边推进，简单请求继续保持 Phase 1 的兼容事件链。
- `RouterNode`、`PlannerNode`、`ContextAssemblerNode`、`ExecutionNode`、`ComposerNode`、`EvalNode` 和 `RuntimeExecutionContext` 已加入 application 层。路由使用授权上下文和确定性规则，Runtime 不直接访问业务表或绕过 Tool Gateway。
- `V1ToolProposal` 通过既有 `RuntimeProposalMessageProcessor` 进入 `ToolGatewayService`；新增 `JavaRuntimeResultMessageProcessor` 消费 result topic，把 `V1ToolResult` 回送状态机，支持成功、失败、确认等待、幂等重投和终态摘要。
- checkpoint 事件包含 `checkpoint_version`、`checkpoint_digest`、`current_node`、任务状态集合和结果摘要；`V1TaskEvent` 增加 `WAITING_RESULT -> SKIPPED`，跳过路径输出 `run.task_skipped` 和部分完成摘要。
- `V1RunCommand.AuthorizedContext` 增加计算、写入、计划校验和工具结果的可选结构化请求字段；`V1ToolResult` 增加 `skippable` 并保持旧构造器兼容。
- RocketMQ 增加 Java result consumer 和 `foodmate-java-agent-result-v1` group；`docker/.env.example`、Compose 和 topic 初始化脚本同步更新，阶段早期默认 Java Runtime 关闭，Phase 5 已切换为正式 Java group。
- 新增状态机、结果 consumer 和 shared 状态迁移测试，覆盖 calculator 工具提案、结果回环、跳过、幂等结果和非法消息。
- 新增 `BudgetExtensionServiceImplTest`，覆盖预算快照追加、新 dispatch payload、排队标记、重复确认幂等、确认金额不一致、额度上限和非安全降级状态拒绝；测试只验证 application 事务契约，不复制数据库实现。

本次迭代验收：

- calculation、analysis/nutrition、record、planning 的确定性工具入口可以产生 V1 提案并等待 Java 结果；无工具的 knowledge_qna 走兼容完成链。
- 工具结果成功、失败、确认等待和用户跳过均有稳定事件序列；重复结果按 `proposal_id` 吸收，不重复产出终态。
- SQL 只读、AST guard、授权、幂等和审计继续由既有 `ToolGatewayService` 负责，本迭代没有复制业务规则。

后续演进项：

- 持久化 checkpoint 读取、版本校验和恢复入队已由 `RuntimeRecoveryRepository` 承担；当前不重复引入只为形式分层的 `RuntimeCheckpointPort`，未来切换存储介质时再按真实边界评估独立端口。
- planner/composer/eval 已接入受预算约束的 ChatModel port；真实供应商 smoke 已在 2026-11-12 完成，详见 Phase 3 收口记录。

本次继续迭代：补齐 Java `knowledge_search` 工具执行器（2026-11-12）

- `ToolGatewayServiceImpl` 接入 `KnowledgeSearchService`，注册表中的七个工具不再出现 `knowledge_search` 注册但执行器不可用的断层。
- Proposal 仍必须经过 Java 注册表、输入 Schema、Run 存在性和统一 ToolCall 审计；检索固定走 `public_published`，只返回经过 PostgreSQL 可见性复核的 `document_id/citation_id/title/version/section_path/snippet`，不返回对象键、原文或凭据。
- `limit` 由 Java 约束在 `1..12`，检索依赖缺失返回稳定 `TOOL_EXECUTOR_UNAVAILABLE`，执行异常返回 `TOOL_EXECUTION_FAILED`，不会回退到 SQL、内存伪造数据或其它工具。
- 新增 `ToolGatewayServiceTest` 覆盖成功引用裁剪、无 SQL 越权和执行器缺失边界；既有 `KnowledgeSearchServiceImplTest` 继续验证公共可见性二次校验。

本次验证：

```powershell
.\mvnw.cmd -pl foodmate-application -am "-Dtest=ToolGatewayServiceTest,KnowledgeSearchServiceImplTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -pl foodmate-application -am spotless:apply
```

结果：Application 受影响定向测试 `20/20` 通过（Tool Gateway `18`、Knowledge Search `2`），Spotless 通过；全量门禁在本阶段提交前继续执行。

本次预算扩展契约测试验证：

```powershell
.\mvnw.cmd -pl foodmate-application -am "-Dtest=BudgetExtensionServiceImplTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd verify -Palibaba-code-style
```

结果：预算扩展定向测试 5 项通过；全量 reactor 测试 shared 15、application 319、infra 127（跳过 20 个环境依赖测试）、api 100、bootstrap 64（跳过 42 个环境依赖测试）通过，Spotless、Alibaba Checkstyle 和 ArchUnit 均通过。

本次恢复调度迭代实际产物：

- `PlannerNode` 从 `recovery_context.task_plan` 读取并校验 `task-plan-v1`，复用 `V1IntentTask.validatePlan` 校验任务 ID、顺序和依赖环；无恢复计划时保持单任务确定性规划。
- `RuntimeExecutionContext` 增加任务路由、任务状态、结果、确认引用和恢复提案索引；`RuntimeStateMachine.advance` 按 `depends_on` 串行调度，依赖失败时输出 `run.task_skipped`，全部任务结束后统一生成终态摘要。
- 恢复时重放 `completed_tool_results`，对已确认的 `confirmed_tool_proposals` 重新绑定新 dispatch 并保留原提案幂等键；被拒绝的 approval 输出 `TOOL_CONFIRMATION_REJECTED`，不会再次发布工具提案。
- 工具结果同时接受当前 dispatch request hash 和原提案 request hash，兼容确认后新 dispatch 的回放；重复 `proposal_id` 仍按幂等结果吸收。
- 新增恢复调度契约测试，覆盖多任务依赖顺序、确认后提案回放、确认拒绝和既有结果回环；未复制 SQL、授权或业务写入规则。

本次恢复调度迭代验证：

```powershell
.\mvnw.cmd spotless:check
.\mvnw.cmd -pl foodmate-application -am "-Dtest=RuntimeStateMachineTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -pl foodmate-application -am test
```

结果：恢复状态机测试 5 项通过，application/shared 受影响测试 296/15 项通过，Spotless、Alibaba Checkstyle 和 ArchUnit 均通过；全量 reactor `verify -Palibaba-code-style` 通过，环境依赖测试按仓库规则跳过。

验证命令：

```powershell
.\mvnw.cmd spotless:apply
.\mvnw.cmd -pl foodmate-application -am test
.\mvnw.cmd verify -Palibaba-code-style
```

结果：shared 15 项、application 293 项测试通过；全量 reactor verify 通过，Spotless、Alibaba Checkstyle、ArchUnit 均通过。RocketMQ/Docker 配置改动通过 bootstrap 编译验证；外部 Broker 集成测试按仓库环境规则未在本次本地门禁中启用。

### Phase 2/3：运行时可靠性迭代（已完成）

本次迭代提交为 `ec5d923b feat(runtime): 完善等待超时与预算恢复`，把预算快照、事件事实和恢复调度连接为同一条 Java 权威链路：

- `AdmissionReconciliationRepository` 增加 waiting-user 扫描；infra 使用当前 active dispatch 的最新 `run.clarification_requested` 或 `run.task_waiting_confirmation` 事件时间，与 `agent_run_budget_snapshots.waiting_user_timeout_seconds` 比较。超时统一使用 `RUNTIME_WAITING_USER_TIMEOUT`，复用已有失败裁决逻辑释放 dispatch、outbox、Redis permit，并写入 `run.failed` SSE 事件。
- `RuntimeRecoveryRepository.RecoveryRun` 读取最新预算快照的 `max_step_retries`。失败重试已使用次数按 `previous_attempt - 1` 计算，达到快照上限时返回 `RUNTIME_RETRY_LIMIT_EXCEEDED`，不创建新的 dispatch。
- checkpoint payload 新增 `model_totals.model_calls`、`model_totals.total_tokens` 和 `model_totals.cost_cny`。恢复服务把 PostgreSQL 已确认的累计值放入 `recovery_context`，`RuntimeStateMachine` 在 planner/composer/eval 前恢复 `ModelBudgetGuard.Totals`；旧 checkpoint 缺少该字段时保持零值兼容，字段存在时必须是 JSON 对象，`null` 或其他形状按 `RECOVERY_CONTEXT_INVALID` 稳定失败，避免损坏数据静默回到零预算。
- 既有 `BudgetExtensionService` 继续负责用户确认后的预算快照追加、幂等确认和新 dispatch 入队，本次可靠性迭代不改变其上限和状态约束。
- 本迭代没有新增数据库列或独立 checkpoint adapter；已有 `runtime_event_inbox_v2` 和 `RuntimeRecoveryRepository` 足以提供版本、摘要、任务和模型累计事实。

本次迭代验证：

```powershell
.\mvnw.cmd spotless:apply
.\mvnw.cmd -pl foodmate-application -am test "-Dtest=RuntimeStateMachineTest,RuntimeRecoveryServiceTest" "-Dsurefire.failIfNoSpecifiedTests=false"
.\mvnw.cmd verify -Palibaba-code-style
```

结果：`RuntimeRecoveryServiceTest` 9 项、`RuntimeStateMachineTest` 6 项通过；全量 reactor 测试 shared 15、application 314、infra 127（跳过 20 个环境依赖测试）、api 100、bootstrap 64（跳过 42 个环境依赖测试）通过，Spotless、Alibaba Checkstyle 和 ArchUnit 通过。Docker daemon 不可用，RocketMQ、Milvus、MinIO 和云模型真实 smoke 仍未执行。

### Phase 3：模型和成本治理（1 至 2 个迭代）

实现：

- Chat/Embedding port 和 deterministic 实现；
- 外部 HTTP provider；
- model governance、价格、预算、fallback 和用量审计；
- provider timeout/retry/circuit breaker。

本次 deterministic 迭代实际产物：

- `ChatModelPort`、`EmbeddingPort`、`ModelUsage` 和 `ModelProviderException` 固化 application 到 infra 的模型协议；请求校验 deadline、超时、模型名、Token 上限、向量维度和 trace id，返回不携带 Prompt、答案以外的敏感上下文。
- `DeterministicChatModelPort` 和 `DeterministicEmbeddingPort` 作为 Java 本地 provider，不发网络请求；Chat 输出、Embedding 向量和 provider request id 可重复，适合本地运行和契约测试。
- `ModelInvocationService` 从 `ModelGovernanceService` 读取 route、price 和 budget snapshot，按 primary provider 选择端口，并保留合法 fallback 候选；每次调用返回脱敏 provider attempt、Token usage、延迟和成本事实。
- `ModelCostCalculator` 对 deterministic 成本记为零；云 provider 缺少价格或价格版本时在审计模式下失败关闭。`ModelBudgetGuard` 对单 Run 的 model calls、total tokens 和 cost CNY 做累计上限校验。
- 本迭代没有接入 Runtime 状态机的 planner/composer/eval，也没有读取供应商密钥；下一迭代在同一端口上加入 OpenAI-compatible HTTP provider、timeout、retry、fallback 和 `run.model_usage` 发布。

本次 deterministic 迭代验证：

```powershell
.\mvnw.cmd spotless:apply
.\mvnw.cmd -pl foodmate-application -am "-Dtest=ModelInvocationServiceTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd verify -Palibaba-code-style
```

结果：模型端口与治理测试 6 项通过；全量 reactor verify、Spotless、Alibaba Checkstyle 和 ArchUnit 通过，环境依赖测试按仓库规则跳过。

本次 OpenAI-compatible HTTP provider 迭代实际产物：

- `OpenAiCompatibleModelClient` 位于 infra，统一实现 `ChatModelPort` 和 `EmbeddingPort`，只读取 `foodmate.model.http.*` 配置；API key 仅进入 `Authorization` 请求头，不进入异常、日志或用量事实。
- Chat 使用 `/chat/completions`，Embedding 使用 `/embeddings`，严格校验响应内容、usage、向量数量和维度；供应商响应只暴露稳定错误码和 provider request id。
- 适配器按单次请求 deadline 计算有效 timeout；408、429、5xx、网络异常和超时按指数退避重试，连续失败达到阈值后打开 provider 熔断，成功请求清零失败计数。
- `ModelInvocationService` 的 Chat 和 Embedding 均按治理快照执行 primary/fallback，记录脱敏的 provider attempt；预算守卫和已审计价格仍在 application 层生效。
- `application.yml`、Compose 和 `docker/.env.example` 增加 Java HTTP provider 开关及 timeout/retry/circuit 配置，默认关闭并继续使用 deterministic provider，避免配置缺失时访问外网。

本次 HTTP provider 迭代验证：

```powershell
.\mvnw.cmd spotless:apply
.\mvnw.cmd -pl foodmate-infra -am "-Dtest=OpenAiCompatibleModelClientTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -pl foodmate-application,foodmate-infra -am "-Dtest=ModelInvocationServiceTest,OpenAiCompatibleModelClientTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd verify -Palibaba-code-style
```

结果：HTTP provider 契约测试 5 项通过；全量 reactor verify、Spotless、Alibaba Checkstyle 和 ArchUnit 通过，环境依赖测试按仓库规则跳过。尚未接入真实供应商 smoke、Runtime planner/composer/eval 和 `run.model_usage` 发布。

本次 Runtime 模型节点迭代实际产物：

- `RuntimeModelNodeService` 将 planner、composer、eval 接入既有 `ModelInvocationService`，请求使用固定 scene、输出 token 上限、deadline 和 trace id；模型只能返回受限 JSON，任务计划继续通过 `V1IntentTask.validatePlan` 校验，答案和评估结果无效时回退到确定性结果。
- `RuntimeStateMachine` 在配置开关 `foodmate.runtime.model.enabled` 开启后执行受预算约束的模型节点，并在 planner/composer/eval 后发布 `run.model_usage`；事件只包含 provider attempt、token、成本、延迟和版本事实，不包含 prompt、授权上下文或 API key。
- `RuntimeExecutionContext` 保存单 Run 模型预算累计值；planner、composer、eval 共用同一预算快照，超过调用次数、Token 或成本上限时由模型治理层拒绝；checkpoint 恢复会继续使用已持久化累计值，不从零开始。
- `application.yml`、Compose 和 `.env.example` 增加 `FOODMATE_RUNTIME_MODEL_ENABLED`，默认关闭；未开启时保持原有 deterministic 事件和答案链路。

本次 Runtime 模型节点迭代验证：

```powershell
.\mvnw.cmd spotless:apply
.\mvnw.cmd -pl foodmate-application -am "-Dtest=RuntimeStateMachineTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd verify -Palibaba-code-style
```

结果：Runtime 状态机 6 项测试通过；全量 reactor verify、Spotless、Alibaba Checkstyle 和 ArchUnit 通过，环境依赖测试按仓库规则跳过。deterministic provider 的输出用于契约测试，checkpoint 中的模型预算恢复已在 `ec5d923b` 固化；HTTP provider 的真实供应商 smoke 仍是后续门禁。

验收：

- provider 成功、超时、限流、错误响应和 fallback 均有测试；
- 超预算、超步骤和超模型调用次数会在 Java 侧终止；
- 日志和审计中不出现 API key、原始 Authorization 或敏感上下文。

### Phase 4：RAG 和知识 Worker（2 至 3 个迭代）

本阶段实际产物：

- `KnowledgeDocumentParser` 使用 Apache Tika `AutoDetectParser` 解析 PDF/DOCX，Markdown/TXT 采用严格 UTF-8 解码；进入索引前校验文件签名、PDF/DOCX 有害标记、正文长度和 PII。当前不包含 OCR，图片型文档在上传协议中仍应被拒绝或由上游先转为文本。
- `KnowledgeChunker` 按 Markdown 标题层级和章节路径分组，按句子/标点边界切块；每个 `document_id + version + chunk_no` 生成稳定 embedding ID，重复索引可重放。
- `KnowledgeIndexWorkerService` 通过 `ObjectStoragePort` 读取 MinIO 对象，经 `ModelInvocationService` 执行 Embedding 批处理，执行批次 token/cost 限制、向量数量/维度校验和索引 upsert；对象 key 仅允许 `knowledge/` 命名空间，租户和 scope 固定校验为公共已发布范围。
- `KnowledgeVectorIndexPort` 由 `MemoryKnowledgeVectorIndex` 和 `MilvusKnowledgeVectorIndex` 实现。内存实现用于默认本地运行和契约测试；Milvus 实现使用 Java SDK 2.6.9，复用 `embedding_id`、`vector` 及动态 metadata 字段，启动时校验 collection、维度和 embedding identity，并支持过滤检索、可见性更新、版本删除和重复清理。
- `KnowledgeIndexWorkerMessageProcessor`、`KnowledgeVisibilityMessageProcessor`、`KnowledgePurgeWorkerMessageProcessor` 接入对应 RocketMQ topic；索引结果继续由既有 `KnowledgeIndexResultMessageProcessor` 幂等回写。索引消息 payload 补充 `title`、`object_key`、`scope`、`tenant_id`、`trace_id` 和 `embedding_model`，结果保留安全分块引用字段。
- Knowledge Index/Visibility Outbox 持久化的 topic 与对应消费者共用同一配置项；索引失败重投也按该 topic 定位原始已发布消息，避免 Compose 覆盖 topic 后生产和消费订阅不一致。
- `foodmate.knowledge.java.enabled` 控制三个 Java knowledge consumer，阶段早期默认 `false`；Phase 5 已在 Compose 和 Java 配置中默认启用。正式 group 使用 `foodmate-java-knowledge-index-v1`、`foodmate-java-knowledge-visibility-v1` 和 `foodmate-java-knowledge-purge-v1`；`foodmate.rag.java-index.backend` 默认 `memory`，选择 `milvus` 时必须把 RAG mode 设为 `local` 并配置 URI、database、collection、token 和维度。
- 既有 `KnowledgeSearchService` 继续只返回公共已发布引用，并再次通过 PostgreSQL 权威状态校验；内存和 Milvus 实现均输出相同的 `document_id`、`citation_id`、`title`、`version`、`section_path`、`snippet` 字段。DLQ/item retry 仍由已有 outbox 状态和消息重试机制承接，本阶段没有新增绕过 application 边界的重放入口。

本阶段验证：

```powershell
.\mvnw.cmd spotless:apply
.\mvnw.cmd -pl foodmate-application,foodmate-infra -am test "-Dtest=KnowledgeDocumentParserTest,KnowledgeChunkerTest,KnowledgeIndexWorkerServiceTest,KnowledgeWorkerMessageProcessorTest" "-Dsurefire.failIfNoSpecifiedTests=false"
.\mvnw.cmd -pl foodmate-infra,foodmate-bootstrap -am -DskipTests compile
.\mvnw.cmd verify -Palibaba-code-style
```

定向知识测试共 9 项通过，application/infra/bootstrap 编译通过；全量 `verify -Palibaba-code-style` 已通过，shared 15、application 312、infra 127（跳过 20 个环境依赖测试）、api 100、bootstrap 64（跳过 42 个环境依赖测试），Spotless、Alibaba Checkstyle 和 ArchUnit 均通过。真实 Milvus、RocketMQ 和 MinIO smoke 仍需在可用 Docker 环境补跑，不能用本地未启用依赖的结果替代。

验收结论：

- 同一 `document_id/version` 的重复索引通过稳定 ID 和 upsert 语义保持幂等；重复 purge 返回已验证的零删除事实。
- 索引失败、预算超限、解析失败、Embedding 响应维度错误和不可验证删除均转换为稳定错误码；消息处理器按 reject/retry/结果回写分类。
- knowledge search 的字段与现有 API 兼容，nutrition catalog search 保持既有独立实现和集合配置，不与本阶段上传知识文档集合混用。

### Phase 5：灰度切换和旧 Runtime 下线（1 个迭代）

本阶段实现结果：

1. Compose 已删除 `agent-runtime`、RocketMQ Proxy 和 Python Dockerfile，单一 `foodmate` Java 容器负责 Runtime、模型适配和知识 Worker。
2. `FOODMATE_JAVA_RUNTIME_ENABLED`、`FOODMATE_KNOWLEDGE_JAVA_ENABLED` 默认启用；Java command、event、proposal、result 和 knowledge consumer group 成为正式 group，不再与 Python group 并行。
3. Java JWT 私钥/公钥成为生产运行时配置；旧 HTTP 兼容入口仅保留显式回滚和契约测试用途，使用 legacy key，不进入默认 Compose 主链路。
4. readiness、deterministic E2E、付费门禁、真实业务预检和安全扫描均改为 Java-only；Embedding/Chat smoke 从 Java 容器读取配置并直接校验 OpenAI-compatible 协议。
5. 已删除 Python Runtime 源码、镜像、Proxy 配置、专用脚本、未被任何链路引用的 `agent-stub` Python 入口和无法由 Java 替代的 Python RAG 入口；营养目录以 PostgreSQL 为权威数据源，在 Java 精确匹配基础上增加 Milvus 语义召回和 PostgreSQL 回源校验。数据生成工具和历史执行记录中的 Python 内容不属于运行时入口，继续保留为迁移历史或离线数据工具。
6. `docker compose config --quiet`、PowerShell AST、`git diff --check` 和 Java 规范门禁作为提交前检查；2026-11-10 全量 Maven `verify -Palibaba-code-style`、Compose 配置和 `git diff --check` 均通过，Spotless、Alibaba Checkstyle 和 ArchUnit 通过。Docker daemon 不可用，真实 RocketMQ/Milvus/MinIO smoke 明确记录为未执行；主实现提交为 `d56c311e`，Java-only 入口和文档图示收尾提交为 `42bcd3f7`。

本次继续迭代：当前架构文档口径收口

- [x] `Java控制面工程设计.md`、`Agent运行架构.md`、`系统设计与技术方案.md`、`Python智能体运行时设计.md` 明确迁移前双运行时内容仅用于历史对账，当前实现统一指向 Java Runtime。
- [x] `路线图.md`、`测试策略.md` 和 `ADR-0005-RocketMQ异步主通道.md` 将当前 RocketMQ 方向、契约、测试和执行入口统一为 Java 控制面、Java Runtime 与 Java Knowledge Worker；LangGraph 不再作为新增实现依据。
- [x] 保留迁移基线、历史测试和执行记录，不删除用于回滚审计的旧事实；当前架构入口统一指向本方案和 `架构总览.md`。
- [x] Docker Desktop 通过保留旧 socket 父目录并重建运行目录恢复，Engine 状态为 `running`。Java-only Compose 启动、RocketMQ 消费组就绪及 deterministic E2E 均通过；E2E 产生 12 个持久化事件，`run.completed` 成功且 `Last-Event-ID` 回放返回终态事件。
- [x] 营养目录 Milvus collection 创建、1000 条 deterministic upsert、单次 flush、向量索引行数和真实语义查询均已通过；集成测试使用独立 collection 并在结束时清理。
- [x] 真实 MinIO 对象读写、Java `KnowledgeIndexWorkerService` deterministic 索引、可见性、搜索、重复索引、purge 和对象清理已通过 opt-in smoke。
- [x] Knowledge Index/Visibility Outbox 写入和索引失败重投使用与 RocketMQ consumer 相同的 topic 配置；SQL 契约与 Repository 配置覆盖测试通过。
- [x] 管理端 HTTP 上传、PostgreSQL Outbox、隔离 RocketMQ Knowledge Worker、索引结果回写、公开检索和禁用可见性的 deterministic E2E 已通过；使用 38 份 baseline/migration SQL 初始化临时 PostgreSQL，向量 backend 为 memory，模型费用为 0。
- [x] Knowledge Milvus backend 下的完整业务闭环已通过 deterministic E2E；临时 Milvus collection 删除并通过 REST 确认不存在。
- [x] 真实模型 provider smoke 已完成：Chat `standard` 路由为 `cloud_primary / deepseek-ai/DeepSeek-V4-Flash`，返回 `total_tokens=24`；Embedding 使用 `Qwen/Qwen3-Embedding-0.6B`，返回 `embedding_dimension=1024`、`prompt_tokens=6`。两条请求均通过 Java readiness 和容器内实际调用，结果由 `script/local/siliconflow-docker-*.ps1 -ExecuteRequest` 记录。

本次文档口径收口验证：

```powershell
git diff --check
rg -n "当前.*Python Runtime|Python Agent Runtime 是唯一|Java/Python 目标正式" docxs/架构 docxs/项目/路线图.md docxs/测试/测试策略.md
```

结果：文档变更无空白错误；旧 Python/LangGraph 内容均明确标记为历史或迁移基线，当前入口指向 Java 改造方案。2026-11-10 全量 `verify -Palibaba-code-style` 和 deterministic E2E 均通过；Milvus、知识文档 MinIO 和真实模型 provider smoke 当时仍待验证，后续已分别完成。

本次补充：Runtime 事件标识长度修复与确定性端到端验证

- `V4__m1_3_runtime_v2.sql` 中 `runtime_event_inbox_v2.event_id` 的存储长度为 `VARCHAR(64)`；原事件标识拼接 dispatch、序号和事件类型后可能超过列长度，导致事件投影失败。
- `RuntimeStateMachine` 现在以 `dispatch_id:event_seq` 计算 SHA-256，并使用 64 位十六进制摘要作为 `event_id`；事件序号仍独立递增，同一 dispatch 重投会得到相同标识。
- `RuntimeStateMachineTest` 增加回归断言，覆盖标识长度、同一 dispatch 内唯一性和重投稳定性。
- 新镜像上的 deterministic E2E 验证了注册、AgentRun 执行、12 个事件持久化、SSE 终态和 `Last-Event-ID` 回放；测试 Session 已软删除，原 Runtime 环境配置已恢复。

本次验证：

```powershell
.\mvnw.cmd verify -Palibaba-code-style
.\script\local\deterministic-agent-e2e.ps1
```

结果：全量 Maven reactor、Spotless、Alibaba Checkstyle 和 ArchUnit 通过；`RuntimeStateMachineTest` 7 项通过。deterministic E2E 状态为 `passed`，12 个持久化事件均通过 API 查询，回放返回 1 个终态事件。真实模型 provider、Milvus 和知识文档对象存储 smoke 未运行。

本次继续迭代：营养目录语义检索与 Milvus 集成

- PostgreSQL `nutrition_food` 仍是目录权威数据源。`NutritionFoodServiceImpl` 保留精确候选优先，在候选不足时调用受治理 Embedding 和独立营养 Milvus collection 进行语义召回，再按 approved/official 条件回 PostgreSQL 校验；语义链路异常时回退到精确候选。
- 新增 `NutritionCatalogIndexService` 和显式 `--nutrition-index-rebuild` 一次性入口，分批读取 approved/official 目录，按 `catalogVersion + nutritionFoodId` 生成稳定幂等 ID，并检查索引 token 与成本上限。Milvus client 在知识或营养索引任一 backend 选择 `milvus` 时共享装配。
- 营养向量 upsert 和 flush 已分离；一次重建的全部批次写入后只 flush 一次，避免逐批 flush 触发 Milvus gRPC 限流。一次性命令由 bootstrap 启动入口关闭 Spring 上下文并返回进程退出码，smoke 容器正常退出。
- deterministic Milvus smoke 索引 1000 条官方目录，分 32 批写入，输入 190637 tokens，费用为 0；Milvus metrics 的 `stored_rows_num`、加载实体数和向量索引实体数均为 1000。重复执行后仍为 1000 条，确认稳定 ID 可幂等重建。本轮没有调用真实模型 provider。

本次验证：

```powershell
.\mvnw.cmd verify -Palibaba-code-style
docker exec foodmate-milvus sh -c "curl -sS http://localhost:9091/metrics | grep 'foodmate_nutrition_codex_smoke_20261110'"
```

结果：全量 reactor 测试通过，shared 15、application 328、infra 132（20 项环境测试跳过）、api 100、bootstrap 64（42 项环境测试跳过）；Spotless、Alibaba Checkstyle 和 ArchUnit 通过。Milvus 写入、刷新、索引行数和语义查询均通过真实容器验证；知识文档 MinIO 对象链路和真实模型 provider smoke 仍待验证。

本轮补充验证（2026-11-11）：

- Docker Desktop 4.49.0 启动时因旧 AF_UNIX socket reparse-point 无法清理，先后在 `docker-secrets-engine\engine.sock` 和 `Docker\run\dockerInference` 报错。退出 Desktop 后，将旧目录保留为 `run.codex-preserved-20261111-190622`、`docker-secrets-engine.codex-preserved-20261111-190622`；本轮再次清理时保留为 `run.codex-preserved-20261111-192723`、`docker-secrets-engine.codex-preserved-20261111-192723`，重建空目录后启动成功。当前 Engine 28.5.1 为 `running`，Secrets Engine 已 `ready`，FoodMate、RocketMQ、MinIO 和 Milvus 均健康。内置升级器下载了 4.99.0 安装包，但安装器以 `4294967291` 退出；当前版本仍为 4.49.0.208700，不能据此认定旧版本的 socket 问题已永久修复。没有执行 Factory Reset 或删除数据卷。
- `foodmate` Java 镜像从本轮源码成功构建，镜像为 `foodmate-foodmate:latest`；容器内 Maven reactor 的 shared、application、infra、api 和 bootstrap 均 `BUILD SUCCESS`。
- deterministic Runtime E2E 使用该镜像完成注册、AgentRun、SSE 事件持久化和回放：12 个事件均可查询，唯一终态为 `run.completed`，`Last-Event-ID` 回放返回终态事件；测试 Session 已软删除，运行配置恢复无清理错误。
- `MilvusNutritionFoodVectorIndexIntegrationTest` 在真实 Milvus 容器中创建隔离 collection，完成营养向量写入和语义查询断言，并在结束时删除该 collection。

本轮验证命令：

```powershell
docker compose --env-file .env -f docker/compose.yml build foodmate
$env:MILVUS_IT_ENABLED = "true"
.\mvnw.cmd -pl foodmate-infra -am '-Dtest=MilvusNutritionFoodVectorIndexIntegrationTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\script\local\deterministic-agent-e2e.ps1 -RunTimeoutSeconds 180
```

结果：Docker Desktop 保持 `running`，Java readiness 返回 HTTP 200；镜像构建、真实 Milvus 语义查询和 deterministic Runtime E2E 均通过。知识文档 MinIO 对象到 Worker 的单独 smoke 由本轮新增测试验证；真实模型 provider 与完整 HTTP/RocketMQ 知识导入闭环仍待执行。

本次继续迭代：真实 MinIO 对象与知识索引 Worker deterministic smoke

- 新增 opt-in `MinioKnowledgeIndexIntegrationTest`，使用本地 MinIO 实例和唯一 `knowledge/integration-tests/` key；测试结束会删除对象并断言对象已不存在。
- 测试通过真实 `MinioObjectStorageAdapter` 上传和读取 Markdown，再调用 `KnowledgeIndexWorkerService` 解析、分块、以 deterministic provider 生成向量并写入 `MemoryKnowledgeVectorIndex`；之后验证重复索引 ID 稳定、发布后可检索、purge 可验证删除。该测试费用为 0，不请求真实模型，也不写入 PostgreSQL 或发送 RocketMQ 消息。
- 该 smoke 覆盖对象存储到 Java Worker 的链路，不替代管理端 HTTP 上传、Outbox/RocketMQ 调度和 Milvus 知识集合的完整业务闭环；这些仍是待验收项。

本次验证命令：

```powershell
$env:MINIO_IT_ENABLED = "true"
# 将 MINIO_ENDPOINT、MINIO_ACCESS_KEY、MINIO_SECRET_KEY 和 MINIO_BUCKET 从 .env 加载到当前进程环境。
.\mvnw.cmd -pl foodmate-infra -am '-Dtest=MinioKnowledgeIndexIntegrationTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd verify -Palibaba-code-style
```

结果：`MinioKnowledgeIndexIntegrationTest` 1 项通过；全量 Maven reactor `verify -Palibaba-code-style` 成功，Spotless、Alibaba Checkstyle 和 ArchUnit 均通过。全量门禁中真实 MinIO smoke 已运行；Milvus 集成测试及数据库依赖测试因对应 opt-in 环境变量未启用而跳过。

本次继续迭代：Knowledge Outbox topic 配置一致性

- 修复 `KnowledgeMapper` 在 Index/Visibility Outbox 写入时写死默认 topic、索引失败重试时也只查询默认 topic 的问题。`KnowledgeRepositoryAdapter` 现在使用与 Java consumer 一致的 `foodmate.knowledge.rocketmq.index-topic` 和 `visibility-topic` 配置，初次上传、手工重试、重索引、自动失败重投和可见性 Outbox 均保持 topic 一致。
- 增加 Mapper SQL 契约断言，确保 Outbox 写入和自动重试绑定配置 topic；增加 Repository 覆盖配置测试。生产默认 topic 和既有消息格式不变。
- 本次定向验证：

```powershell
.\mvnw.cmd -pl foodmate-infra -am '-Dtest=KnowledgeRepositoryAdapterTest,KnowledgeMapperContractTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

结果：定向测试 13 项通过；全量 `verify -Palibaba-code-style` 通过，shared 15、application 338、infra 136（22 项 opt-in 测试跳过）、api 100、bootstrap 64（42 项 opt-in 测试跳过），Spotless、Alibaba Checkstyle 和 ArchUnit 均通过。无付费参数的 `real-rag-e2e.ps1` 预检未登录、上传或调用模型，因当前运行配置不满足云路由要求而以 `RAG_E2E_FAILED` 结束。该修复消除 topic 覆盖时 producer/outbox 与 consumer 失配的配置缺陷，但不替代管理端 HTTP 上传、PostgreSQL Outbox、RocketMQ Worker 和结果回写的完整真实依赖闭环验证；本轮没有调用云模型。

本次补充验证：Knowledge 管理上传与 RocketMQ deterministic 闭环（2026-11-11）

- Compose 和 Java Runtime 为 Knowledge purge、purge result 配置 topic；Knowledge index result topic 和 Java result consumer group 也可通过环境变量覆盖。`DataRetentionResultMessageProcessor` 按配置 topic 校验结果消息，避免配置隔离 topic 后 producer/consumer 不一致。
- 新增确定性 Knowledge E2E 脚本和 PowerShell 契约检查。临时 PostgreSQL、Redis、MinIO 使用 tmpfs；RocketMQ 复用本地 broker，但使用专用 topic/group。临时 PostgreSQL 应用基线与 migration SQL 共 38 份后，只在该一次性库中调整 index、visibility、purge topic 白名单以允许隔离测试 topic；正式迁移文件和正式数据库均不修改。
- E2E 使用 deterministic embedding，关闭模型 HTTP 和云模型凭据，模型费用为 0。注册、提权、管理端上传、Outbox 发布、索引 Worker 消费和结果回写、公开检索命中、禁用后不可见以及文档清理均已通过；结果为 `status=passed`、`batch_status=completed`、`outbox_published=true`、`search_published=true`、`visibility_disabled=true`，无清理错误。
- 验证中修复了 PowerShell JDBC 主机变量插值、psql 提权输出和 Knowledge 批次状态读取的兼容问题；临时 Java 容器保留到失败日志诊断阶段，并在 finally 中停止和删除。失败报告仅输出脱敏后的连接原因。

本次验证：

```powershell
pwsh -NoProfile -File script/local/deterministic-knowledge-e2e.tests.ps1
pwsh -NoProfile -File script/local/deterministic-knowledge-e2e.ps1 -Execute -SkipBuild
docker compose --env-file .env -f docker/compose.yml config --quiet
.\mvnw.cmd verify -Palibaba-code-style
git diff --check
```

结果：Knowledge E2E 应用 38 份 SQL 文件并完整通过，临时容器清理无错误；PowerShell 契约与 AST、Compose 配置通过。全量 Maven reactor verify 成功，Spotless、Alibaba Checkstyle 和 ArchUnit 通过；opt-in 环境依赖测试按仓库规则跳过。未调用真实模型 provider，Knowledge Milvus backend 下的完整闭环仍待验证。

本次补充验证：Knowledge Milvus backend 完整闭环（2026-11-12）

- 扩展 deterministic Knowledge E2E，新增 `-VectorBackend memory|milvus`，默认仍为 `memory`。Milvus 模式生成 `foodmate_knowledge_it_<随机后缀>` 隔离 collection，启动前确认集合不存在，并确认共享 Milvus 与 Java 测试容器连接同一 Compose 网络；不操作 `.env` 配置的业务 collection。
- 测试结束后先停止并删除临时 Java 容器，再通过 Milvus REST 删除隔离 collection 并确认不存在；如果 Java 容器未停止，则跳过 collection 删除并在报告中记录清理错误。共享 Milvus 服务及其数据卷保持运行。
- Milvus backend 完整 E2E 返回 `status=passed`、`batch_status=completed`、`outbox_published=true`、`search_published=true`、`visibility_disabled=true`、`milvus_collection_cleanup_verified=true`，应用 38 份 SQL migration，清理错误为空；独立 REST 检查确认测试 collection 不存在。临时容器均已移除，FoodMate、Milvus、RocketMQ、Redis 和 MinIO 容器继续 healthy。
- 根据 Docker Desktop 弹窗完成本地恢复后，`docker desktop status` 为 `running`，Docker Engine 28.5.1 可用，`docker-secrets-engine\engine.sock` 已重新生成；FoodMate 及基础设施容器健康。本次验证仅确认当前运行状态，不能证明 socket 根因不会再次出现；既有运行目录备份保留，未执行 Factory Reset 或删除数据卷。

本次验证：

```powershell
pwsh -NoProfile -File script/local/deterministic-knowledge-e2e.tests.ps1
pwsh -NoProfile -File script/local/deterministic-knowledge-e2e.ps1 -VectorBackend milvus
pwsh -NoProfile -File script/local/deterministic-knowledge-e2e.ps1 -Execute -SkipBuild -VectorBackend milvus -TimeoutSeconds 300
docker compose --env-file .env -f docker/compose.yml config --quiet
.\mvnw.cmd verify -Palibaba-code-style
git diff --check
```

结果：PowerShell AST/契约检查和 Milvus 模式预检通过；Milvus Knowledge E2E 完整通过，隔离 collection 和临时容器均确认清理；Maven reactor `verify -Palibaba-code-style`、Spotless、Alibaba Checkstyle 和 ArchUnit 通过，opt-in 环境依赖测试按仓库配置跳过。未调用真实模型 provider。

本次补充验证：Runtime deterministic 模型节点 HTTP/RocketMQ 闭环（2026-11-12）

- `deterministic-agent-e2e.ps1` 增加显式 `-EnableDeterministicModel` 模式，默认仍关闭 Runtime 模型节点。启用时固定使用 deterministic provider/model、零价格、关闭模型 HTTP 和付费门禁，并在 finally 中恢复原 Compose 配置。
- 启用模式检查 planner、composer、eval 三个 `run.model_usage` SSE 事件、deterministic provider、success 状态、零费用及敏感 Prompt/授权上下文未进入事件；再按 SSE ID 确认三条事件均出现在持久化 ChatRun 查询中。
- 启用模式报告 `status=passed`、用量事件 3 条、持久化 3 条、费用 `0 CNY`，Run 状态 `completed`，15 条事件已持久化，会话软删除成功且清理错误为空。默认模式再次运行也通过，Runtime 模型关闭、用量事件 0 条，Run `completed`，12 条事件持久化且清理错误为空。
- Compose 启动期间提示 `foodmate-agent-runtime` 与 `foodmate-rocketmq-proxy` 为 orphan；只读检查确认二者分别已退出 7 周和 3 周。本轮未删除旧容器元数据或卷；恢复后的 `foodmate` 使用 `FOODMATE_RUNTIME_MODEL_ENABLED=false`，Java Runtime healthy。

本次验证：

```powershell
pwsh -NoProfile -File script/local/deterministic-agent-e2e.tests.ps1
pwsh -NoProfile -File script/local/deterministic-agent-e2e.ps1 -EnableDeterministicModel -RunTimeoutSeconds 180
pwsh -NoProfile -File script/local/deterministic-agent-e2e.ps1 -RunTimeoutSeconds 180
docker compose --env-file .env -f docker/compose.yml config --quiet
.\mvnw.cmd verify -Palibaba-code-style
git diff --check
```

结果：启用与默认关闭两种 Runtime 模式的 HTTP/RocketMQ E2E 均通过，模型用量事件和持久化数量符合预期且费用为 0；PowerShell AST/契约、Compose 配置和全量 Maven reactor 验证通过，Spotless、Alibaba Checkstyle 和 ArchUnit 通过。真实模型 provider smoke 仍按此前约定保留为待验证项。

本次修复：模型用量审计幂等键与事件传输标识解耦（2026-11-12）

- 发现同一 Run 的 planner、composer、eval 事件沿用同一个 envelope `request_id`；V1 `model_usage_logs.request_id` 的唯一索引因此只保留第一条用量记录，后续模型节点被 `ON CONFLICT DO NOTHING` 吸收。
- 按 V2 数据契约修正 Java 写入边界：兼容期仍使用 V1 `request_id` 列，但写入稳定的 `model_call_id`；绝不把 `V1RunEvent.request_id` 作为模型用量唯一键。旧事件缺少 `model_call_id` 时使用稳定 `event_id` 回退，并把最终幂等键写回 `usage_json.model_call_id`。
- `RuntimeEventRepository`、`V1RuntimeEventMapper` 和事件服务已改为显式传递审计键与 trace ID；新增应用单元测试覆盖同一 Run 多模型调用和旧事件回退，新增 Mapper 注解契约测试防止回归。
- deterministic Agent E2E 增加 PostgreSQL `model_usage_logs` 查询，按三条 `model_call_id` 断言各一条记录、provider/status 正确且成本为零；Docker Engine 恢复后已使用重建的 Java 镜像重新执行并通过。

本次验证：

```powershell
pwsh -NoProfile -File script/local/deterministic-agent-e2e.tests.ps1
.\mvnw.cmd -pl foodmate-application,foodmate-infra -am test "-Dtest=V1ModelUsageAuditTest,V1RuntimeEventMapperContractTest" "-Dsurefire.failIfNoSpecifiedTests=false"
.\mvnw.cmd -pl foodmate-application,foodmate-infra -am spotless:check
git diff --check
```

结果：该组历史定向检查通过；Docker Engine 不可用导致的真实 HTTP/RocketMQ E2E 缺口已在后续补充验证中完成。

本次补充验证：Docker 恢复后的 Java-only 端到端闭环（2026-11-12）

- Docker Desktop 重启并隔离损坏的 `dockerInference` 重解析点后，Engine 28.5.1 恢复；重建 `foodmate-foodmate:latest` 镜像，确保运行内容包含 `70d61a85` 的模型用量审计幂等键修复。
- deterministic Runtime 模型开启模式通过：planner、composer、eval 产生 3 条 `run.model_usage` 事件，SSE/数据库均持久化 15 条事件，`model_usage_logs` 产生 3 条记录，费用为 0，终态为 `run.completed`，`Last-Event-ID` 回放返回 1 条终态事件，会话软删除成功。
- deterministic Runtime 默认模式通过：模型用量事件和审计记录均为 0，SSE/数据库持久化 12 条事件，终态为 `run.completed`，回放和清理均成功。
- Knowledge deterministic E2E 的 memory backend 和隔离 Milvus backend 均通过：38 份迁移 SQL、管理端上传、PostgreSQL Outbox、RocketMQ Worker、索引结果回写、公开检索、禁用可见性和清理全部成功；Milvus 隔离 collection 已确认删除，费用均为 0。
- Java Chat `standard` 和 Java Embedding `qwen3-embedding-0.6b` provider 预检通过，未发起外部请求；`bge-m3` 与当前容器配置不匹配，脚本按预期拒绝。真实 provider 请求仍需明确授权后执行。

本次验证命令：

```powershell
docker compose --env-file .env -f docker/compose.yml build foodmate
pwsh -NoProfile -File script/local/deterministic-agent-e2e.ps1 -EnableDeterministicModel -RunTimeoutSeconds 180
pwsh -NoProfile -File script/local/deterministic-agent-e2e.ps1 -RunTimeoutSeconds 180
docker compose --env-file .env -f docker/compose.yml up -d milvus
pwsh -NoProfile -File script/local/deterministic-knowledge-e2e.ps1 -Execute -SkipBuild -VectorBackend memory -TimeoutSeconds 300
pwsh -NoProfile -File script/local/deterministic-knowledge-e2e.ps1 -Execute -SkipBuild -VectorBackend milvus -TimeoutSeconds 300
pwsh -NoProfile -File script/local/siliconflow-docker-chat-smoke.ps1 -Tier standard
pwsh -NoProfile -File script/local/siliconflow-docker-embedding-smoke.ps1 -EmbeddingProfile qwen3-embedding-0.6b
pwsh -NoProfile -File script/local/deterministic-agent-e2e.tests.ps1
pwsh -NoProfile -File script/local/deterministic-knowledge-e2e.tests.ps1
pwsh -NoProfile -File script/security/security-scan.tests.ps1
docker compose --env-file .env -f docker/compose.yml config --quiet
```

结果：上述 deterministic Runtime、Knowledge memory/Milvus E2E、Java provider 预检、PowerShell 契约检查、Security Scan 和 Compose 配置检查均通过；当前 Docker、脚本和 Maven 可执行链路不再引用 Python Runtime，剩余 Python/LangGraph 文本仅位于迁移基线或历史执行记录。真实模型 provider 请求在本节记录后的 2026-11-12 补充验证中已完成。

本次继续迭代：收口部署与回滚文档的 Java-only 口径

- `docxs/运维/部署与回滚.md` 已将当前启动、readiness、Secret、故障预检和回滚边界改为 Java-only；原双运行时发布/回滚流程保留为明确的历史审计附录，不再作为当前可执行命令。
- `m1-6-traffic-recovery.ps1` 的 Java readiness/metrics 预检通过；入口默认不发业务流量、不重启容器，执行流量或 Redis 故障注入必须显式传入开关。
- `m1-6-fault-matrix.tests.ps1`、`m1-6-traffic-recovery.tests.ps1` 契约检查通过；`m1-6-fault-matrix.ps1 -Scenario all -WhatIf` 读取 Java readiness、PostgreSQL 队列和审计基线，未执行重启、消息重放或数据破坏操作。

结果：部署运维文档不再把 Python/LangGraph 描述为当前运行时；Java-only 故障预检和安全边界有现场输出，真实模型 provider 请求在后续授权 smoke 中已完成。

本次继续迭代：同步业务现状文档的 Java-only 迁移口径

- `后端建设现状.md`、`MVP主链路实施状态.md`、`M1-4 Python Agent Runtime最小真实闭环实施方案.md`、`M2-1知识库与RAG实施方案.md`、`M2-2 Java Tool Gateway与SQL Agent实施方案.md` 和 `M2剩余功能执行计划.md` 已在文档入口声明迁移前 Python/双运行时内容为历史审计事实。
- 业务契约、历史测试计数和执行记录不删除；当前可执行 Runtime、模型、RAG、Tool/SQL 与 RocketMQ 入口统一指向 Java 五模块和本方案。
- `OpenAiCompatibleModelClientTest` 通过 `7/7`，覆盖 Java Chat/Embedding OpenAI-compatible 请求字段、独立凭据、响应解析、重试、认证失败和熔断；该本地 HTTP stub 证据不替代真实 provider smoke。

结果：开发者从 README、架构、实现、M1-4/M2 方案入口进入时，均能区分当前 Java-only 实现与历史 Python/LangGraph 记录；Java 模型适配器本地协议闭环有新鲜测试证据，未改变业务协议、数据库数据或运行时配置。真实模型 provider smoke 已在后续授权验证中完成。

本次继续迭代：M2-2 Tool/SQL invocation 控制面

本轮把 Tool Gateway 从“收到 Proposal 即执行”推进为可恢复的 invocation 控制边界，仍保持 V1 Proposal/Result 消息字段兼容：

- application 新增 `ToolInvocationControlPort`，由 Java 在执行工具或 `sql_read` 前提交 invocation claim；`ProposalCommand` 透传 `request_hash`、`dispatch_id` 和 `attempt`，避免使用 envelope `request_id` 作为副作用幂等键。
- infra 新增 PostgreSQL adapter。claim 使用独立 `REQUIRES_NEW` 事务锁定 `agent_runs`，复制 `admission_epoch`、`cancellation_epoch` 和 active dispatch fence；同一 Run 的 `invocation_id` 或业务 `idempotency_key` 只能命中一条事实。
- 已完成事实只按同一 `request_hash` 重放；摘要冲突返回 `SQL_IDEMPOTENCY_CONFLICT` 或 `TOOL_IDEMPOTENCY_CONFLICT`。运行中的 lease 返回 `RUNTIME_UNAVAILABLE`，过期 lease 只有同时满足工具 `retryable && idempotent` 才允许接管。
- completion 使用 owner token、Run epoch 和 dispatch fence 做 CAS。Run 取消、旧 dispatch supersede 或 fence 变化时，结果不能覆盖新执行者；SQL 执行复用 claim 生成的 `sql_query_audits` 行，避免重复审计。工具结果只回写安全摘要，完整可重放结果存入受控 `result_json`。
- 新增 `V41__m2_2_tool_sql_invocation_control.sql`、validation 和 rollback 前置检查，为 `tool_calls`/`sql_query_audits` 追加唯一幂等键、请求/结果摘要、lease、deadline、epoch 和 fence 字段；迁移只增量加结构，不删除历史记录。Docker/人工数据库不会自动执行该迁移，发布前必须先在目标库完成备份、执行和 V41 validation，再启用新镜像。本轮已在本地 `foodmate-postgres` 的 `FoodMate` 数据库执行 V41，并保留迁移后 custom-format 备份。

本轮验证：

```powershell
.\mvnw.cmd -pl foodmate-application,foodmate-infra -am '-Dtest=ToolInvocationControlGatewayTest,ToolGatewayServiceTest,ToolPolicyGatewayServiceTest,ToolGatewayAstGuardTest,FlywayV41MigrationScriptTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -pl foodmate-application,foodmate-infra -am spotless:check
git diff --check
```

结果：Application Tool Gateway 定向测试 `32/32`、V41 migration 契约测试 `2/2` 通过；编译、Spotless 和工作区空白检查通过。2026-11-12 已对当前 Docker PostgreSQL 数据卷执行 V41，validation 确认 26 个新增字段、6 个索引、4 个约束存在，`tool_calls=29`、`sql_query_audits=128` 历史记录保留，leased invocation 为 `0`。迁移后临时切换 Java 容器到 `cloud_primary / deepseek-ai/DeepSeek-V4-Flash` 并通过 SQL Agent 配置预检、PowerShell 契约检查；由于当前 PowerShell 未提供管理员凭据，真实付费 Tool/SQL Docker E2E 尚未执行，容器已恢复 `.env` 默认的付费关闭状态。

本次门禁复核（2026-11-12）：

- `mvnw.cmd -B -ntp verify -Palibaba-code-style` 返回 `0`；Shared `15` 项、Application、Infrastructure、API、Bootstrap 全量测试通过，Spotless、Alibaba Checkstyle 和 ArchUnit 均通过。
- 工作区提交后保持干净，Docker Compose 配置、安全扫描和 Java-only provider 预检继续通过。

结果：Java-only 代码和构建规范门禁取得当前时间点的直接证据；真实模型 provider smoke 已获得明确授权并通过，Phase 3/4 的外部依赖门禁全部闭合。

本次补充验证：真实模型 provider smoke（2026-11-12）

```powershell
pwsh -NoProfile -File script/local/siliconflow-docker-chat-smoke.ps1 -Tier standard -ExecuteRequest
pwsh -NoProfile -File script/local/siliconflow-docker-embedding-smoke.ps1 -EmbeddingProfile qwen3-embedding-0.6b -ExecuteRequest
```

结果：两条请求均通过 Java readiness、Docker 容器内 Java provider 和响应解析。Chat 使用 `cloud_primary / deepseek-ai/DeepSeek-V4-Flash`，`total_tokens=24`，耗时 `4398.42ms`；Embedding 使用 `Qwen/Qwen3-Embedding-0.6B`，维度 `1024`、`prompt_tokens=6`，耗时 `4825.06ms`。本次真实调用已获用户明确授权，产生的供应商用量已纳入本阶段验证记录。

本次补充迭代：Redis 准入过期租约自动提升（2026-11-12）

本轮修复 JVM 异常退出后 Redis active lease 自然过期、但没有后续 release 事件时队列可能永久等待的问题：

- application 在 `AdmissionCoordinationPort` 和 `AgentAdmissionService` 增加 `promoteQueued` 契约；`AgentAdmissionServiceImpl` 使用固定批量大小 `10`，由 `RuntimeAdmissionReconciler` 每轮定时触发。
- Redis adapter 抽取共享的候选提升逻辑。Lua promotion 在每次候选处理前清理过期 global/user active 成员和过期 queue permit，再原子检查容量、移除队列成员、创建新的 active lease；`releaseAndPromote` 与定时 promotion 共用该逻辑。
- Reconciler 先执行 Redis promotion，再以幂等方式写入 PostgreSQL promotion outbox，并继续扫描已由 Redis 提升但尚未写回的 queued Run；Redis 与 PostgreSQL 之间中途停机时可由下一轮对账恢复。
- 本轮没有新增数据库迁移；生产级长压、多实例容量、Redis 故障注入和长期防饥饿仍属于后续门禁，不由本次定向 E2E 推断完成。

本轮验证：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-infra -am '-Dfoodmate.redis-e2e=true' '-Dtest=M14AdmissionConcurrencyE2ETest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp -pl foodmate-application -am test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
```

结果：真实 Redis `M14AdmissionConcurrencyE2ETest` `10/10` 通过，新增“active lease 过期后无需 release 事件即可提升 queued Run”场景通过；application reactor 测试 `346/346` 通过；全量 verify 的 shared `15`、infra `140`（其中 `23` 个环境依赖测试按开关跳过）、api `100`、bootstrap `64`（其中 `42` 个环境依赖测试按开关跳过）均通过，Spotless、Alibaba Checkstyle 和 ArchUnit 通过。该证据只覆盖本机 Docker Redis 的过期租约恢复，不替代生产级长稳或故障矩阵。

本次补充修复：超时终态竞态下补写 promotion outbox（2026-11-12）

本轮修复 `RuntimeAdmissionReconciler.fail` 的终态竞态：当超时扫描尝试失败时发现 Run 已被其他事务裁决，仍必须执行 `releaseAndPromote`；如果释放准入同时提升了 queued Run，则立即幂等补写该 Run 的 promotion outbox，避免 Redis 已经产生 active permit、PostgreSQL 却没有可发布的 `run.promoted` 事实。新增 application 契约测试锁定该行为，并将 release promotion 与定时 promotion 保持相同的 outbox 补偿语义。

本轮验证：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-application -am '-Dtest=RuntimeAdmissionReconcilerTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp spotless:check
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml ps
git diff --check
```

结果：定向竞态测试 `1/1` 通过；全量 verify 的 shared `15`、application `347`、infra `140`（其中 `23` 个环境依赖测试按开关跳过）、api `100`、bootstrap `64`（其中 `42` 个环境依赖测试按开关跳过）均通过，Spotless、Alibaba Checkstyle 和 ArchUnit 通过。Docker Engine 可用，Java `foodmate`、PostgreSQL、Redis、RocketMQ、MinIO 和 Milvus 容器均为 healthy。

## 20. 模型节点 deadline 与失败终态收敛迭代（2026-11-12）

本轮提交说明：`feat(runtime): 收敛模型节点超时与失败终态`。

本轮将模型调用的时间边界和失败事实收敛到 application 层，避免 HTTP provider、deterministic provider 和 fallback 各自重新计算完整超时，也避免模型异常冒泡到 RocketMQ 消费者形成未分类重试：

- `RuntimeModelNodeService` 从 Run 的 `BudgetSnapshot.node_timeout_seconds`、`ModelSnapshot.model_timeout_ms` 和 `deadline_at` 计算本次节点的最早 deadline，并将同一 timeout 传给所有 provider attempt；未提供旧版模型快照时使用 15 秒兼容默认值。
- Provider 失败统一转换为脱敏的 `NodeInvocationException`，保留 provider attempt、用量、成本、延迟和 retryable 语义；响应在节点 deadline 之后返回时按 timeout 记录，保留已知用量和成本，不把密钥、Prompt 或原始响应带入事件。
- `RuntimeStateMachine` 在 planner、composer、eval 任一节点失败时按 `run.model_usage -> run.failed` 顺序发布事件并结束 dispatch。`MODEL_TIMEOUT`/Run deadline 失败不允许自动重试；供应商暂时不可用仍保留 `retryable=true`，由 Java 恢复入口按既有重试上限裁决，消息消费者不会因未捕获异常重复投递。
- 失败 `run.model_usage` 遵循 V1 字段约束：未知 token/cost 使用 `null`，成本未知时 `currency` 同样为 `null`；已完成但超时的 provider attempt 使用稳定的本地 attempt ID，并将已知 token/cost 纳入审计摘要。

本轮新增 `RuntimeStateMachineTest` 覆盖独立节点 deadline、模型超时事件顺序、未知成本字段和可重试 provider 不可用路径。

本轮验证：

```powershell
.\mvnw.cmd -pl foodmate-application -am spotless:apply
.\mvnw.cmd -pl foodmate-application -am '-Dtest=RuntimeStateMachineTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
pwsh -NoProfile -File script/local/real-sql-agent-e2e.ps1 -ExecutePaid
docker compose --env-file .env -f docker/compose.yml ps
```

定向状态机测试 `10/10` 通过，Spotless 已应用；全量 `verify -Palibaba-code-style` 成功，Shared `15/15`、Application `354/354`、Infrastructure `144`（其中 `24` 个环境依赖测试按开关跳过）、API `100/100`、Bootstrap `64`（其中 `42` 个环境依赖测试按开关跳过）通过，Spotless、Alibaba Checkstyle 和 ArchUnit 均通过。`real-sql-agent-e2e.ps1` 无凭据预检成功，确认 Java `cloud_primary / deepseek-ai/DeepSeek-V4-Flash`、Chat Key、价格审计和 fallback 关闭；付费 SQL Agent E2E 尚未执行，因为 Codex 启动的 PowerShell 进程看不到用户当前 PowerShell 中的 `FOODMATE_E2E_ADMIN_USERNAME/PASSWORD`，因此没有创建 Run，也没有发起 Chat/Tool/SQL 请求。Docker Engine、Java `foodmate`、PostgreSQL、Redis、RocketMQ、MinIO 和 Milvus 均保持 healthy。需要在已设置这两个环境变量的同一 PowerShell 进程中重新执行付费脚本，才能闭合真实 SQL Agent 门禁。

本次继续迭代：Runtime 自动恢复低基数指标（2026-11-12）

提交说明：`feat(runtime): 增加自动恢复指标`。

本轮为已有 `RuntimeCheckpointRecoveryReconciler` 增加恢复观测契约：

- `AgentOperationMetrics` 增加 `recovery` 操作，并只允许固定的 `candidate`、`recovered`、`recovery_error` 原因标签；不把 `run_id`、checkpoint digest 或异常正文写入指标标签。
- 每轮 stale checkpoint 扫描发布 `foodmate.agent.queue.depth{transport=local,operation=recovery,result=pending,reason=queue_depth}`；每个候选记录 `accepted/candidate`，成功记录 `success/recovered`，可预期的恢复拒绝记录 `failed/recovery_error`，并记录恢复耗时百分位。
- 自动恢复仍由 `FOODMATE_AGENT_AUTO_RECOVERY_ENABLED` 控制，关闭或未装配持久化端口时不读取候选，不产生重放；本轮没有改变恢复授权、checkpoint 校验、数据库结构或消息字段。

本轮验证：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-application -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-application -am '-Dtest=RuntimeCheckpointRecoveryReconcilerTest,AgentOperationMetricsTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp -pl foodmate-application -am test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
```

结果：恢复指标定向测试与既有指标测试共 `5/5` 通过；application 全量 `349/349` 通过；全量 verify 的 shared `15`、infra `140`（其中 `23` 个环境依赖测试按开关跳过）、api `100`、bootstrap `64`（其中 `42` 个环境依赖测试按开关跳过）均通过，Spotless、Alibaba Checkstyle 和 ArchUnit 通过。生产环境的自动恢复开关启用、告警阈值和长时间故障矩阵仍需在 staging/production 单独验收。

本次继续迭代：Redis admission 深度快照与低基数指标（2026-11-12）

本轮为已有 Redis 准入协调增加只读快照和运行时观测：

- `AdmissionCoordinationPort`、`AgentAdmissionService` 增加 `snapshot` 契约，只返回 global active 和 queued 的数量，不暴露 Run、用户或 Session 标识。
- Redis adapter 使用单个 Lua 脚本原子清理过期 global active 成员和过期 queued permit，再返回 active/queued 深度；不新增数据库结构、不改变现有 permit key 和消息字段。
- `RuntimeAdmissionReconciler` 每轮在 promotion 对账后写入 `foodmate.agent.queue.depth` 的 `operation=admission` 指标，状态固定为 `leased` 和 `pending`，协调不可用时沿用已有容错路径。
- `AgentOperationMetrics` 将 `admission` 纳入允许的操作标签集合，指标不写入 `run_id`、用户 ID、Session ID 或 Redis key。
- 真实 Redis E2E 新增过期 active/queued 清理快照场景；生产级长压、多实例容量、Redis 故障注入和长期防饥饿仍需后续门禁。

本轮验证：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-application -am '-Dtest=RuntimeAdmissionReconcilerTest,AgentOperationMetricsTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp -pl foodmate-infra -am '-Dfoodmate.redis-e2e=true' '-Dtest=M14AdmissionConcurrencyE2ETest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
```

结果：应用定向测试 `5/5`、application 全量 `350/350`、真实 Redis `M14AdmissionConcurrencyE2ETest` `11/11` 通过；全量 verify 的 shared `15`、infra `141`（其中 `24` 个环境依赖测试按开关跳过）、api `100`、bootstrap `64`（其中 `42` 个环境依赖测试按开关跳过）均通过，Spotless、Alibaba Checkstyle 和 ArchUnit 通过，Docker Compose 依赖保持 healthy。生产级长压、多实例容量、Redis 故障注入和长期防饥饿仍需单独验收。

## 6. 配置和部署改造

配置迁移采用一对一映射，先保留环境变量名称以降低切换风险：

| 当前配置 | Java 目标 |
| --- | --- |
| `FOODMATE_MODEL_PROVIDER_*` | Java model adapter properties |
| `FOODMATE_RAG_*` | Java embedding/Milvus properties；Java Worker 默认使用 `FOODMATE_RAG_JAVA_INDEX_BACKEND=memory`，切 Milvus 时显式设为 `milvus` |
| `FOODMATE_ROCKETMQ_*` | Java consumer/producer properties |
| `FOODMATE_AGENT_*` | Java runtime properties |
| `FOODMATE_KNOWLEDGE_*` | MinIO 和 Java 知识 Worker properties；`FOODMATE_KNOWLEDGE_JAVA_ENABLED` 默认启用 |
| `RUNTIME_JAVA_*` | Java service JWT properties；legacy HTTP 兼容通道另用 `legacy-*` 配置 |

迁移完成后保留 V1 环境变量和协议字段，避免功能迁移和配置改名同时发生；`docker/compose.yml` 当前只装配 Java `foodmate` 服务和基础设施依赖。

## 7. 测试门禁

每个阶段都必须具备：

- application 状态机单元测试；
- shared 协议序列化/哈希测试；
- infra provider timeout/retry/idempotency 测试；
- RocketMQ message contract 测试；
- Redis checkpoint 恢复测试；
- 受影响模块测试。

最终门禁：

```powershell
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-21.0.9.10-hotspot'
.\mvnw.cmd verify
```

同时运行 deterministic E2E、真实模型 smoke、RAG/Milvus integration 和 Docker compose contract tests。

## 8. 风险和回滚

- **事件不一致**：保留上一版 Java 镜像、topic、checkpoint 和 Inbox/Outbox 数据，按 dispatch/request hash 对账后回退 Java 版本；旧 HTTP 兼容入口只用于显式契约回滚。
- **重复执行工具**：以 invocation_id、proposal_id 和 request_hash 做幂等，发现重复时暂停正式 consumer group。
- **checkpoint 不兼容**：Java 读取旧 checkpoint 前做版本和 digest 校验；不兼容时进入明确失败状态，不自动覆盖。
- **模型成本异常**：默认 deterministic，真实 provider 必须通过价格配置和预算校验才允许启用。
- **RAG 索引污染**：使用独立 Java collection/profile 做验证，确认维度和 metadata 一致后再切换正式 collection。

回滚只切换 Java 镜像、consumer group、Docker service 和配置，不删除数据库数据、topic、checkpoint 或旧镜像；不通过自动恢复已删除的 Python 运行时来解决业务问题。

## 9. 完成标准

满足以下条件才算完成纯 Java 后端迁移：

- 生产请求链路不再依赖 Python 进程；
- AgentRun、工具执行、恢复、取消、预算和 SSE 行为通过契约测试；
- 模型和 RAG 适配器通过真实依赖 smoke test；
- Java Runtime 和控制面只使用 Java 构建、测试、镜像和安全扫描；
- `docker/compose.yml`、README、架构文档、配置样例和脚本不再要求 Python Runtime；
- Python Runtime 目录、镜像、Proxy 和专用配置已删除，当前可执行入口和安全扫描不再依赖 Python。

## 10. 迭代、分支和提交规范

### 10.1 分支策略

本次改造直接在当前 `main` 分支迭代。每完成一个大阶段，必须先完成该阶段的验证，再提交一次；阶段之间不使用临时分支，不把未完成的半成品提交为“完成”。当前仓库已确认处于 `main` 分支。

每次开始新阶段前检查工作区：

```powershell
git branch --show-current
git status --short
```

如果发现与当前阶段无关的修改，先保留并记录，不能覆盖、回滚或混入本阶段提交。

### 10.2 大阶段与提交点

| 阶段 | 提交时机 | 提交类型和示例 |
| --- | --- | --- |
| Phase 0 基线冻结 | 协议样例、配置映射和基线测试完成 | `docs(架构): 固化Java运行时迁移基线` |
| Phase 1 协议壳 | Java 命令入口、事件、幂等、取消和 checkpoint 测试通过 | `feat(runtime): 增加Java运行时协议壳` |
| Phase 2 状态机与工具链 | 固定状态机、工具提案、确认、恢复和 SQL 守卫通过 | `feat(runtime): 迁移Agent状态机与工具链` |
| Phase 3 模型治理 | deterministic、真实 provider、预算、fallback 和审计通过 | `feat(model): 增加Java模型路由与成本治理` |
| Phase 4 RAG Worker | 文档、Embedding、Milvus、索引和清理链路通过 | `feat(rag): 迁移知识索引与检索Worker` |
| Phase 5 切换清理 | 灰度、回滚演练、Docker 和安全扫描通过 | `chore(deploy): 切换Java运行时并清理Python依赖` |

提交标题遵循 Conventional Commits：`<type>(<scope>): <中文说明>`。允许的主要类型为 `feat`、`fix`、`refactor`、`test`、`docs`、`chore` 和 `perf`。标题使用祈使式、具体描述行为，长度控制在 72 个字符以内；不使用“完成”“更新一下”“临时修改”等无法说明内容的标题。

大阶段提交的正文应说明：

- 本次阶段带来的行为变化；
- 关键协议或配置变化；
- 已执行的验证命令及结果；
- 已知限制或下一阶段前置条件。

提交前检查：

```powershell
git diff --check
git diff --stat
git status --short
```

### 10.3 Java 代码风格

Java 代码以 Java 21 为基线，遵循仓库中的 `config/checkstyle/alibaba-java21.xml`。每个大阶段提交前必须执行：

```powershell
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-21.0.9.10-hotspot'
.\mvnw.cmd spotless:apply
.\mvnw.cmd verify -Palibaba-code-style
```

其中 Spotless 负责统一 AOSP/Google Java Format 的机械格式，Alibaba Checkstyle 负责阿里规范检查；两者同时通过才允许提交。新增公共类、公共方法和跨模块契约必须有简洁 Javadoc，异常必须带稳定错误码或明确上下文，依赖使用构造函数注入。

### 10.4 阶段完成门禁

阶段负责人在提交前必须确认：

1. 本阶段代码、测试、配置和文档已完整纳入提交；
2. 受影响模块测试通过；
3. `git diff --check` 无输出；
4. `mvnw.cmd verify -Palibaba-code-style` 通过；
5. 提交后 `git status --short` 只保留下一阶段明确需要的文件；
6. 提交说明中的验证结果与实际命令输出一致。

任何门禁失败都不提交为阶段完成；先修复问题，再重新运行对应门禁。

## 19. 取消 drain 超时收敛迭代（2026-11-12）

本轮针对取消请求长时间停留在 `requested`、`dispatched` 或 `acknowledged` 的缺口，补齐 Java 控制面的 drain 对账：

- `CancellationRepository` 增加活动取消扫描和幂等 `failed` 转换；infra Mapper 以 `requested_at`、`FOODMATE_AGENT_CANCEL_DRAIN_TIMEOUT_SECONDS` 和 Run 非终态过滤候选，不新增表或字段。
- `RuntimeAdmissionReconciler` 在同一 PostgreSQL 事务中先用 `RUNTIME_CANCEL_DRAIN_TIMEOUT` 裁决 Run 为 `failed`，写入 `run.failed` SSE outbox，失效 active dispatch/outbox，再释放 Redis admission 并补写 queued promotion outbox；只有本事务成功裁决 Run 后才标记 cancellation 为 `failed`，避免与 Runtime 终态事件反向覆盖。
- `V1RuntimeEventServiceImpl` 对 `run.completed`、`run.failed`、`run.cancelled` 和其它合法终态统一收敛同一 dispatch 的取消记录；`run.cancel_acknowledged` 仍只推进到 `acknowledged`。
- 取消超时使用现有 `requested_at` 作为起点，避免重复迁移；当前 Run 级 TimeoutSnapshot 尚未把取消 deadline 单独落列，生产配置变更需通过 staging 重启和故障注入验证后再放量。

新增 `RuntimeAdmissionReconcilerTest` 超时裁决顺序测试，以及 Cancellation/V1 Runtime Mapper 契约测试。定向验证：application `RuntimeAdmissionReconcilerTest` `3/3`，infra 取消与事件 Mapper 契约测试 `4/4` 通过；全量 `verify -Palibaba-code-style` 的 shared `15`、application `351`、infra `144`（跳过 `24` 个环境依赖测试）、api `100`、bootstrap `64`（跳过 `42` 个环境依赖测试）通过，Spotless、Alibaba Checkstyle、ArchUnit 通过；Docker Compose 中 Java `foodmate`、PostgreSQL、Redis、RocketMQ、MinIO 和 Milvus 均为 healthy。生产级消息延迟、Runtime 进程异常、多实例竞争和取消 drain 长稳仍需 staging/production 单独验收。

## 21. Redis admission 长压与多实例门禁迭代（2026-11-13）

本轮提交说明：`test(runtime): 完善Redis准入长压门禁`。

本轮修正 `M14AdmissionLongStressTest` 的测试夹具，使排队后被提升的 Run 会递归释放并纳入 active 计数，收尾阶段同时断言 active/queued Redis permit 均已清空；新增 `foodmate.stress.hold-ms` 参数，用于在本地真实 Redis 上稳定压到全局 active 上限，避免仅以瞬时低并发结果推断容量安全。

本轮验证：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-infra -am '-Dfoodmate.redis-stress=true' '-Dfoodmate.stress.seconds=30' '-Dfoodmate.stress.workers=32' '-Dfoodmate.stress.users=24' '-Dfoodmate.stress.hold-ms=20' '-Dtest=M14AdmissionLongStressTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp -pl foodmate-infra -am '-Dfoodmate.redis-e2e=true' '-Dtest=M14AdmissionConcurrencyE2ETest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
docker compose --env-file .env -f docker/compose.yml ps
```

结果：真实 Docker Redis 长压 `1/1` 通过，30 秒、32 worker、24 用户、20 ms 持有时长下 `operations=128826`、`active_max=20`、协调错误 `0`，p50 `2370us`、p95 `4628us`、p99 `6785us`，收尾 active/queued permit 均为 `0`；多实例/过期租约/优先级/Redis 不可用矩阵 `11/11` 通过。全量 verify 的 shared `15`、application `354`、infra `144`（跳过 `24` 个环境依赖测试）、api `100`、bootstrap `64`（跳过 `42` 个环境依赖测试）通过，Spotless、Alibaba Checkstyle、ArchUnit 通过，Docker Compose 服务保持 healthy。

该证据覆盖本机 Docker Redis 的容量上限、排队提升和测试夹具收尾，不等同于生产 Redis 主从切换、网络分区、进程强杀后的跨节点长稳或长期防饥饿；这些仍需 staging/production 故障矩阵验收。

## 22. Redis 准入优先级防饥饿收敛迭代（2026-11-13）

本轮修正排队准入的优先级老化边界：优先级只在有限窗口内提供加速，Redis Lua 入队脚本将优先级偏移限制为 30 秒；普通请求在等待足够时间后可以超过持续高优先级请求，避免低优先级任务永久饥饿。新增真实 Redis E2E 场景覆盖老化普通请求的提升顺序，并保留跨实例、过期租约、队列容量和 Redis 不可用矩阵。

本轮验证：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-infra -am '-Dfoodmate.redis-e2e=true' '-Dtest=M14AdmissionConcurrencyE2ETest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp -pl foodmate-infra -am spotless:check
git diff --check
```

结果：真实 Docker Redis `M14AdmissionConcurrencyE2ETest` `12/12` 通过，包含优先级加速窗口后的普通请求提升场景；Spotless 检查和 `git diff --check` 通过。该门禁仍只覆盖本机 Redis，生产 Redis 主从切换、网络分区、进程强杀后的跨节点长稳和长期防饥饿需在 staging/production 故障矩阵中继续验收。

## 23. M1-6 Redis 重启故障矩阵与队列基线迭代（2026-11-13）

本轮修正 `m1-6-fault-matrix.ps1` 的队列证据口径：故障场景不再要求全局待处理队列绝对为零，而是记录场景前后的 `queue_delta`，并以 `queue_baseline_unchanged` 判断本场景是否新增积压；`queue_drained` 保留为兼容字段并与该基线判断一致。这样可以区分既有 Inbox 积压和 Redis 重启造成的新积压，避免把环境历史数据误报为故障恢复失败。

本轮实际执行：

```powershell
pwsh -NoProfile -File script/local/m1-6-fault-matrix.tests.ps1
pwsh -NoProfile -Command '$tokens=$null; $errors=$null; [System.Management.Automation.Language.Parser]::ParseFile(''script/local/m1-6-fault-matrix.ps1'',[ref]$tokens,[ref]$errors) | Out-Null; if($errors.Count -gt 0){$errors | ForEach-Object { $_.Message }; exit 1}; Write-Output ''m1_6_fault_matrix_ast=passed'''
pwsh -NoProfile -File script/local/m1-6-fault-matrix.ps1 -Scenario redis-restart -Execute -Confirm:$false
docker compose --env-file .env -f docker/compose.yml ps
```

结果：契约测试和 PowerShell AST 检查通过；真实 `foodmate-redis` 重启后 Java readiness HTTP `200`，容器恢复为 `healthy`，恢复耗时 `12.48s`；临时业务会话可继续读取，`queue_baseline_unchanged=true`、`queue_drained=true`、五类可排空队列增量均为 `0`，重复副作用为 `0`，测试账号按脚本完成软删除清理。该证据覆盖本机单 Redis 重启，不等同于生产主从切换、网络分区、进程强杀、跨节点长稳或 staging/production 参数验收。

## 24. M1-6 Java 与基础设施重启矩阵迭代（2026-11-13）

本轮继续执行本地受控重启矩阵，覆盖 Java Runtime、PostgreSQL 和 RocketMQ broker/name server。每个场景均使用独立临时账号，故障前后读取同一业务会话，并比较场景前后的可排空队列基线；脚本不删除卷、不执行迁移或硬删除。同步清理了重启辅助函数中的不可达重复分支，保持单一 Java readiness 检查路径。

本轮执行命令：

```powershell
pwsh -NoProfile -File script/local/m1-6-fault-matrix.ps1 -Scenario java-restart -Execute -Confirm:$false
pwsh -NoProfile -File script/local/m1-6-fault-matrix.ps1 -Scenario postgres-restart -Execute -Confirm:$false
pwsh -NoProfile -File script/local/m1-6-fault-matrix.ps1 -Scenario rocketmq-restart -Execute -Confirm:$false
pwsh -NoProfile -File script/local/m1-6-fault-matrix.tests.ps1
pwsh -NoProfile -File script/local/m1-6-traffic-recovery.tests.ps1
```

结果：Java Runtime 恢复耗时 `20.17s`，PostgreSQL `12.64s`，RocketMQ broker/name server `38.77s`；三项最终状态均为 `recovered`，readiness 均返回 HTTP `200` 或容器 `healthy`，临时会话均可读取，`queue_baseline_unchanged=true`、`queue_drained=true` 且五类可排空队列增量均为 `0`，重复副作用为 `0`。该矩阵只证明本机单实例重启恢复，不覆盖生产集群切换、网络分区、ACK 丢失长稳、备份恢复或 staging/production 容量参数。

## 25. M1-6 AgentRun ACK/重放故障闭环与 Docker socket 恢复迭代（2026-11-13）

本轮修正 AgentRun 故障探针的 Run 创建提示。已登录 Run 的授权上下文默认带有 food-log 和 meal-plan 写权限，普通自然语言提示会稳定路由到需要确认的 `record` 工具，不能作为自动故障探针；`m1-6-fault-matrix.ps1` 改用 `1 + 1` 计算表达式，固定走无需人工确认的 calculator 路径。契约测试新增该提示约束，`New-CompletedAgentRun` 只有在真实 `completed` 终态后才返回。

本轮执行命令：

```powershell
pwsh -NoProfile -File script/local/m1-6-fault-matrix.tests.ps1
pwsh -NoProfile -Command '$tokens=$null; $errors=$null; [System.Management.Automation.Language.Parser]::ParseFile(''script/local/m1-6-fault-matrix.ps1'',[ref]$tokens,[ref]$errors) | Out-Null; if($errors.Count -gt 0){$errors | ForEach-Object { $_.Message }; exit 1}; Write-Output ''m1_6_fault_matrix_ast=passed'''
pwsh -NoProfile -File script/local/m1-6-fault-matrix.ps1 -Scenario outbox-ack-lost -Execute -IncludeAgentRun -Confirm:$false -RecoveryTimeoutSeconds 180
pwsh -NoProfile -File script/local/m1-6-fault-matrix.ps1 -Scenario inbox-not-ack -Execute -IncludeAgentRun -Confirm:$false -RecoveryTimeoutSeconds 180
pwsh -NoProfile -File script/local/m1-6-fault-matrix.ps1 -Scenario duplicate-event -Execute -IncludeAgentRun -Confirm:$false -RecoveryTimeoutSeconds 180
pwsh -NoProfile -File script/local/m1-6-fault-matrix.ps1 -Scenario sse-last-event-id -Execute -IncludeAgentRun -Confirm:$false -RecoveryTimeoutSeconds 180
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-21.0.9.10-hotspot'
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
docker compose --env-file .env -f docker/compose.yml ps
```

结果：契约测试和 PowerShell AST 检查通过。Outbox ACK 丢失场景在 `3.116s` 内完成重发，`send_attempts` 从 `1` 增至 `2`，事件和 assistant 消息均未重复；Inbox 提交后 ACK 丢失场景在 `2.131s` 内完成重复投递，`processing_status` 始终为 `applied`、`applied_at` 不变，重复副作用为 `0`；重复事件被 Inbox 幂等识别并复用；SSE `Last-Event-ID` 回放 `sse_gap_count=0`、`sse_duplicate_terminal_count=0`、`sse_duplicate_count=0`。四个场景的 `queue_baseline_unchanged=true`、`queue_drained=true`，均未新增可排空队列积压。全量 `verify -Palibaba-code-style` 通过：Shared `15`、Application `354`、Infrastructure `145`（跳过 `25` 个环境依赖测试）、API `100`、Bootstrap `64`（跳过 `42` 个环境依赖测试），Spotless、Alibaba Checkstyle 和 ArchUnit 均通过；Compose 业务服务保持 healthy。本轮按要求未执行真实付费 SQL Agent 门禁。

Docker Desktop 恢复过程中确认故障来自启动残留的 AF_UNIX socket ReparsePoint：`Docker/run/dockerInference`、`docker-secrets-engine/engine.sock` 和 `Docker/run/userAnalyticsOtlpHttp.sock`。在确认 backend 已退出后，通过 WSL 仅解除这些临时 socket，并把旧 `docker-secrets-engine` 目录保留为带时间戳的 `codex-stale` 备份；未删除 `docker_data.vhdx`、命名卷或执行 Factory Reset。Docker Engine `28.5.1` 已恢复为 `running`，FoodMate、PostgreSQL、Redis、RocketMQ、MinIO 和 Milvus 均为 healthy。RocketMQ 一次性初始化容器的重复 `mqadmin` 查询仍可能长时间保持 `running`，本轮在依赖健康后使用 `docker compose ... up -d --no-deps foodmate` 恢复 Java 容器；该初始化脚本的退出收敛需单独作为运维改进项验收。

## 26. RocketMQ 初始化退出收敛迭代（2026-11-13）

本轮完成上一节遗留的 RocketMQ 一次性初始化运维缺口，目标是让 `service_completed_successfully` 依赖具备明确、可验证的退出边界：

本轮提交说明为 `fix(ops): 收敛RocketMQ初始化超时与幂等退出`，最终提交 ID 以 Git 历史为准。

- `docker/rocketmq/init-topics.sh` 增加总截止时间、读写命令分别限时、`TERM`/`KILL` 子进程收敛、临时文件退出清理和正整数配置校验；Broker readiness、Topic 查询、Topic 创建、consumer group 查询/创建和最终 Topic 列表均经过统一有界包装。
- Topic 和 consumer group 继续采用幂等路径：已存在对象只读校验并跳过更新；查询超时不再盲目重复创建或更新，最终 Topic 列表为空也不会返回成功。
- `docker/compose.yml` 将这些限制映射到 `rocketmq-init`，`docker/.env.example`、`docker/README.md` 和《部署与回滚》同步说明默认值和故障处置；`foodmate` 仍必须等待 `rocketmq-init` 成功退出，禁止用 `--no-deps` 绕过门禁。
- 新增 `script/local/rocketmq-init.tests.ps1`，覆盖 Shell 有界执行/清理契约、幂等状态分支、Compose 环境映射和示例配置；真实容器使用 RocketMQ 5.2.0 镜像执行 `sh -n`。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/local/rocketmq-init.tests.ps1
docker run --rm -v "${PWD}/docker/rocketmq/init-topics.sh:/tmp/init-topics.sh:ro" apache/rocketmq:5.2.0 sh -n /tmp/init-topics.sh
docker compose --env-file .env -f docker/compose.yml config --quiet
docker compose --env-file .env -f docker/compose.yml up --force-recreate rocketmq-init
docker compose --env-file .env -f docker/compose.yml up --force-recreate rocketmq-init
docker compose --env-file .env -f docker/compose.yml ps
docker compose --env-file .env -f docker/compose.yml run --rm --no-deps -e ROCKETMQ_INIT_TIMEOUT_SECONDS=8 -e ROCKETMQ_MQADMIN_TIMEOUT_SECONDS=1 -e ROCKETMQ_MQADMIN_READ_TIMEOUT_SECONDS=1 -e ROCKETMQ_MQADMIN_KILL_GRACE_SECONDS=1 -e ROCKETMQ_BROKER_READY_ATTEMPTS=2 -e ROCKETMQ_BROKER_READY_INTERVAL_SECONDS=1 rocketmq-init
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-21.0.9.10-hotspot'
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
```

结果：Shell/Compose 契约、Shell 语法和 Compose 配置检查通过；RocketMQ 初始化容器连续两次均以退出码 `0` 完成，第二次日志确认 9 个业务 Topic、retry Topic 和 10 个 consumer group 均走已存在跳过路径，最终 Topic 列表非空。隔离的 8 秒截止预检在 `5.51s` 内以预期非零状态退出，未保持容器 running，也未修改业务数据卷。初始化脚本不再因重复 `mqadmin` 查询无限保持 `running`，超时会在总截止时间内失败并阻止 `foodmate` 启动。全量 verify 通过：Shared `15`、Application `354`、Infrastructure `145`（跳过 `25` 个环境依赖测试）、API `100`、Bootstrap `64`（跳过 `42` 个环境依赖测试），Spotless、Alibaba Checkstyle 和 ArchUnit 均通过；Compose 业务服务保持 healthy，`rocketmq-init` 最终为 `Exited (0)`。真实付费 SQL Agent 门禁按当前授权选择继续跳过。

## 27. Java-only 本地备份恢复演练（2026-11-13）

本轮完成 Java-only 本地发布链路的数据库恢复证据补齐。演练只使用当前 Docker PostgreSQL 的隔离恢复库，不修改 `FoodMate` 源库、Compose 数据卷、Flyway history 或业务表数据。

本轮提交说明为 `docs(ops): 补充Java-only备份恢复证据`，最终提交 ID 以 Git 历史为准。

- 使用 `script/sql/FoodMate/backup-restore.ps1` 以 PostgreSQL custom format 创建 `FoodMate` 备份，文件为 `script/sql/FoodMate/backups/codex_local_java_only_restore_20261113.dump`，大小 `2,011,368` bytes，SHA-256 为 `27c7530568d60bf2837e823735fc582bd0159f290011f03302dbe4bf5fdcb425`。备份目录已被 Git 忽略，文件保留为本机恢复证据。
- 备份恢复到唯一临时库 `FoodMateRestore_Codex20261113`，执行 `validation.sql` 只读校验成功；校验完成后通过 `-DropRestoreDatabaseAfterValidation` 删除临时库，并用 PostgreSQL 查询确认该库不存在。
- 恢复期间未执行真实 Chat/Embedding/SQL Agent 请求，未产生供应商费用；当前真实付费门禁继续按授权选择跳过。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/sql/FoodMate/backup-restore.tests.ps1
pwsh -NoProfile -File script/sql/FoodMate/backup-restore.ps1 -DatabaseName FoodMate -Username postgres -DockerContainer foodmate-postgres -RestoreDatabaseName FoodMateRestore_Codex20261113 -BackupFile codex_local_java_only_restore_20261113.dump -Execute -RunValidation -DropRestoreDatabaseAfterValidation -Confirm:$false
docker exec foodmate-postgres psql --no-psqlrc --tuples-only --no-align --quiet --username postgres --dbname postgres --command "SELECT COUNT(*) FROM pg_database WHERE datname = 'FoodMateRestore_Codex20261113'"
docker compose --env-file .env -f docker/compose.yml ps foodmate postgres
git diff --check
```

结果：备份/恢复契约测试通过；备份创建、隔离库恢复和 `validation.sql` 校验均返回成功，恢复库存在性查询为 `0`，Java `foodmate` 与 PostgreSQL 均为 `healthy`。本轮只证明当前开发机和当前数据库版本的可恢复性，不代表 staging/production 备份策略、跨节点灾备、RPO/RTO 或正式发布回滚已完成。

## 28. Java readiness 依赖门禁迭代（2026-11-13）

本轮补齐 Java-only 运行时的依赖级 readiness 证据，避免 `/actuator/health` 仅返回进程存活状态而掩盖关键基础设施不可用。

本轮提交说明为 `feat(ops): 补齐Java就绪依赖门禁`，最终提交 ID 以 Git 历史为准。

- 新增 `FoodMateReadinessHealthIndicator`，固定检查 PostgreSQL `SELECT 1` 和 MinIO 业务 bucket；当 `foodmate.runtime.admission.enabled=true` 时检查 Redis `PING`，当 transport 为 `rocketmq` 时检查 command Topic 是否存在可发布队列。未启用的 Redis/RocketMQ 依赖明确返回 `SKIPPED`。
- readiness 组固定包含 `readinessState,foodmateReadiness`，组件详情只允许 `UP`、`DOWN`、`SKIPPED`，不输出异常正文、连接地址、密码或其他 Secret。基础设施 Bean 使用 `ObjectProvider`，生产环境缺失依赖会让 readiness 为 `DOWN`，`local-stub` 上下文仍可加载。
- `docker/compose.yml` 健康检查改为匹配 readiness JSON 顶层 `{"status":"UP"}`，不会因嵌套组件包含 `UP` 而误判整体健康。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am '-Dtest=FoodMateReadinessHealthIndicatorTest,LocalActuatorMetricsConfigurationTest,FoodMateApplicationTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-21.0.9.10-hotspot'
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
docker compose --env-file .env -f docker/compose.yml build foodmate
docker compose --env-file .env -f docker/compose.yml up -d --force-recreate foodmate
docker compose --env-file .env -f docker/compose.yml ps foodmate postgres redis rocketmq-broker minio
curl.exe -fsS http://localhost:8080/actuator/health/readiness
curl.exe -fsS http://localhost:8080/actuator/health
git diff --check
```

结果：readiness 定向测试 `7/7` 通过；全量 `verify -Palibaba-code-style` 通过，Shared `15`、Infrastructure `145`（跳过 `25` 个环境依赖测试）、API `100`、Bootstrap `68`（跳过 `42` 个环境依赖测试），Spotless、Alibaba Checkstyle 和 ArchUnit 均通过。Docker 镜像构建成功，`foodmate`、PostgreSQL、Redis、RocketMQ Broker 和 MinIO 均为 `healthy`；实际 readiness 返回：

```json
{"status":"UP","components":{"foodmateReadiness":{"status":"UP","details":{"postgresql":"UP","minio":"UP","redis":"UP","rocketmq":"UP"}},"readinessState":{"status":"UP"}}}
```

本轮未新增数据库迁移，未修改业务数据、数据卷或 Flyway history；真实付费 SQL Agent 门禁按当前授权继续跳过。

## 29. Java-only SQL 门禁辅助入口收敛（2026-11-13）

本轮清理仓库中仍被跟踪的 `tmp/sql-test.ps1` 遗留 Python Runtime 调用，使 Java-only 约束覆盖正式脚本和辅助复核入口：

- 删除 `agent-runtime` 容器重建、Python 内嵌脚本、`paid_execution` Python 模块和 `/foodmate/internal/health/ready` 检查；辅助脚本统一重建并检查 Java `foodmate` 容器的 readiness。
- SQL Agent 路由、模型配置和付费门禁从 Java 容器环境与当前 PowerShell 进程读取，保留 `cloud_primary`、价格审计、fallback 关闭、单场景和 5 CNY 上限等 fail-closed 校验；不输出 API Key、Prompt、SQL 文本或完整回答。
- `real-sql-agent-e2e.tests.ps1` 新增辅助脚本契约，检查 Java 容器入口并拒绝旧 Runtime、Python 命令和 legacy health 路径回归。

本轮验证：

```powershell
pwsh -NoProfile -File script/local/real-sql-agent-e2e.tests.ps1
pwsh -NoProfile -Command '$tokens=$null; $errors=$null; [System.Management.Automation.Language.Parser]::ParseFile(''tmp/sql-test.ps1'',[ref]$tokens,[ref]$errors) | Out-Null; if($errors.Count -gt 0){$errors | ForEach-Object { $_.Message }; exit 1}; Write-Output ''tmp_sql_test_ast=passed'''
pwsh -NoProfile -Command '$text=Get-Content -Raw tmp/sql-test.ps1; if($text -match ''(?i)agent-runtime|python(?:\.exe)?\s+-c|paid_execution import|Invoke-AgentPython|foodmate/internal''){throw ''retired Python Runtime reference found''}; Write-Output ''tmp_java_only_patterns=passed'''
git diff --check
```

结果：正式 SQL Agent 脚本契约与 Java-only 辅助入口契约通过，PowerShell AST 通过；本轮未执行 `-ExecutePaid`，未发起 Chat、Embedding 或 SQL 请求，未产生供应商费用，也未修改业务数据。

## 30. Java Maven 模块边界门禁（2026-11-13）

本轮把 Java-only 架构边界从 Java 包依赖扩展到 Maven Reactor 结构，防止后续迭代通过 POM 重新引入已下线 Runtime 或跨越职责层：

本轮提交说明为 `test(architecture): 增加Maven模块边界门禁`。

- 新增 `MavenModuleBoundaryTest`，使用安全 XML 解析读取根 POM 和五个模块 POM，锁定正式模块集合为 `foodmate-shared`、`foodmate-application`、`foodmate-infra`、`foodmate-api`、`foodmate-bootstrap`。
- 固化直接依赖允许列表：shared 不依赖业务模块；application 只依赖 shared；infra 依赖 application/shared；api 依赖 application/shared；bootstrap 只负责装配 api/application/infra/shared。
- 对 `foodmate-domain`、`foodmate-gateway-client`、`foodmate-model`、`foodmate-orchestrator`、`foodmate-rag`、`foodmate-sql-agent`、`foodmate-tool`、`foodmate-worker`、`agent-runtime` 和 `agent-stub` 做 POM 回归检查；它们不能重新进入当前 Reactor 或模块依赖。

本轮验证：

```powershell
.\\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am spotless:apply
.\\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am '-Dtest=MavenModuleBoundaryTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
$env:JAVA_HOME='C:\\Program Files\\Microsoft\\jdk-21.0.9.10-hotspot'
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
```

结果：Maven 模块边界定向测试 `3/3` 通过；全量 `verify -Palibaba-code-style`、Spotless、Alibaba Checkstyle 和 ArchUnit 通过。未新增数据库迁移、未修改业务数据，也未执行真实付费模型或 SQL Agent 请求。

## 31. Redis 准入权威对账与 M1-6 流量恢复收敛（2026-11-13）

本轮修复 Java Runtime 重启或 Redis 状态残留后，Redis active permit 可能继续占用容量而 PostgreSQL 已无对应有效 Run 的问题，并收敛 M1-6 流量入口的确定性 AgentRun 场景。

本轮提交说明为 `fix(runtime): 对账清理陈旧准入租约`，最终提交 ID 以 Git 历史为准。

- `AdmissionReconciliationRepository` 和 MyBatis Mapper 增加 PostgreSQL 权威 Run 集合查询，只返回未删除、非终态且仍有 active dispatch 的 Run；`RuntimeAdmissionReconciler` 每轮以该集合驱动续租，空集合会清理 Redis 中全部 active permit。
- `AdmissionCoordinationPort`、`AgentAdmissionService` 增加按有效 Run 集合续租的兼容重载；Redis 适配器使用单次 Lua 对账脚本续租有效且未过期的 permit，并原子删除状态错误、permit 缺失、过期或不在权威集合内的 global/user/queue 成员；acquire/promote 同时清除用户 zset 中不存在于 global zset 的孤儿成员。
- local-stub 持久化补齐新增查询契约；应用层新增权威集合续租测试，真实 Docker Redis E2E 新增陈旧 active permit 清理后恢复容量测试。
- `m1-6-traffic-recovery.ps1` 的 AgentRun 流量改用无副作用的 `1 + 1` 计算提示，与故障矩阵保持一致，避免默认 food-log 权限把流量固定带入 `waiting_user` 确认态；入口契约新增提示回归检查。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/local/m1-6-traffic-recovery.tests.ps1
pwsh -NoProfile -Command '$tokens=$null; $errors=$null; [System.Management.Automation.Language.Parser]::ParseFile(''script/local/m1-6-traffic-recovery.ps1'',[ref]$tokens,[ref]$errors) | Out-Null; if($errors.Count -gt 0){$errors | ForEach-Object { $_.Message }; exit 1}; Write-Output ''m1_6_traffic_recovery_ast=passed'''
pwsh -NoProfile -File script/local/m1-6-traffic-recovery.ps1 -WarmupSeconds 10 -SteadySeconds 30 -Workers 4 -DrainTimeoutSeconds 60 -ExecuteTraffic
.\mvnw.cmd -B -ntp -pl foodmate-application -am '-Dtest=RuntimeAdmissionReconcilerTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp -pl foodmate-infra -am '-Dfoodmate.redis-e2e=true' '-Dtest=M14AdmissionConcurrencyE2ETest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-infra -am spotless:apply
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
docker compose --env-file .env -f docker/compose.yml build foodmate
docker compose --env-file .env -f docker/compose.yml up -d --force-recreate foodmate
docker compose --env-file .env -f docker/compose.yml ps
curl.exe -fsS http://localhost:8080/actuator/health/readiness
```

结果：流量入口契约和 AST 通过；首次使用会触发 `food_log_writer` 确认边界的提示未计入通过，改为 `1 + 1` 后重跑成功，最新采样完成 `155` 次操作（`117` 次 AgentRun、`38` 次 Proposal），`unexpected_errors=0`，业务结果为成功 `122`、拒绝 `4`、失败 `10`、superseded `9`，重复投递 `15`、重复副作用 `0`。可排空队列 `queue_delta=0`，最终 drained，队列峰值较基线增加 `2`；SSE replay 保留量不计入可排空队列。应用层测试 `4/4`、真实 Redis E2E `13/13` 通过；全量 verify 的 Shared `15`、Application `355`、Infrastructure `146`（跳过 `26` 个环境依赖测试）、API `100`、Bootstrap `71`（跳过 `42` 个环境依赖测试）通过，Spotless、Alibaba Checkstyle 和 ArchUnit 通过。Docker 镜像构建的 Maven `package` 成功，重建后的 Docker Compose 服务 healthy，readiness 顶层为 `UP`，PostgreSQL、MinIO、Redis、RocketMQ 均为 `UP`，`rocketmq-init` 以 `Exited (0)` 收敛。

本轮无新增数据库迁移，未删除 PostgreSQL/Redis 数据卷，未执行 `FLUSHDB`，未发起真实付费 Chat、Embedding 或 SQL Agent 请求；真实付费门禁按当前授权继续跳过。生产 Redis 主从切换、网络分区、进程强杀后的跨节点长稳和 staging/production 容量参数仍需单独验收。

## 32. 双 Java 实例准入与 AgentRun 恢复门禁（2026-11-13）

本轮将既有双 JVM 会话读取脚本扩展为可显式开启的 Java Runtime 多实例门禁，验证两个独立宿主 JVM 共享 PostgreSQL、Redis admission、RocketMQ Runtime 消费组和持久化 AgentRun 状态。

本轮提交说明为 `test(ops): 增加双Java实例恢复门禁`，最终提交 ID 以 Git 历史为准。

- `m1-6-dual-jvm.ps1` 默认行为保持为跨实例会话读取和单 JVM 重启回读；只有同时传入 `-EnableAdmission -IncludeAgentRun` 才开启 Redis admission 和 AgentRun 场景，避免普通读基线改变容量状态。
- 普通会话读取基线显式使用 `foodmate.runtime.transport=disabled`；只有传入 `-IncludeAgentRun` 才切换为 RocketMQ，避免不涉及 Runtime 派发的测试隐式暴露兼容 HTTP 通道。
- AgentRun 场景使用已初始化的 RocketMQ Topic/Consumer Group 和无副作用 `1 + 1` 提示，两个 JVM 分别创建一条 Run，等待两个 Run 进入 `completed`，强杀并重启 `18080` 后重新读取会话和 Run 终态；脚本拒绝接管外部占用端口，并等待自身 JVM 退出后再释放端口。
- readiness 预检统一解析 UTF-8 响应体，新增 `m1-6-dual-jvm.tests.ps1` 对参数、RocketMQ 传输切换、admission 显式开关、终态断言、端口保护和数据破坏命令进行 AST/契约校验。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/local/m1-6-dual-jvm.tests.ps1
pwsh -NoProfile -Command '$tokens=$null; $errors=$null; [System.Management.Automation.Language.Parser]::ParseFile(''script/local/m1-6-dual-jvm.ps1'',[ref]$tokens,[ref]$errors) | Out-Null; if($errors.Count -gt 0){$errors | ForEach-Object { $_.Message }; exit 1}; Write-Output ''m1_6_dual_jvm_ast=passed'''
pwsh -NoProfile -File script/local/m1-6-dual-jvm.ps1 -Workers 2 -RequestsPerWorker 4 -EnableAdmission -IncludeAgentRun -AgentRunTimeoutSeconds 120
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
docker exec foodmate-redis sh -c "redis-cli --no-auth-warning zcard foodmate:agent:admission:active && redis-cli --no-auth-warning zcard foodmate:agent:admission:queue"
docker compose --env-file .env -f docker/compose.yml ps
Invoke-RestMethod http://127.0.0.1:8080/actuator/health/readiness
```

结果：双 JVM 门禁输出 `8/8` 读取成功、错误率 `0%`、吞吐 `4.646 req/s`、P50/P95/P99 为 `24.814/210.198/285.401 ms`；两个端口创建的 AgentRun 初始状态均为 `active`，终态均为 `completed`，重启 `18080` 后第一条 Run 仍为 `completed`。M1-6 双 JVM 契约和 AST 均通过；全量 verify 的 Shared `15`、Application `355`、Infrastructure `146`（跳过 `26` 个环境依赖测试）、API `100`、Bootstrap `71`（跳过 `42` 个环境依赖测试）通过，Spotless、Alibaba Checkstyle 和 ArchUnit 通过。脚本结束后 Redis active/queue permit 均为 `0`；Docker Compose 服务保持 healthy，readiness 顶层为 `UP`，PostgreSQL、MinIO、Redis、RocketMQ 均为 `UP`。

本轮没有新增数据库迁移，未删除 PostgreSQL/Redis 数据卷，未执行 `FLUSHDB`，未发起真实付费 Chat、Embedding 或 SQL Agent 请求；真实付费门禁按当前授权继续跳过。该结果是本机单节点 Docker、双宿主 JVM、有限读取和两条确定性 AgentRun 的恢复证据，不代表生产跨节点容量、Broker 故障切换或长时间稳定性。

## 33. M1-6 故障矩阵硬门禁收敛（2026-11-13）

本轮修复故障矩阵“记录失败但返回成功”的门禁缺口，使本地重启和 ACK/重放验证可以被 CI 或发布前脚本可靠消费。

本轮提交说明为 `test(ops): 收紧故障矩阵成功门禁`，最终提交 ID 以 Git 历史为准。

- `m1-6-fault-matrix.ps1` 新增 `Get-ScenarioGateFailures`，聚合检查场景 `final_status=failed`、队列基线增长、重复副作用和 SSE 缺口；报告增加 `gate_status`、`gate_failures`，先输出完整 JSON，再在门禁失败时返回退出码 `1`。
- 原有 `try/finally` 清理和显式 Docker 容器 allow-list 保持不变；预检模式不执行重启，执行模式仍要求 `-Execute -Confirm:$false` 或显式确认。
- `m1-6-fault-matrix.tests.ps1` 增加硬门禁契约校验，避免后续只恢复报告字段而丢失非零退出码行为。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/local/m1-6-fault-matrix.tests.ps1
pwsh -NoProfile -Command '$tokens=$null; $errors=$null; [System.Management.Automation.Language.Parser]::ParseFile(''script/local/m1-6-fault-matrix.ps1'',[ref]$tokens,[ref]$errors) | Out-Null; if($errors.Count -gt 0){$errors | ForEach-Object { $_.Message }; exit 1}; Write-Output ''m1_6_fault_matrix_ast=passed'''
pwsh -NoProfile -File script/local/m1-6-fault-matrix.ps1 -Scenario java-restart
pwsh -NoProfile -File script/local/m1-6-fault-matrix.ps1 -Scenario java-restart -Execute -Confirm:$false
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
docker compose --env-file .env -f docker/compose.yml ps
Invoke-RestMethod http://127.0.0.1:8080/actuator/health/readiness
docker exec foodmate-redis sh -c "redis-cli --no-auth-warning zcard foodmate:agent:admission:active && redis-cli --no-auth-warning zcard foodmate:agent:admission:queue"
```

结果：契约和 AST 通过；真实 `java-restart` 场景重启 `foodmate` 后 readiness 恢复耗时 `26.658s`，会话读取成功，`queue_delta` 五项均为 `0`，`queue_baseline_unchanged=true`、`queue_drained=true`，报告 `gate_status=passed` 且进程退出码为 `0`。Compose 服务保持 healthy，readiness 顶层为 `UP`，PostgreSQL、MinIO、Redis、RocketMQ 均为 `UP`，Redis active/queue permit 均为 `0`。全量 verify、Spotless、Alibaba Checkstyle、ArchUnit 和 `git diff --check` 在本轮提交前继续执行并通过。

本轮没有新增数据库迁移，未删除数据卷，未执行 `FLUSHDB`，未发起真实付费 Chat、Embedding 或 SQL Agent 请求；该门禁仍只覆盖本机 Docker 容器和单场景重启，生产网络分区、跨节点 Broker 切换和长时间稳定性仍需独立验收。

## 34. M1-6 完整故障矩阵执行与恢复证据（2026-11-13）

本轮使用刚收敛的硬门禁执行完整本地 M1-6 故障矩阵，验证 Java-only Runtime 在基础设施重启、消息 ACK 丢失、重复投递和 SSE 回放下的业务状态与幂等边界。

本轮提交说明为 `test(ops): 完成全量故障矩阵门禁`，最终提交 ID 以 Git 历史为准。

- 重启场景：Java `21.756s`、PostgreSQL `12.506s`、Redis `12.226s`、RocketMQ Broker/NameServer `49.431s` 恢复；每个场景认证会话均可回读，五类可排空队列 `queue_delta` 均为 `0`。
- 消息与回放场景：Outbox ACK 丢失重发 `1` 次且事件/assistant 消息未重复；Inbox 提交后 ACK 丢失重投被识别为 duplicate，`processing_status` 和 `applied_at` 不变且无副作用；重复 Proposal/Event 均复用既有事实；SSE `Last-Event-ID` 回放 `sse_gap_count=0`、`sse_duplicate_terminal_count=0`、`sse_duplicate_count=0`。
- `java-restart`、`postgres-restart`、`redis-restart`、`rocketmq-restart`、`outbox-ack-lost`、`inbox-not-ack`、`duplicate-proposal`、`duplicate-event`、`sse-last-event-id` 共 9 个场景全部完成，报告 `gate_status=passed`、`gate_failures=[]`，脚本退出码为 `0`。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/local/m1-6-fault-matrix.tests.ps1
pwsh -NoProfile -Command '$tokens=$null; $errors=$null; [System.Management.Automation.Language.Parser]::ParseFile(''script/local/m1-6-fault-matrix.ps1'',[ref]$tokens,[ref]$errors) | Out-Null; if($errors.Count -gt 0){$errors | ForEach-Object { $_.Message }; exit 1}; Write-Output ''m1_6_fault_matrix_ast=passed'''
pwsh -NoProfile -File script/local/m1-6-fault-matrix.ps1 -Scenario all -Execute -IncludeAgentRun -Confirm:$false -RecoveryTimeoutSeconds 180
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
docker compose --env-file .env -f docker/compose.yml ps
Invoke-RestMethod http://127.0.0.1:8080/actuator/health/readiness
docker exec foodmate-redis sh -c "redis-cli --no-auth-warning zcard foodmate:agent:admission:active && redis-cli --no-auth-warning zcard foodmate:agent:admission:queue"
```

结果：完整矩阵契约、AST 和真实执行均通过；9 个场景的 `final_status` 均为预期终态，重复副作用为 `0`，队列基线均未增长，Redis active/queue permit 均为 `0`。Compose 服务保持 healthy，readiness 顶层为 `UP`，PostgreSQL、MinIO、Redis、RocketMQ 均为 `UP`。本轮只覆盖本机单节点 Docker 的受控重启和消息事实重放，不代表生产网络分区、跨节点 Broker 切换、长时间稳定性或正式发布回滚。

本轮没有新增数据库迁移，未删除数据卷，未执行 `FLUSHDB`，未发起真实付费 Chat、Embedding 或 SQL Agent 请求。

## 35. Java-only 安全扫描与密钥预检复核（2026-11-13）

本轮复核 Java-only 运行链路的仓库 Secret、忽略环境文件和 RAG/Chat 凭据边界，并把结果与当前部署文档保持一致。

本轮提交说明为 `test(security): 复核Java-only安全与密钥门禁`，最终提交 ID 以 Git 历史为准。

- `security-scan.tests.ps1` 和 `security-scan.ps1` 通过：`tracked_secret_scan_hits=0`、`working_tree_secret_scan_hits=0`、`tracked_env_files=0`、`ignored_local_secret_files=1`、`skipped_checks=0`、`security_scan_status=passed`。
- `secret-rotation-check.tests.ps1` 和 `secret-rotation-check.ps1` 通过；RAG Embedding 与 Chat 凭据分离、显式 EnvFile 脱敏加载和进程环境优先级均通过，输出未包含测试密钥值。
- 当前本地 `RUNTIME_SERVICE_JWT_ENABLED=false`，轮换预检明确记录 `service JWT rotation` 跳过；没有把本地关闭 JWT 的结果宣称为生产密钥重叠轮换完成。
- 当前部署文档的故障矩阵入口已更新为预检命令和已验证的 9 场景执行命令，Java-only 当前操作不再引用旧 Python Runtime 作为可执行路径。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/security/security-scan.tests.ps1
pwsh -NoProfile -File script/security/security-scan.ps1
pwsh -NoProfile -File script/security/secret-rotation-check.tests.ps1
pwsh -NoProfile -File script/security/secret-rotation-check.ps1
git diff --check
```

结果：四个安全/密钥入口均通过；未发现 tracked 或 working-tree Secret，未发现 tracked 环境文件，忽略的本地 `.env` 只计数不输出内容。生产 Secret 管理、JWT 重叠轮换和依赖漏洞数据库扫描仍需在目标环境按发布审批执行。

本轮没有新增数据库迁移、修改业务数据、删除数据卷或发起真实付费模型请求。

## 36. Java-only 当前状态文档收口（2026-11-13）

本轮只同步当前状态入口，避免 README、Docker 运维说明和项目路线图继续引用已经被后续 Java-only 门禁覆盖的旧结论；历史执行记录不原地改写。

- `README.md` 更新为 2026-11-13 状态，纳入 Java、PostgreSQL、Redis、RocketMQ 重启，Outbox/Inbox ACK 丢失、重复 Proposal/Event、SSE 回放共 9 个场景的 `gate_status=passed` 证据，并同步最新 Maven、readiness、容器和安全扫描结果。
- `docker/README.md` 将真实 Embedding/Chat 的当前结论更新为 Java 容器真实 provider smoke 与正式 RAG 业务闭环已通过，同时保留长稳、价格对账和生产治理边界。
- `docxs/项目/路线图.md` 与 `docxs/项目/完整功能实施TODO.md` 的当前入口、M1-4/M1-6 状态和 Agent 边界改为 Java-only；迁移前 Python/LangGraph 细节标注为历史记录，防止新增实现误读旧架构。

本轮验证命令：

```powershell
git diff --check
pwsh -NoProfile -File script/security/security-scan.tests.ps1
pwsh -NoProfile -File script/security/secret-rotation-check.tests.ps1
```

结果：文档空白检查和两项安全契约测试通过；未执行数据库迁移、数据清理、破坏性 Docker 操作或真实付费模型请求。生产依赖漏洞数据库扫描、JWT 重叠轮换、渗透测试、长稳压测和跨节点演练仍需在目标环境按发布审批执行。

## 37. Java-only 依赖扫描超时门禁修复（2026-11-13）

本轮修复 OWASP Maven dependency-check 在漏洞数据库更新无响应或子进程异常终止时可能误报安全扫描通过的问题，并把依赖扫描结果显式写入脚本输出。

本轮提交说明为 `fix(security): 防止依赖扫描超时误报`，最终提交 ID 以 Git 历史为准。

- `security-scan.ps1` 新增 `MavenDependencyCheckTimeoutSeconds` 参数，默认超时为 `180` 秒；dependency-check 通过有界进程执行器运行，超时会主动终止子进程并返回失败。
- dependency-check 状态现在区分 `not_requested`、`passed`、`failed`、`timed_out` 和 `skipped`；超时或非零退出都会加入失败列表并以退出码 `1` 结束，不再因为 `$LASTEXITCODE` 状态丢失而误报 `security_scan_status=passed`。
- `security-scan.tests.ps1` 增加静态契约检查，禁止恢复无界的 Maven 调用；实际使用 `-MavenDependencyCheckTimeoutSeconds 1` 验证返回 `maven_dependency_check_status=timed_out` 和非零退出码。
- 本轮漏洞数据库更新未完成，不能据此宣称依赖无漏洞；普通 Secret 扫描仍通过，tracked/working-tree Secret 命中均为 `0`。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/security/security-scan.tests.ps1
pwsh -NoProfile -Command '$tokens=$null; $errors=$null; [System.Management.Automation.Language.Parser]::ParseFile(''script/security/security-scan.ps1'',[ref]$tokens,[ref]$errors) | Out-Null; if($errors.Count -gt 0){$errors | ForEach-Object { $_.Message }; exit 1}; Write-Output ''security_scan_ast=passed'''
pwsh -NoProfile -File script/security/security-scan.ps1
pwsh -NoProfile -File script/security/security-scan.ps1 -RunMavenDependencyCheck -MavenDependencyCheckTimeoutSeconds 1
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
```

结果：安全脚本契约、AST、Secret 扫描和超时失败分支均符合预期；全量 Maven `verify -Palibaba-code-style` 通过，Shared `15`、Application `355`、Infrastructure `146`（跳过 `26` 个环境依赖测试）、API `100`、Bootstrap `71`（跳过 `42` 个环境依赖测试），Spotless、Alibaba Checkstyle、ArchUnit 和 `git diff --check` 均通过。

本轮没有新增数据库迁移、修改业务数据、删除数据卷或发起真实付费模型请求；完整 OWASP 漏洞数据库扫描需在网络和供应商数据库可用的目标环境重新执行。

## 38. 取消请求 deadline 持久化收敛（2026-11-13）

本轮将取消请求的 drain 截止时间从运行时计算值收敛为 PostgreSQL 持久化事实，解决 Java Runtime 重启或环境配置变化后历史取消请求被重新解释的问题。

本轮提交说明为 `feat(runtime): 持久化取消请求截止时间`，最终提交 ID 以 Git 历史为准。

- `CancellationRepository.NewCancellation` 和 `PendingCancellation` 增加 `deadlineAt`；`RuntimeCancellationServiceImpl` 使用 `FOODMATE_AGENT_CANCEL_DEADLINE_SECONDS`（默认 `30` 秒）在创建请求时计算并落库，发布 `V1CancelCommand` 时复用已持久化 deadline。
- `CancellationMapper` 的写入、查询和 drain 扫描均使用 `deadline_at`；`RuntimeAdmissionReconciler` 移除独立的 `FOODMATE_AGENT_CANCEL_DRAIN_TIMEOUT_SECONDS` 依赖，统一按 `deadline_at <= CURRENT_TIMESTAMP` 扫描活动取消记录。local-stub 和 application/infra 契约测试同步更新。
- 新增 `V42__m1_3_cancel_deadline.sql`，为历史记录按 `requested_at + 30 seconds` 回填 deadline，设置非空约束并建立 `(status, deadline_at)` 索引；新增只读 validation 和 rollback precheck。迁移只追加结构，当前本地数据库未执行。
- 真实付费 Chat、Embedding、SQL Agent 门禁继续按授权跳过；本轮不删除数据库或 Docker 数据卷，不执行 `FLUSHDB`、宽泛删除或迁移回滚。

本轮验证命令和结果以提交前实际输出为准，至少包括：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-infra -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-infra -am test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
```

实际结果：application/infra 全量测试中 Shared `15`、Application `357`、Infrastructure `149` 通过，Infrastructure 跳过 `26` 个环境依赖测试；全量 `verify -Palibaba-code-style` 中 API `100`、Bootstrap `71` 通过，Bootstrap 跳过 `42` 个环境依赖测试，Spotless、Alibaba Checkstyle、ArchUnit 和 `git diff --check` 通过。未执行 V42 数据库迁移或 validation，真实付费 Chat、Embedding、SQL Agent 门禁继续跳过。

## 39. V42 本地备份、迁移与 validation 落地（2026-11-14）

本轮将取消请求 deadline 的结构变更从“代码和脚本已就绪”推进到本地 Docker PostgreSQL 的可追溯执行状态，严格保留原库数据并验证备份可恢复。

本轮执行顺序为：

1. 对 `foodmate-postgres` 中的 `FoodMate` 数据库执行 custom-format 逻辑备份；
2. 将备份恢复到临时数据库 `FoodMate_v42_restore_20261114`，执行通用只读校验并清理临时库；
3. 执行 `migration/V42__m1_3_cancel_deadline.sql`；
4. 执行 `validation/V42__m1_3_cancel_deadline_validation.sql` 和 `rollback/R42__m1_3_cancel_deadline_precheck.sql`。

本轮证据：

- PostgreSQL 版本为 `16.14`；迁移前取消记录为 `0`，`deadline_at` 和目标索引均不存在。
- 备份文件为 `script/sql/FoodMate/backups/codex_local_v42_20261114.dump`，大小 `3,296,861` 字节，SHA-256 为 `bfacd327989f9cea2738cf2a34e187a6006cb5d2131c8b8b8415cf6234418941`；临时恢复库 validation 通过并已删除。
- V42 执行成功，历史记录回填 `0` 行；validation 确认 `deadline_at` 为 `timestamptz NOT NULL`、`idx_agent_run_cancellations_status_deadline` 存在、`invalid_deadline_rows=0`。
- R42 只读回滚前检查确认活动取消记录 `0`、已有 deadline 记录 `0`；本轮没有执行回滚、删除、`TRUNCATE`、`FLUSHDB` 或数据卷操作。

本轮受影响契约测试共 `11/11` 通过：Application `6/6`，Infrastructure `5/5`。全量 `verify -Palibaba-code-style` 通过：Shared `15`、Application `357`、Infrastructure `149`（跳过 `26` 个环境依赖测试）、API `100`、Bootstrap `71`（跳过 `42` 个环境依赖测试）；Spotless、Alibaba Checkstyle、ArchUnit 和 `git diff --check` 均通过。真实付费 Chat、Embedding、SQL Agent 门禁继续按授权跳过；目标环境迁移仍需独立备份、发布审批和 validation 记录，不能由本地执行替代。

## 40. 取消 deadline 真实门禁实现（2026-11-14）

本轮补齐取消请求 deadline 的真实 PostgreSQL 门禁代码，并把执行状态与环境事实分开记录。门禁代码已提交到 Bootstrap 测试源集，默认不改变现有测试执行策略。

- 新增 `foodmate-bootstrap/src/test/java/com/foodmate/bootstrap/e2e/M14CancellationDeadlineE2ETest.java`。测试使用真实 `UserAccountService`、`AgentRunCommandService`、`RuntimeCancellationService`、`CancellationMapper` 和 PostgreSQL：创建隔离用户与 Run，发送取消请求，断言持久化 `deadline_at - requested_at` 等于配置的 `17` 秒；再将该测试记录的 deadline 调整到过去时间，断言 `CancellationMapper.findDrainExpired` 能查到该记录。
- 测试清理仅按本次随机用户、会话和 Run 的 ID 删除关联测试事实；不执行 `TRUNCATE`、`FLUSHDB`、宽泛清理或数据卷操作。真实 Runtime、Redis admission 和消息发送由测试专用无副作用端口隔离。
- Bootstrap `test-compile` 通过；使用 `-Dfoodmate.local-e2e=false` 执行该测试时按预期跳过 `1` 项。全量 `verify -Palibaba-code-style` 通过：Shared `15`、Application `357`、Infrastructure `149`（跳过 `26` 个环境依赖测试）、API `100`、Bootstrap `72`（跳过 `43` 个环境依赖测试）；Spotless、Alibaba Checkstyle、ArchUnit 和 `git diff --check` 均通过。
- Docker Desktop 当前仍无法提供 `dockerDesktopLinuxEngine` pipe（`docker info` 报 `The system cannot find the file specified`），因此没有使用 `-Dfoodmate.local-e2e=true` 运行真实 PostgreSQL E2E，也没有把该门禁记为通过。恢复 Docker Desktop 后，应先执行该测试，再补录 PostgreSQL、备份和清理结果。
- 真实付费 Chat、Embedding、SQL Agent 门禁继续按授权跳过；生产消息延迟、多实例取消竞态、跨节点长稳和目标环境迁移仍需独立验收。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am test-compile
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am -Dfoodmate.local-e2e=false -Dtest=M14CancellationDeadlineE2ETest -Dsurefire.failIfNoSpecifiedTests=false test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
```

## 41. 生产 profile 装配与 Docker Desktop 启动恢复（2026-11-14）

本轮提交说明：`fix(ops): 修复Docker启动并补齐生产装配`。

本轮把真实 Java 实现从仅 `local` profile 扩展到 `local` 和 `prod`，并修复本机 Docker Desktop 因残留 AF_UNIX socket 无法启动的问题。该改动让生产 profile 具备与当前 Java-only 运行链路一致的数据库、控制器和 Runtime 适配器装配边界，同时不改变 `local-stub` 的隔离行为。

- API 食物和确认控制器、application 食物服务、infra PostgreSQL/Runtime/知识/保留适配器以及 MyBatis 配置统一声明 `@Profile({"local", "prod"})`；`local-stub` 的内存替身仍由独立 profile 提供。
- `application-prod.yml` 明确启用 RocketMQ transport、Redis admission 和 service JWT；生产数据库连接继续要求显式 `DB_URL`、`DB_USERNAME`、`DB_PASSWORD`，不提供开发默认值。
- 新增 `ProductionProfileAssemblyTest`，扫描编译产物，确保所有带 `local` 的真实实现同时声明 `prod`，防止生产上下文缺 Bean 的回归。
- Docker Desktop 根因是 `C:\Users\HP\AppData\Local\Docker\run\dockerInference` 和 Secrets Engine 运行目录中的残留 Windows AF_UNIX socket。已在停止全部 Docker 进程并执行 `wsl --terminate docker-desktop` 后，将临时运行目录隔离到带时间戳的备份目录，再禁用 Docker AI/Inference 可选模块并重新启动；没有删除镜像、容器、命名卷或业务数据。
- Docker 恢复后 `docker version` 返回 Client/Server `28.5.1`；Compose 中 Java `foodmate`、PostgreSQL、Redis、RocketMQ、MinIO、Milvus 及其依赖均为 `healthy`，`/actuator/health/readiness` 返回 `UP`，四项依赖均为 `UP`。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am '-Dtest=ProductionProfileAssemblyTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
docker version --format 'client={{.Client.Version}} server={{.Server.Version}}'
docker compose --env-file .env -f docker/compose.yml ps
Invoke-RestMethod http://127.0.0.1:8080/actuator/health/readiness
```

定向生产装配测试 `1/1` 通过；全量 `verify -Palibaba-code-style` 中 Shared `15`、Application `357`、Infrastructure `149`（跳过 `26` 个环境依赖测试）、API `100`、Bootstrap `73`（跳过 `43` 个环境依赖测试）通过，Spotless、Alibaba Checkstyle、ArchUnit 和 `git diff --check` 均通过。Docker Desktop、Compose 和 readiness 已恢复。真实付费 Chat、Embedding、SQL Agent 门禁按当前授权选择继续跳过；`M14CancellationDeadlineE2ETest` 的真实 PostgreSQL 执行本轮也按选择保留为未执行，不把跳过结果记为通过。Docker 临时运行目录备份仍保留在用户本地 Docker 配置目录，后续可在确认无引用后由用户自行清理。

## 42. 生产 JWT 轮换公钥环一致性门禁（2026-11-14）

本轮提交说明：`fix(security): 校验JWT当前密钥环一致性`。

本轮收敛生产 Service JWT 轮换配置的 fail-closed 边界。此前启动校验只确认公钥环非空且每个值可解析，没有确认当前签发 `RUNTIME_JAVA_KID` 是否包含在公钥环中；公钥环写错时实例可能启动成功，但签发请求会被对端拒绝。

- `ServiceJwt.PublicKeyRing` 增加精确 `kid` 查询能力；通配符只继续服务旧单公钥兼容配置，不被当作轮换公钥环的当前键证明。
- `M03ConfigurationValidator` 在 `RUNTIME_JAVA_PUBLIC_KEYS` 非空时要求 `RUNTIME_JAVA_KID` 存在于公钥环；旧 `RUNTIME_JAVA_PUBLIC_KEY` 单键兼容路径不改变。
- `M03ConfigurationValidatorTest` 新增旧键与当前键重叠、当前 `kid` 缺失和补齐后的正反例；没有读取、输出或提交任何真实私钥。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-shared,foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-infra,foodmate-bootstrap -am '-Dtest=ServiceJwtTest,M03ConfigurationValidatorTest,M03ProductionStartupMatrixTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
```

定向测试 `ServiceJwtTest` `3/3`、Bootstrap 配置校验与生产启动矩阵 `9/9` 通过；全量 `verify -Palibaba-code-style` 通过：Shared `15`、Application `357`、Infrastructure `149`（跳过 `26` 个环境依赖测试）、API `100`、Bootstrap `74`（跳过 `43` 个环境依赖测试）；Spotless、Alibaba Checkstyle、ArchUnit 和 `git diff --check` 均通过。真实生产 Secret 替换、JWT 重叠窗口、旧键撤销、供应商价格/账单对账、漏洞数据库扫描和长稳/跨节点门禁仍未由本轮完成。

## 43. Java Runtime 回答分片契约收敛（2026-11-14）

本轮提交说明：`feat(runtime): 接入Java回答分片节流`。

本轮修复 Java-only Runtime 与现行 V1/ADR 契约之间的实现缺口：状态机此前只发布 `run.eval_decided` 和 `run.completed`，没有在 Eval 决策后发布 `run.answer_stream`。现在简单请求和工具结果完成路径都在 Eval 通过后按 UTF-8 code point 切片发布回答正文；Eval 为 `degrade` 时不发布候选正文，最终结果仍由 `run.completed` 承载。

- `RuntimeStateMachine` 增加 `FOODMATE_AGENT_STREAM_CHUNK_MAX_BYTES`（默认 `2048`）和 `FOODMATE_AGENT_STREAM_CHUNK_INTERVAL_MS`（默认 `150`）的注入、范围校验和分片等待；分片范围分别限制为 `4..262144` 字节和 `0..10000` 毫秒。
- `run.answer_stream` 的事件序列继续由现有 `event_seq`、`event_id` 和 `request_hash` 生成，避免为分片引入另一套消息身份；不会逐 Token 发布 RocketMQ 消息。
- Spring 配置和 Compose 环境映射已补齐；新增 UTF-8 字节边界、非法配置和事件顺序测试。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-application -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-application -am '-Dtest=RuntimeStateMachineTest,JavaRuntimeCommandServiceImplTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
docker compose --env-file .env -f docker/compose.yml config --quiet
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
```

定向测试 `RuntimeStateMachineTest` `12/12`、`JavaRuntimeCommandServiceImplTest` `3/3` 通过；受影响模块全量测试 shared `15`、application `359` 通过；全量 `verify -Palibaba-code-style` 通过：shared `15`、application `359`、infra `149`（跳过 `26` 个环境依赖测试）、api `100`、bootstrap `74`（跳过 `43` 个环境依赖测试）；Spotless、Alibaba Checkstyle、ArchUnit、Compose 配置和 `git diff --check` 均通过。真实付费 Chat、Embedding、SQL Agent 请求未执行；生产长稳、跨节点容量、价格/账单对账和目标环境发布验收仍未由本轮完成。

## 44. Java Eval 质量观测闭环（2026-11-14）

本轮提交说明：`feat(runtime): 补齐Eval质量观测指标`。

本轮将 Java Runtime 的 Eval 结果从事件事实扩展为可聚合的质量观测：

- `AgentOperationMetrics` 增加 `foodmate.agent.eval.outcomes` Counter 和 `foodmate.agent.eval.latency` Timer；结果标签固定为 `pass`、`degrade`、`failed`，原因归类为 `tool_result_valid`、`tool_result_failed`、`provider_failure`、`schema_invalid`、`timeout`、`budget_exceeded` 或 `other`，不写入 Run、用户、Session、模型调用 ID 或异常正文。
- `RuntimeStateMachine` 为 `run.eval_decided` payload 增加 `latency_ms`，保留既有 Eval 结果和原因字段；模型节点失败通过已有非成功 `run.model_usage` 事件进入 `failed` 质量计数。
- `V1RuntimeEventServiceImpl` 只对已接受的 Eval/模型失败事件计数；持久化路径在事件、运行状态和 SSE 序列成功更新后记录，内存路径在事件追加成功后记录，重复事件不会重复计数。
- 该阶段只增加指标和契约测试，不改变 Eval 决策、事件顺序、预算、模型路由或失败终态语义；指标后端未配置时维持无操作。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-application -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-application -am test
docker compose --env-file .env -f docker/compose.yml config --quiet
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
```

结果：受影响模块测试通过，Shared `15/15`、Application `360/360`；全量 `verify -Palibaba-code-style` 通过，Shared `15`、Application `360`、Infrastructure `149`（跳过 `26` 个环境依赖测试）、API `100`、Bootstrap `74`（跳过 `43` 个环境依赖测试）；Spotless、Alibaba Checkstyle `0 violations`、ArchUnit、Compose 配置和 `git diff --check` 均通过。真实付费 Chat、Embedding、SQL Agent 请求未执行；生产指标后端接入、质量告警阈值、长稳和跨节点容量仍需在 staging/production 单独验收。

## 45. 结构化用户反馈质量观测（2026-11-14）

本轮提交说明：`feat(runtime): 纳入用户反馈质量指标`。

本轮把已落库的结构化 Agent 反馈接入 Eval 质量观测，但不改变反馈 API、数据库结构、幂等语义或审计脱敏边界：

- `AgentOperationMetrics` 增加 `foodmate.agent.eval.feedback` Counter，标签固定为 `result=helpful|unhelpful` 和 `risk=normal|high`，不包含用户、Run、Session、消息、评论或原因正文。
- `AgentFeedbackServiceImpl` 仅在反馈事实成功插入且成功审计完成后调用指标；相同幂等键重放、并发插入后复用既有事实、参数冲突、已提交反馈和持久化失败均不新增反馈计数。
- 测试覆盖正常反馈的结果/风险标签、首次创建只计数一次、幂等重放不重复计数；指标注册表不可用时继续保持无操作。
- 本轮只证明结构化反馈信号进入运行时观测，不代表人工 reviewed calibration、统一指标存储、通过率/降级率/失败率 P95/P99 告警、价格核准或账单抽样对账已经完成。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-application -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-application -am '-Dtest=AgentOperationMetricsTest,AgentFeedbackServiceImplTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp -pl foodmate-application -am test
docker compose --env-file .env -f docker/compose.yml config --quiet
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
```

定向反馈测试 `9/9` 通过；受影响模块全量测试和全量规范门禁的最终结果以本阶段执行记录为准。真实付费 Chat、Embedding、SQL Agent 请求未执行；生产指标后端、人工校准、质量告警阈值、长稳/跨节点容量和正式发布验收仍需在目标环境单独完成。

## 46. Eval 与模型路由版本快照（2026-11-14）

本轮提交说明：`feat(runtime): 固化Eval版本快照`，提交 `c9f6bd2e`。

本轮将 Eval、Prompt、模型路由和价格配置从运行时隐含状态提升为事件事实，保证反馈、审计和后续质量分析可以按同一 Run 的版本信息回溯：

- `RuntimeStateMachine` 增加可配置的 `evalRubricVersion`，默认值为 `foodmate-eval-rubric-v1`，通过 `FOODMATE_AGENT_EVAL_RUBRIC_VERSION` 注入；空值在启动构造阶段拒绝。
- `run.eval_decided` 和 `run.completed` 统一写入 `eval_id`、`prompt_version`、`rubric_version`；存在 Run 接受时模型快照时，同时写入 `route_version`、`price_version`、`provider_code` 和 `model_name`。
- 成功和失败的 `run.model_usage` 均写入 `prompt_version`、路由/价格/预算版本；Eval 节点额外写入 `eval_id` 和 `rubric_version`。失败事件保留实际 provider attempt 的脱敏用量、成本、延迟和错误码。
- 模型快照只读取既有 `V1RunCommand.RuntimeOptions.model_snapshot`，不扩大 Runtime 的授权上下文，不写入 Prompt、密钥或用户标识；本轮不新增数据库字段和迁移。
- 反馈质量指标仍沿用既有结构化反馈事实和 Micrometer Counter，版本字段从 Java Runtime 完成/Eval 事件读取；统一指标后端、人工校准、价格核准和账单对账不在本轮宣称完成。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-bootstrap -am test
.\mvnw.cmd -B -ntp -pl foodmate-application -am test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

定向验证已通过：`RuntimeStateMachineTest` `12/12`、`JavaRuntimeCommandServiceImplTest` `3/3`；模型成功和失败用量均断言 Prompt、route、price、model 快照字段。完整模块测试、规范门禁和 Compose 配置结果以 `script/sql/FoodMate/EXECUTION_RECORD.md` 的 D215 记录为准。真实付费 Chat、Embedding、SQL Agent 请求未执行，未修改数据库、Docker 数据卷或业务数据。

## 47. 模型用量版本审计查询（2026-11-14）

本轮提交说明：`feat(runtime): 补齐模型版本审计查询`，提交 `1bb1ff42`。

本轮把第 46 节产生的版本快照接入持久化审计和模型治理只读查询，保持现有表结构和脱敏边界：

- `V1RuntimeEventServiceImpl` 将 `eval_id`、`prompt_version`、`rubric_version` 与 `route_version`、`price_version`、`budget_policy_version` 一并写入 `model_usage_logs.usage_json`；不写入 Prompt 正文、授权上下文、密钥或用户标识。
- `ModelGovernanceAdminMapper` 的用量汇总按 provider、model、scene、状态及六类版本维度分组，application 端口和 API 响应新增同名快照字段，供管理端按版本核对调用成本和质量事实。
- 既有 `route_version`、`price_version`、`budget_policy_version` 列继续作为结构化筛选事实； Eval/Prompt/rubric 版本仅从脱敏 `usage_json` 读取。历史记录不执行回填，缺失字段返回 `null`。
- 新增持久化复制、汇总 SQL、application 映射和 API JSON 契约测试；不改变模型路由、预算、反馈幂等或事件顺序。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-infra,foodmate-api -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-infra,foodmate-api -am test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

定向测试 `V1ModelUsageAuditTest` `3/3`、`ModelGovernanceAdminServiceImplTest` `4/4`、`ModelGovernanceAdminMapperContractTest` `1/1`、`ModelGovernanceControllerTest` `5/5` 通过。受影响模块全量测试 Shared `15/15`、Application `362/362`、Infrastructure `150/150`（跳过 `26` 个环境依赖测试）、API `100/100`；全量 `verify -Palibaba-code-style` 通过，Bootstrap `75`（跳过 `43` 个环境依赖测试），Spotless、Alibaba Checkstyle `0 violations`、ArchUnit、Compose 配置和 `git diff --check` 均通过。真实付费 Chat、Embedding、SQL Agent 请求按授权跳过；未新增数据库迁移、未回填历史数据、未修改 Docker 数据卷或业务数据。

## 48. 完善运营用量版本审计查询（2026-11-14）

本轮提交说明：`feat(runtime): 完善模型版本审计查询`，提交 `c8e67b11`。

本轮将第 47 节的版本快照字段补齐到管理后台两条只读用量查询链：

- `AdminOperationalQueryRepository.UsageRow`、`AdminOperationalQueryService.Usage` 和 `AdminDashboardRepository.UsageRow`、`AdminDashboardService.Usage` 统一返回 `route_version`、`price_version`、`budget_policy_version`、`eval_id`、`prompt_version`、`rubric_version` 六类版本快照。
- `AdminOperationalQueryMapper` 的分页运营审计和 `AdminDashboardMapper` 的概览列表从结构化列及脱敏 `usage_json` 读取同名别名；应用层映射与 `AdminDashboardResponse` 保持字段顺序一致，API 直接序列化为 snake_case。
- 历史用量没有版本值时继续返回 `null`；不新增数据库字段、不执行数据回填、不暴露 Prompt 正文、授权上下文、密钥或用户标识。
- 新增分页用量服务映射、概览用量服务映射及两组 MyBatis SQL 契约测试，锁定六类版本字段的查询别名。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-infra,foodmate-api -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-infra,foodmate-api -am test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

验证结果：`AdminOperationalQueryServiceImplTest` `12/12`、`AdminDashboardServiceImplTest` `1/1`、`AdminOperationalQueryMapperContractTest` `3/3`、`AdminDashboardMapperContractTest` `1/1` 通过；受影响模块全量测试 Shared `15/15`、Application `364/364`、Infrastructure `151/151`（跳过 `26` 个环境依赖测试）、API `100/100`；全量 `verify -Palibaba-code-style` 通过，Bootstrap `75`（跳过 `43` 个环境依赖测试），Spotless、Alibaba Checkstyle `0 violations`、ArchUnit、Compose 配置和 `git diff --check` 均通过。真实付费 Chat、Embedding、SQL Agent 请求按用户要求跳过；未新增数据库迁移、未回填历史用量、未修改业务数据或 Docker 数据卷。

## 49. 质量反馈审计阈值（2026-11-14）

本轮将已有 `agent_feedback` 事实接入管理员运营审计报告，形成可配置、可解释的质量告警检查，不改变反馈 API、幂等规则或数据库结构：

- `AdminAuditReportRepository` 增加按时间窗口聚合反馈的端口，返回高风险反馈数、不满意反馈数和最早质量反馈时间；MyBatis 查询只读取 `high_risk`、`helpful`、`created_at` 和 `is_deleted`，不读取评论、原因 JSON 或其他业务载荷。
- `AdminAuditReportServiceImpl` 增加质量窗口和两个阈值配置。质量窗口默认 60 分钟，最大 10080 分钟；高风险阈值默认 1，不满意阈值默认 3，所有配置必须为 1 至 1000000 的整数。非法配置在启动构造阶段失败，避免静默放宽告警边界。
- 审计报告增加 `quality_window_minutes`；新增 `AGENT_FEEDBACK_QUALITY` 检查项，达到阈值时返回 `attention` 和稳定原因码 `HIGH_RISK_FEEDBACK`、`UNHELPFUL_FEEDBACK_THRESHOLD`，未达到时返回 `passed`。质量检查与既有操作审计、Outbox、知识导入和 DLQ 检查共同决定报告总状态。
- `local-stub` 返回零值质量摘要；应用服务、MyBatis SQL 和 API JSON 契约测试覆盖清洁报告、阈值触发、非法配置、软删除过滤字段和响应字段。未新增数据库迁移、未回填历史反馈、未执行真实付费 Chat、Embedding 或 SQL Agent 请求。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-infra,foodmate-api -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-infra,foodmate-api -am '-Dtest=AdminAuditReportServiceImplTest,AdminAuditReportMapperContractTest,AdminAuditReportControllerTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-infra,foodmate-api -am test
```

受影响模块全量测试通过：Shared `15`、Application `366`、Infrastructure `151`（跳过 `26` 个环境依赖测试）、API `100`；Spotless、Alibaba Checkstyle、ArchUnit、Compose 配置和 `git diff --check` 的最终门禁结果以执行记录 D218 为准。真实付费 provider 请求按授权跳过。

## 50. 统一指标暴露与生产默认关闭（2026-11-14）

本轮把 Java Runtime 已有的 Eval、反馈、延迟和运行操作指标接入 Prometheus 格式出口，并收紧 profile 级暴露边界：

- `foodmate-bootstrap` 增加 `micrometer-registry-prometheus`，使 Actuator `/actuator/prometheus` 能够读取同一 Micrometer 注册表；不新增动态标签，不改变既有指标名称、标签集合或计数时机。
- `application-local.yml` 将暴露列表固定为 `health,info,metrics,prometheus`，Prometheus exporter 默认开启，并允许通过 `FOODMATE_MANAGEMENT_PROMETHEUS_ENABLED` 显式关闭。
- `application-prod.yml` 默认只暴露 `health,info`，Prometheus exporter 默认关闭；生产接入内部抓取时必须同时设置 `FOODMATE_MANAGEMENT_ENDPOINTS=health,info,prometheus` 与 `FOODMATE_MANAGEMENT_PROMETHEUS_ENABLED=true`，并由部署网络 ACL 限制来源。禁止设置 `*` 暴露全部 Actuator 端点。
- 配置契约测试覆盖 local 的 metrics/prometheus 开关、prod 的默认关闭值和生产通配符拒绝；Docker 运维文档补充启用条件和安全边界。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am '-Dtest=LocalActuatorMetricsConfigurationTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

定向配置测试 `5/5`、M03 配置校验 `4/4`、生产启动矩阵 `6/6` 通过；local-stub 打包应用临时启动后 `/actuator/metrics` 和 `/actuator/prometheus` 均返回 HTTP `200`，Prometheus 响应包含标准 `# HELP` 和 JVM 指标。完整测试、Spotless、Alibaba Checkstyle、ArchUnit、Compose 配置和 `git diff --check` 的最终结果以执行台账 D219 为准。未启动真实生产监控系统，未配置或验证生产告警阈值，未执行真实付费 Chat、Embedding、SQL Agent 请求，也未修改数据库、Docker 数据卷或业务数据。

## 51. 模型成本完整性审计（2026-11-14）

本轮把模型用量版本审计从“能查询”推进到“能发现完整性缺口”，不改变模型调用、预算、路由和失败语义：

- application 新增 `AdminAuditReportRepository.ModelCostIntegritySummary`，由既有运营审计报告服务生成 `MODEL_COST_INTEGRITY` 检查项；缺 Token、缺价格版本、缺成本计入 `pending_count`，负成本和币种不一致计入 `failed_count`，原因码固定为 `MISSING_MODEL_TOKENS`、`MISSING_MODEL_PRICE`、`MISSING_MODEL_COST`、`INVALID_MODEL_COST`、`MODEL_CURRENCY_MISMATCH`。
- PostgreSQL Mapper 使用单条只读 CTE 聚合 `model_usage_logs` 和 `model_price_versions`。只统计 `status IN ('success','degraded')` 且未软删除的调用；失败调用可能合法没有完整用量，继续排除。Token 只接受非负十进制 `input_tokens`、`output_tokens`、`total_tokens`；非 deterministic provider 的 `price_version` 必须非空且能匹配价格事实，deterministic provider 保留本地 stub/零成本例外；成本必须非空且不为负；当用量摘要显式带币种时，必须与价格版本币种一致。
- `V1RuntimeEventServiceImpl` 将 `cost.currency` 复制到脱敏 `usage_json` 顶层，供后续审计和运营查询使用；不保存成本明细之外的 Prompt、原始 provider 响应、授权上下文、用户标识或密钥。
- `local-stub` 返回零值摘要，管理端新增检查标签“模型成本完整性”；不存在问题时不会改变既有报告总状态，发现问题时与操作审计、Outbox、知识导入、DLQ 和反馈质量检查共同使报告进入 `attention`。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-infra,foodmate-api -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-infra,foodmate-api -am "-Dtest=AdminAuditReportServiceImplTest,AdminAuditReportMapperContractTest,AdminAuditReportControllerTest,V1ModelUsageAuditTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
npm run typecheck --prefix foodmate-ui
git diff --check
```

定向测试 `12/12` 通过；全量 `verify -Palibaba-code-style` 通过：Shared `15`、Application `367`、Infrastructure `151`（跳过 `26` 个环境依赖测试）、API `100`、Bootstrap `77`（跳过 `43` 个环境依赖测试）；Spotless、Alibaba Checkstyle `0 violations`、ArchUnit、Compose 配置、前端 TypeScript 类型检查和 `git diff --check` 均通过。代码提交为 `f1b56c80`，本节和执行台账随后以独立文档提交同步。未新增数据库迁移、未回填历史用量、未修改 Docker 数据卷或业务数据，真实付费 Chat、Embedding、SQL Agent 请求按授权跳过。

## 52. Prometheus 告警规则契约与部署文档收敛（2026-11-14，提交 `210b9455`）

本轮把第 50 阶段的 Prometheus 指标出口推进到可交付的告警规则契约和部署操作说明，不宣称已完成生产监控平台接入：

- 新增 `docker/prometheus/foodmate-agent-runtime-alerts.yml`，以 30 秒评估间隔提供五条默认规则：Eval 失败率超过 5% 持续 10 分钟、Eval 降级率超过 20% 持续 15 分钟、Eval P95 延迟超过 2 秒持续 10 分钟、待处理队列深度超过 100 持续 10 分钟、任一传输/操作类别失败率超过 5% 持续 10 分钟。
- 失败率表达式按 `application` 或 `application/transport/operation` 聚合，并使用 `clamp_min(..., 0.1)` 作为低流量保护；规则只引用 `foodmate_agent_eval_outcomes_total`、`foodmate_agent_eval_latency_seconds`、`foodmate_agent_queue_depth` 和 `foodmate_agent_operations_total` 及现有固定标签，不引入 Run、用户、Session、模型调用 ID 或异常正文。
- 新增 `script/ops/prometheus-alert-rules.tests.ps1`，检查规则名称、Prometheus 指标名、告警持续时间、阈值、固定信号标签和敏感字段边界；若本机存在 `promtool`，额外执行 `promtool check rules`，否则明确输出仅完成静态契约检查。
- `docker/README.md` 与 `docxs/运维/部署与回滚.md` 说明外部 Prometheus 的 `rule_files` 加载、生产 `/actuator/prometheus` 双开关和 ACL、staging 基线校准、告警处置顺序以及禁止清空数据卷或绕过 Java Runtime 的边界；Compose 不自动启动 Prometheus。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/ops/prometheus-alert-rules.tests.ps1
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

规则契约脚本通过；当前环境未安装 `promtool` 时只执行静态契约检查。Compose 配置和 `git diff --check` 通过；未启动 Prometheus、未连接 Alertmanager、未执行 staging/production 告警通知或容量验收，真实付费 Chat、Embedding、SQL Agent 请求按授权跳过。

## 53. 模型成本账单抽样对账契约（2026-11-14，提交 `887f732b`）

本轮把价格核准和供应商账单对账中可以在仓库内固化的输入、查询和失败边界收敛为只读运维契约，不伪造外部账单证据：

- 新增 `script/ops/model-cost-billing-reconciliation.ps1`，使用结构化 CSV 输入和 `Import-Csv` 校验 provider、model、price version、币种、非负账单金额及限定时间窗口；重复键、非法时间、负金额和缺失字段直接失败。
- PostgreSQL 查询只统计 `model_usage_logs` 中未软删除的 `success/degraded` 调用，按 provider/model/price_version/currency 聚合成本和调用数，并通过 `model_price_versions` 与成功的 `model.price.create` `operation_audits` 检查价格事实和人工确认审计证据；脚本不执行任何写入、迁移、删除、清空队列或数据卷操作。
- 对账状态固定为 `matched`、`cost_difference`、`missing_usage`、`missing_usage_cost`、`currency_mismatch`、`price_approval_evidence_missing` 和 `usage_without_billing`；任一非 `matched` 行返回 `billing_reconciliation_status=attention` 和退出码 `2`，避免空库或缺账单被误报为通过。
- 新增 `script/ops/model-cost-billing-reconciliation.tests.ps1`，验证 CSV 正例、负金额拒绝、只读 SQL 关键字、模型用量/价格/审计表引用和 `ValidateOnly` 输出；Docker/部署文档补充受控账单文件、人工复核、数据库名保护和原始账单保留边界。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/ops/model-cost-billing-reconciliation.tests.ps1
git diff --check
```

契约测试通过；当前本地数据库的模型用量和价格表为空，未导入真实供应商账单，因此未执行出“对账通过”结论。真实账单授权、目标环境只读连接、人工价格核准、账单差异解释、生产长稳/跨节点容量和正式发布验收仍需目标环境证据。

## 54. JWT 重叠轮换预检收敛（2026-11-14，提交 `760c8097`）

本轮把 Service JWT 轮换从“公钥环格式可解析”推进到可阻断错误发布的配置预检，不读取或输出真实密钥：

- `script/security/secret-rotation-check.ps1` 纳入 `RUNTIME_JAVA_PRIVATE_KEY`、单公钥兼容项和 legacy 公钥项的环境文件白名单；启用 `RUNTIME_SERVICE_JWT_ENABLED=true` 时，签发私钥、`RUNTIME_JAVA_KID` 和公钥配置缺一项即失败，当前 `kid` 必须精确存在于公钥环或兼容单键映射中。
- `-RequireJwtOverlap` 作为发布前显式门禁，要求至少两把 Java 公钥并再次确认当前 `kid` 在环中；默认本地 JWT 关闭时仍只输出跳过，不把关闭状态当作轮换通过。
- `secret-rotation-check.tests.ps1` 新增双键重叠正例、旧单公钥兼容正例，以及缺私钥、单键和未知当前 `kid` 的失败正例；测试 fixture 只使用占位字符串，不调用真实签名服务、不读取供应商 Secret。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/security/secret-rotation-check.tests.ps1
pwsh -NoProfile -Command '$tokens=$null; $errors=$null; [System.Management.Automation.Language.Parser]::ParseFile("script/security/secret-rotation-check.ps1",[ref]$tokens,[ref]$errors) | Out-Null; if($errors.Count -gt 0){$errors | ForEach-Object { $_.Message }; exit 1}; Write-Output "secret_rotation_ast=passed"'
pwsh -NoProfile -File script/security/secret-rotation-check.ps1
git diff --check
```

契约、PowerShell AST 和默认本地预检通过；当前本地 `RUNTIME_SERVICE_JWT_ENABLED=false`，因此真实重叠门禁未执行。生产 Secret 注入、旧键撤销、重叠窗口、回滚演练、依赖漏洞数据库扫描、长稳/跨节点容量和正式发布验收仍需目标环境证据。

## 55. Eval 人工校准门禁收敛（2026-11-14）

本轮把生产 Eval 质量闭环中可以在仓库内固化的人工校准输入和失败边界收敛为离线、只读契约，不访问数据库、Prometheus 或真实 provider：

- 新增 `script/ops/eval-calibration-gate.ps1`，要求 CSV 提供 `sample_id`、`eval_id`、provider/model、Prompt/rubric/route/price 版本、自动结果、人工结果、评审人、评审时间和延迟；结果只允许 `pass`、`degrade`、`failed`。
- 校准文件必须至少达到 `MinimumSamples`，所有样本必须使用同一组 provider/model/prompt/rubric/route/price 版本；重复 `sample_id`、非法时间/延迟、空版本和未知结果直接拒绝。额外列命中 Prompt、回答、评论、凭据或授权字段时直接拒绝，避免把原文或秘密带入校准附件。
- 输出只包含样本总数、版本键、自动/人工结果计数、分歧率和 P95 延迟；分歧率或可选 P95 超阈值返回 `calibration_status=attention` 和退出码 `2`，通过才返回 `calibration_status=passed`。
- `eval-calibration-gate.tests.ps1` 覆盖通过、阈值告警、重复样本和敏感列拒绝；脚本不执行 HTTP、Docker、SQL 或任何写入操作。该契约为生产人工评审提供可审计输入格式，不代表已经取得人工评审、统一指标后端或生产质量结论。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/ops/eval-calibration-gate.tests.ps1
pwsh -NoProfile -Command '$tokens=$null; $errors=$null; [System.Management.Automation.Language.Parser]::ParseFile("script/ops/eval-calibration-gate.ps1",[ref]$tokens,[ref]$errors) | Out-Null; if($errors.Count -gt 0){$errors | ForEach-Object { $_.Message }; exit 1}; Write-Output "eval_calibration_gate_ast=passed"'
git diff --check
```

契约测试和 PowerShell AST 通过；本轮没有真实人工评审文件、没有发起 Chat/Embedding/SQL Agent 请求、没有写入数据库或 Docker 数据卷。生产人工校准、统一指标后端、价格/账单对账、长稳/跨节点容量、依赖漏洞数据库扫描和正式发布验收仍需目标环境证据。

## 56. OWASP 扫描缓存边界收敛（2026-11-14，代码提交 `1a3879fd`）

本轮只改进 Java-only 安全扫描的执行边界，解决共享 Maven 漏洞库更新锁导致的无界等待风险，不宣称漏洞库扫描通过：

- `script/security/security-scan.ps1` 新增 `-MavenDependencyCheckOffline`。启用后传入 `-DautoUpdate=false`，只使用已有本地漏洞库；缓存缺失或扫描失败仍返回失败，不降级为通过。
- 新增 `-MavenDependencyCheckDataDirectory`，按显式路径传入 dependency-check 的 `data.directory`，用于目标环境把扫描缓存与共享 Maven 目录隔离；该参数和 offline 参数都必须与 `-RunMavenDependencyCheck` 一起使用。
- 输出新增 `maven_dependency_check_mode=not_requested|online|offline`，并保留 `not_requested|passed|failed|timed_out|skipped` 状态；默认在线扫描仍使用 180 秒有界进程，超时主动终止子进程。
- `security-scan.tests.ps1` 增加双模式、隔离目录和显式执行开关的静态契约；README 说明残留锁时的隔离方式。未删除或修改用户 Maven 缓存，不执行真实漏洞库更新。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/security/security-scan.tests.ps1
pwsh -NoProfile -Command '$tokens=$null; $errors=$null; [System.Management.Automation.Language.Parser]::ParseFile("script/security/security-scan.ps1",[ref]$tokens,[ref]$errors) | Out-Null; if($errors.Count -gt 0){$errors | ForEach-Object { $_.Message }; exit 1}; Write-Output "security_scan_ast=passed"'
git diff --check
```

安全扫描契约和 PowerShell AST 通过；本轮按授权未执行真实 OWASP 漏洞库更新，当前漏洞库仍不能据此判断无漏洞。真实缓存准备、目标环境网络、漏洞库更新、长稳/跨节点容量和正式发布验收仍需独立证据。

## 57. 知识 Worker 确定性门禁收敛（2026-11-14，代码提交 `400d5b38`）

本轮修复确定性知识 E2E 的临时环境边界，确保 Java readiness 所需的 MinIO bucket 在临时服务中显式存在，并避免从项目 `.env` 继承真实 provider 配置：

- `deterministic-knowledge-e2e.ps1` 在临时 MinIO readiness 后使用 AWS SigV4 签名 PUT 创建 `foodmate-knowledge-it` bucket；请求使用空 payload hash，并接受首次创建或已存在的响应。
- 临时 Java 容器显式清空 Chat/Embedding provider 的 API key 和 base URL，同时继续固定 `FOODMATE_RAG_EMBEDDING_PROVIDER=deterministic`，因此本轮 E2E 不会发起真实模型请求。
- `deterministic-knowledge-e2e.tests.ps1` 增加 bucket 初始化、payload hash、阶段标记、provider 地址/密钥清空及 PowerShell 只读变量保护断言。
- `VectorBackend=memory` 完整门禁通过：数据库迁移 `40` 个版本，批次 `379948571325108224`、文档 `379948571337691136` 均完成；Outbox 发布、索引结果、公开检索、禁用可见性和删除链路全部通过，临时资源清理无错误，成本为 `0`。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/local/deterministic-knowledge-e2e.tests.ps1
pwsh -NoProfile -Command '$tokens=$null; $errors=$null; [System.Management.Automation.Language.Parser]::ParseFile("script/local/deterministic-knowledge-e2e.ps1",[ref]$tokens,[ref]$errors) | Out-Null; if($errors.Count -gt 0){$errors | ForEach-Object Message; exit 1}; "knowledge_e2e_ast=passed"'
pwsh -NoProfile -File script/local/deterministic-knowledge-e2e.ps1 -Execute -SkipBuild -VectorBackend memory
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

契约测试、PowerShell AST、确定性 memory/Milvus 知识 E2E、全量 Maven/Alibaba 代码规范门禁和 Compose 配置均通过。真实 Chat、Embedding、SQL Agent、漏洞库更新及其他付费/外部门禁按当前授权跳过；未修改业务数据或 Docker 数据卷。

## 58. Milvus 确定性知识门禁复验（2026-11-14）

本轮在现有 Docker Compose Milvus healthy 的前提下，复验 Java Knowledge Worker 的真实 Milvus backend，不调用真实 Chat/Embedding provider，也不触碰正式 collection：

- 脚本使用 `foodmate_knowledge_it_1aba8fb05b48` 唯一 collection，并在运行前确认不存在；Java 临时容器使用 deterministic Embedding，MinIO、PostgreSQL、Redis 和 RocketMQ 均使用隔离资源与 topic/group。
- 上传批次 `379952197770678272`、文档 `379952197787455488` 最终为 `completed`；Outbox 发布、索引结果、公开检索、禁用可见性和删除链路均通过。
- 运行报告 `milvus_collection_cleanup_verified=true`、`cleanup_errors=[]`、`cost_cny=0`；数据库迁移 `40` 个版本；正式 Compose 服务保持 healthy。

本轮验证命令：

```powershell
pwsh -NoProfile -File script/local/deterministic-knowledge-e2e.tests.ps1
pwsh -NoProfile -File script/local/deterministic-knowledge-e2e.ps1 -Execute -SkipBuild -VectorBackend milvus
docker compose --env-file .env -f docker/compose.yml ps
git diff --check
```

Milvus 本地 backend 证据已补齐；真实 provider、漏洞数据库、生产长稳、跨节点容量和正式发布验收仍按既定边界单独执行。

## 59. 全量 Java 门禁复验（2026-11-14）

本轮在当前 `main` 工作区重新执行仓库规定的全量 Java 构建和规范门禁，确认前序改造没有引入回归：

- `mvnw.cmd -B -ntp verify -Palibaba-code-style` 成功；Shared `15`、Application `367`、Infrastructure `151`（其中 `26` 个环境依赖测试按既有开关跳过）、API `100`、Bootstrap `77`（其中 `43` 个环境依赖测试按既有开关跳过）通过。
- Spotless、Alibaba Checkstyle（`0 violations`）和 ArchUnit 均通过；测试期间只出现既有 Mockito 动态 Agent 警告，没有失败或错误。
- 本轮未执行真实 Chat/Embedding、付费 SQL Agent、在线 OWASP 漏洞库、生产 JWT/账单/人工校准、长稳容量或跨节点门禁；不把本地构建通过扩展为这些外部验收结论。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
git diff --check
git status --short
```

全量 Java 门禁复验通过；外部门禁继续按授权保留为后续独立证据。

## 60. Legacy HTTP 兼容入口显式开关（2026-11-14）

本轮将迁移收尾阶段仍保留的三类 HTTP Runtime 入口统一收敛为显式兼容能力，避免默认启动时继续暴露已由 RocketMQ 承担的内部 HTTP 派发面：

- `JavaRuntimeController`、`RuntimeGatewayController` 和 `RuntimeProposalController` 使用 `@ConditionalOnProperty`，仅在 `foodmate.runtime.legacy-http.enabled=true` 时装配；默认值来自 `FOODMATE_RUNTIME_LEGACY_HTTP_ENABLED=false`。
- `docker/compose.yml` 和 `docker/.env.example` 透传该开关并保持关闭；默认 Compose 启动不会注册三个 Runtime HTTP 兼容 Controller，也不会因 MQ 不可用自动回退 HTTP。
- `RuntimeGatewayControllerTest` 和 `M15FoodLogWriterHttpE2ETest` 显式打开开关，继续覆盖兼容 HTTP 契约；新增 `RuntimeLegacyHttpGuardTest` 验证默认配置下三个 Controller 均未注册。
- 该开关不影响正式 RocketMQ consumer、Java Runtime 状态机、SSE 或模型治理链路。人工回滚窗口必须同步记录开启时间、调用方、回滚原因和关闭结果，结束后重新创建容器使配置生效。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-api -am spotless:apply
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
git status --short
```

验证结果：Spotless 自动修复 `RuntimeLegacyHttpGuardTest` 格式后，全量 `verify -Palibaba-code-style` 通过；Shared `15`、Application `367`、Infrastructure `151`（跳过 `26` 个环境依赖测试）、API `101`、Bootstrap `77`（跳过 `43` 个环境依赖测试）无失败或错误，Spotless、Alibaba Checkstyle `0 violations` 和 ArchUnit 均通过。Compose 配置和工作区空白检查通过。真实 Chat/Embedding、付费 SQL Agent、在线 OWASP、生产 JWT/账单/人工校准、长稳容量和跨节点验收按授权继续跳过，未修改数据库、Docker 数据卷或业务数据。

## 61. Java Runtime HTTP 兼容面统一收口（2026-11-14）

本轮补齐上一轮开关遗漏的 Java Runtime 自身 HTTP 入口，并清理活跃 Java 契约中的 Python 运行时表述：

- JavaRuntimeController 与两个 legacy Controller 共用 foodmate.runtime.legacy-http.enabled，默认 Java-only Compose 只通过 RocketMQ 处理业务派发；兼容测试或人工回滚窗口显式开启后才注册三类 Runtime HTTP 入口。
- RuntimeLegacyHttpGuardTest 现在断言 JavaRuntimeController、RuntimeGatewayController、RuntimeProposalController 三类 Bean 在默认配置下均不存在；现有 Java Runtime 直接控制器测试不改变协议字段。
- V1RunCommand、V1RunEvent、V1ToolProposal、V1ToolResult、V1TaskEvent、V1IntentTask、V1CancelCommand、V1SkipCommand 的公共 Javadoc 改为 Java 控制面、Java Runtime 和 Java Tool Gateway 之间的现行方向；V1 JSON 字段、Schema 版本和序列化兼容性保持不变。Milvus 适配器注释改为兼容既有 collection 语义，不再把 Python 作为当前实现依赖。
- 配置指南补充 FOODMATE_RUNTIME_LEGACY_HTTP_ENABLED，并将正式 transport 默认值修正为 rocketmq；历史 HTTP 兼容说明保留为显式测试/回滚边界。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-api,foodmate-shared,foodmate-infra -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-api -am "-Dtest=JavaRuntimeControllerTest,RuntimeGatewayControllerTest,RuntimeLegacyHttpGuardTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

定向测试已通过：JavaRuntime 2、RuntimeGateway 2、默认关闭守卫 1，共 5 项；完整 Maven、Spotless、Alibaba Checkstyle、ArchUnit 和 Compose 门禁在提交前执行并记录到 D230。真实 provider、付费 SQL Agent、在线 OWASP、生产治理、长稳容量和跨节点验收继续按授权跳过。

## 62. Java Runtime 默认传输配置统一收口（2026-11-14）

本轮修正 Java 代码中的配置缺省值，使代码默认行为与正式配置、Compose 运行链路保持一致：

- `FoodMateReadinessHealthIndicator` 的运行时传输缺省值改为 `rocketmq`。
- `RuntimeDispatchPublisher` 的两个构造函数、`RuntimeDlqReplayPublisher`、`KnowledgeOutboxPublisher` 的两个构造函数，以及 `DataRetentionTaskPublisher` 的两个构造函数，共 7 个 application 注入点改为 `rocketmq`；连同 Bootstrap 注入点共 8 个位置完成统一。
- 正式 `application.yml` 和 Compose 的 RocketMQ 配置不变；显式 `application-local-stub.yml`、HTTP 兼容测试和 `disabled` 取消测试继续保留各自传输值。该修正只处理缺少属性时的默认语义，不改变显式传输选择和消息协议。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-application,foodmate-bootstrap -am test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

验证结果：受影响模块测试和全量 Maven 门禁均通过；Shared `15`、Application `367`、Infrastructure `151`（跳过 `26` 个环境依赖测试）、API `101`、Bootstrap `77`（跳过 `43` 个环境依赖测试），Spotless、Alibaba Checkstyle `0 violations`、ArchUnit 和 Compose 配置校验通过。代码中不再存在 `foodmate.runtime.transport:http` 形式的 Java 缺省值。

本轮未执行真实 Chat/Embedding、付费 SQL Agent、在线 OWASP 漏洞库、生产 JWT/账单/人工校准、长稳容量或跨节点验收；未修改数据库、Docker 数据卷或业务数据，按当前授权继续保留这些外部门禁边界。

## 63. Java Runtime HTTP 缺省装配收口（2026-11-14）

本轮修复 HTTP Runtime 客户端条件装配的缺省行为，消除配置缺失时对历史 HTTP 通道的隐式回退：

- `RuntimeClientConfiguration.v1RuntimeClient` 的 `@ConditionalOnProperty` 明确设置 `matchIfMissing=false`；只有显式配置 `foodmate.runtime.transport=http` 时才创建 `V1HttpRuntimeClient`。
- 未配置 `foodmate.runtime.transport` 时不再装配 HTTP Runtime 客户端，由正式 RocketMQ 配置承担 Java Runtime 业务派发；显式 `http` 仍可用于兼容契约测试和人工回滚窗口。
- 新增 `RuntimeTransportConfigurationTest`，通过反射锁定条件名称、值及缺省不匹配规则，防止后续配置回退。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am "-Dtest=RuntimeTransportConfigurationTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

验证结果：`RuntimeTransportConfigurationTest` 为 `1/1` 通过；全量 Maven 门禁通过，Shared `15`、Application `367`、Infrastructure `151`（跳过 `26` 个环境依赖测试）、API `101`、Bootstrap `78`（跳过 `43` 个环境依赖测试），Spotless、Alibaba Checkstyle `0 violations`、ArchUnit 和 Compose 配置校验通过。

本轮未执行真实 Chat/Embedding、付费 SQL Agent、在线 OWASP 漏洞库、生产 JWT/账单/人工校准、长稳容量或跨节点验收；按用户授权跳过，未修改数据库、Docker 数据卷或业务数据。

## 64. Java Runtime 传输配置 fail-closed 收口（2026-11-14，提交 `03be92c7`）

本轮把 Runtime 传输配置从“依赖默认值和条件分支”收敛为启动期可验证的显式契约，避免未知值静默进入 HTTP 兼容路径：

- `M03ConfigurationValidator` 只接受小写 `rocketmq`、`http`、`disabled`；属性缺失按正式默认 `rocketmq` 处理，未知值、空值和大小写不一致的值均拒绝启动。
- 生产 profile 进一步拒绝 `disabled`；`http` 仍只作为显式兼容测试或人工回滚窗口使用，正式 Java-only 链路保持 RocketMQ。
- `RuntimeRocketMqConfiguration` 的条件装配设置 `matchIfMissing=true`，与正式默认传输保持一致；HTTP 客户端仍保持 `matchIfMissing=false`，两条业务通道不会因缺省配置同时装配。
- `M03ConfigurationValidatorTest` 覆盖缺省、未知、大小写不一致和生产禁用边界；`RuntimeTransportConfigurationTest` 锁定 HTTP/RocketMQ 两条条件装配规则。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am "-Dtest=M03ConfigurationValidatorTest,RuntimeTransportConfigurationTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

验证结果：定向测试 `10/10` 通过；全量 Maven 门禁通过，Shared `15`、Application `367`、Infrastructure `151`（跳过 `26` 个环境依赖测试）、API `101`、Bootstrap `83`（跳过 `43` 个环境依赖测试），Spotless、Alibaba Checkstyle `0 violations`、ArchUnit 和 Compose 配置校验通过。

本轮未执行真实 Chat/Embedding、付费 SQL Agent、在线 OWASP 漏洞库、生产 JWT/账单/人工校准、长稳容量或跨节点验收；按用户授权跳过，未修改数据库、Docker 数据卷或业务数据。

## 65. Java Runtime Outbox 默认传输迁移收口（2026-11-14，提交 `2b320ab4`）

本轮修正历史 V6 迁移留下的 Outbox 列默认值，使数据库新记录与 Java-only 正式 RocketMQ 通道保持一致：

- 新增 `script/sql/FoodMate/migration/V43__m1_4_rocketmq_transport_default.sql`，将 `runtime_dispatch_outbox.transport` 的列默认值改为 `rocketmq`；迁移只影响后续省略该列的新记录，不回写已有 HTTP/RocketMQ 传输事实。
- 新增 `validation/V43__m1_4_rocketmq_transport_default_validation.sql`，只读检查列默认表达式和既有传输值；新增 `rollback/R43__m1_4_rocketmq_transport_default_precheck.sql`，只读统计仍处于发送状态且使用 RocketMQ 默认值的记录，回滚不自动执行。
- `FlywayV43MigrationScriptTest` 锁定迁移不包含删除/清空操作，且 validation、rollback 均为只读配套；SQL 目录 README、迁移矩阵和变更说明同步更新到 V43。
- 本轮不执行 V43 数据库迁移，不修改 PostgreSQL、Docker 数据卷或业务数据；目标环境仍需按备份、人工执行、validation 和台账流程落地。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-infra -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-infra -am "-Dtest=FlywayV43MigrationScriptTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

验证结果：`FlywayV43MigrationScriptTest` 为 `2/2` 通过；全量 Maven 门禁通过，Shared `15`、Application `367`、Infrastructure `153`（跳过 `26` 个环境依赖测试）、API `101`、Bootstrap `83`（跳过 `43` 个环境依赖测试），Spotless、Alibaba Checkstyle `0 violations`、ArchUnit 和 Compose 配置校验通过。

本轮未执行真实 Chat/Embedding、付费 SQL Agent、在线 OWASP 漏洞库、生产 JWT/账单/人工校准、长稳容量或跨节点验收；按用户授权跳过，未执行 V43 迁移或修改业务数据。

## 66. 当前文档入口 Java-only 收口（2026-11-14）

本轮只收口仍可能把迁移前 Python Runtime 误读为当前实现的文档入口，不修改 Java 业务代码、数据库或 Docker 配置：

- 多意图编排计划改为“迁移前基线与当前 Java Runtime 映射”，明确固定 Java 状态机是当前编排实现，历史 Python 命令只作对账。
- 测试策略明确第 5 节 Python 测试、双运行时和 LangGraph 内容属于迁移审计；当前健康检查、故障矩阵和发布候选均以 Java Runtime 为对象。
- 前后端接口闭环计划在入口声明 Java-only 当前后端运行时，历史 Python/Proxy 联调记录不再作为启动、接口联调或发布入口。

本轮验证命令：

```powershell
git diff --check
rg -n "当前.*Java|Java-only|LangGraph|Python Runtime" docxs/架构/多意图识别与串行编排实施计划.md docxs/测试/测试策略.md docxs/项目/前端与后端接口闭环执行计划.md
git status --short
```

验证结果：文档差异无空白错误，三个入口均包含当前 Java-only 边界；本轮全量 `mvnw.cmd -B -ntp verify -Palibaba-code-style` 成功，Shared `15`、Application `367`、Infrastructure `153`（跳过 `26` 个环境依赖测试）、API `101`、Bootstrap `83`（跳过 `43` 个环境依赖测试），Spotless、Alibaba Checkstyle `0 violations`、ArchUnit 和 Compose 配置检查通过。真实 Chat/Embedding、付费 SQL Agent、在线 OWASP、生产 JWT/账单/人工校准、长稳容量和跨节点验收按用户授权继续跳过。

## 67. 历史长文档边界收口（2026-11-14）

本轮继续只处理文档入口，不修改 Java 业务代码、数据库、Docker Compose 或运行时配置：

- README 的旧 D172 Python 测试结果改为迁移前双运行时历史快照，并指向当前 Java-only 门禁。
- 部署与回滚附录中的 Python health、Redis Inbox/Outbox 和 LangGraph 描述改为历史矩阵说明；当前操作仍以 Java readiness、Compose 和 Java-only 故障矩阵为准。
- 项目路线图在 B 编号和 Phase 4 至 Phase 13 前增加统一历史边界；B3-6、Phase 6 明确为迁移前拆分，不得据此新增 Python 工程、依赖、Compose 服务或启动命令。
- 完整功能 TODO 与非生产业务计划补充当前 Java 五模块口径，旧 Python 验证命令只作为历史记录读取，不再作为当前门禁入口。
- 现场核对 `agent-runtime/`、`agent-stub/` 仅含空目录，未发现源码、脚本或 Git 跟踪文件；遵循文件保护要求，不删除目录。

本轮验证命令：

```powershell
git diff --check
rg -n "当前 Java-only|迁移前历史|当前运行时口径|不再作为当前" README.md docxs/运维/部署与回滚.md docxs/项目/路线图.md docxs/项目/完整功能实施TODO.md docxs/项目/非生产业务能力完善执行计划.md
git status --short --ignored
```

验证结果：文档空白检查通过；五个当前入口均包含 Java-only/历史边界；旧 Runtime 目录仅为空目录且未被 Git 跟踪。未重复执行 Maven、Docker 或真实外部门禁，因为本轮没有 Java、Compose、数据库或脚本行为变化；真实 Chat/Embedding、付费 SQL Agent、在线 OWASP、生产 JWT/账单/人工校准、长稳容量和跨节点验收继续按当前授权跳过。

## 68. 实施/参考文档入口 Java-only 收口（2026-11-14）

本轮继续只处理文档入口，不修改 Java 业务代码、数据库、Docker Compose 或运行时配置：

- 实现附录将 Router、Planner、RAG、ModelService、Composer 和评测的当前归属改为 Java 固定状态机与受治理模型节点，旧 Python 章节明确为迁移前历史。
- 面试资料的三句话、30 秒/2 分钟/5 分钟话术、请求链路、组件表和 RAG 越权说明改为 Java 模块化单体；旧 Python/双运行时证据仍可追溯但不再作为当前架构描述。
- M1-3 方案、M2 剩余计划、前后端接口覆盖矩阵和接口与数据规范补充 Java-only 运行时、RocketMQ 正式通道和当前 `main` 分支边界。
- Agent 运行架构把旧 D182 Python 测试结果改为迁移前历史快照，并更新当前 Java 容器 deterministic/RocketMQ/readiness 证据表述。

本轮验证命令：

```powershell
git diff --check
rg -n "当前 Java-only|当前架构口径|当前后端运行时口径|统一当前架构前提|迁移前.*历史" docxs/参考/实现附录.md docxs/面试/FoodMate秋招面试资料.md docxs/项目/M1-3 AgentRun与真实SSE最小闭环实施方案.md docxs/项目/M2剩余功能执行计划.md docxs/项目/前后端接口覆盖矩阵.md docxs/架构/Agent运行架构.md docxs/契约/接口与数据规范.md
git status --short
```

验证结果：文档空白检查通过；七个入口均包含 Java-only 或迁移前历史边界，关键面试链路和组件表不再把 Python Runtime 作为当前职责。未重复执行 Maven、Docker 或真实外部门禁，因为本轮没有 Java、Compose、数据库或脚本行为变化；旧 Runtime 空目录仍不含文件且未被 Git 跟踪。

## 69. Java-only Schema 注释迁移收口（2026-11-14）

本轮继续处理 Java-only 迁移遗留的数据库元数据边界，不原地修改已经执行的历史迁移：

- 基线 `V1__init_core_schema.sql` 的 `runtime_runs` 表注释改为 Java Agent Runtime；已执行的 V6/V16 历史脚本保留原文，由更高版本迁移修正升级环境。
- 新增 `V44__m1_4_java_runtime_schema_comments.sql`，只更新 `runtime_runs` 与 `knowledge_index_outbox` 的表注释，不改变列、索引、约束或业务数据。
- 新增 V44 只读 validation 与 rollback precheck，分别检查缺失/非 Java/Python 残留注释和回滚前的历史注释数量；新增 `FlywayV44MigrationScriptTest` 锁定无删除、清空或结构变更。
- SQL 执行说明、迁移矩阵和当前版本号同步到 V44；目标数据库仍需人工备份、执行 V44、运行 validation 并追加台账，不能把脚本存在视为已执行。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-infra -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-infra -am "-Dtest=FlywayV44MigrationScriptTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
Get-Content -Raw -LiteralPath "script/sql/FoodMate/validation/V44__m1_4_java_runtime_schema_comments_validation.sql" | docker exec -i foodmate-postgres psql -U postgres -d FoodMate -v ON_ERROR_STOP=1
Get-Content -Raw -LiteralPath "script/sql/FoodMate/rollback/R44__m1_4_java_runtime_schema_comments_precheck.sql" | docker exec -i foodmate-postgres psql -U postgres -d FoodMate -v ON_ERROR_STOP=1
git diff --check
```

验证结果：`FlywayV44MigrationScriptTest` `2/2` 通过；两份 V44 只读 SQL 在当前 PostgreSQL 执行成功，均读取到 2 条历史 Python 注释（`invalid_java_runtime_comments=2`、`legacy_runtime_comment_rows=2`），证明升级库仍待人工执行 V44。本轮未执行 V44 数据库迁移、未修改 PostgreSQL/Docker 数据卷或业务数据，真实 provider、付费 SQL Agent、生产安全、长稳容量和跨节点门禁继续按授权跳过。

## 70. 前端与 SQL 运维入口 Java-only 收口（2026-11-14）

本轮修正两个仍可能误导当前操作的入口说明：

- `foodmate-ui/vite.config.ts` 将本地 API 代理说明改为 Java API `8080` 与双 JVM 门禁 `18080`，不再把端口描述为 RocketMQ Proxy 占用。
- `script/sql/FoodMate/README.md` 将公共知识索引维护职责明确为 Java Knowledge Worker、Java M3 保留任务和知识 purge Worker，Python SDK 只作为历史背景，不属于当前执行入口。

本轮验证命令：

```powershell
git diff --check
git status --short
```

验证结果：入口文本检查和空白检查通过；本轮只修改注释和运维说明，没有修改 Java、前端运行逻辑、数据库、Docker Compose 或业务数据，因此不重复执行 Maven、前端构建或外部门禁。

## 71. Java Runtime HTTP 兼容地址 fail-closed 收口（2026-11-14）

本轮补齐显式 HTTP 兼容传输的启动期地址契约，避免配置选择了 HTTP 但没有可用客户端 Bean 时静默保留请求：

- `M03ConfigurationValidator` 在 `foodmate.runtime.transport=http` 时要求 `foodmate.runtime.agent-base-url` 非空，并校验其为绝对 `http/https` URI，拒绝相对地址、非 HTTP(S) 协议和包含用户信息的地址；`rocketmq`、`disabled` 的现有规则保持不变。
- `application-local-stub.yml` 通过 `FOODMATE_RUNTIME_AGENT_BASE_URL` 提供本地兼容地址默认值，`local-stub` 启动不再依赖隐式缺省；Java 内存/Milvus 索引以 `@Primary` 保持当前 Java RAG 为端口权威实现，HTTP 知识搜索客户端不会覆盖 Java 索引；正式 Compose 仍使用 RocketMQ，不新增 HTTP 回退。
- M03 配置测试覆盖 HTTP 地址缺失、协议错误、合法地址和凭据地址；该校验只验证配置形状，不发起网络请求。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am "-Dtest=M03ConfigurationValidatorTest,FoodMateApplicationTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

真实 Chat/Embedding、付费 SQL Agent、在线 OWASP、生产 JWT/账单/人工校准、长稳容量和跨节点验收按当前授权继续跳过；本轮不修改数据库、Docker 数据卷或业务数据。

## 72. Java Runtime HTTP 兼容配置类显式装配（2026-11-14，提交 `fedd07f8`）

本轮继续收紧兼容客户端的装配边界，防止正式 RocketMQ 进程被遗留环境变量带入 HTTP 依赖：

- `RuntimeClientConfiguration` 从“存在 `agent-base-url` 即装配”改为仅当 `foodmate.runtime.transport=http` 时装配；正式 `rocketmq` 或缺省传输不会创建 HTTP Gateway、知识搜索或 Runtime Client Bean。
- `RuntimeTransportConfigurationTest` 增加类级条件契约，锁定 HTTP 配置类与 HTTP Runtime 客户端方法均要求显式 `transport=http`；M03 地址校验仍负责拒绝缺失或非法地址。
- 该改动不改变显式 HTTP 兼容测试的地址、JWT 或消息协议；Compose 正式入口继续使用 RocketMQ。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am "-Dtest=RuntimeTransportConfigurationTest,FoodMateApplicationTest,M03ConfigurationValidatorTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

真实 Chat/Embedding、付费 SQL Agent、在线 OWASP、生产 JWT/账单/人工校准、长稳容量和跨节点验收继续按当前授权跳过；本轮不修改数据库、Docker 数据卷或业务数据。

## 73. Java Runtime HTTP 兼容装配上下文门禁（2026-11-14，提交 `397dc891`）

本轮把第 72 阶段的注解级契约扩展为 Spring 上下文级契约，验证配置条件在实际 Bean 装配阶段仍保持 Java-only 边界：

- `RuntimeTransportConfigurationTest` 使用 `ApplicationContextRunner` 加载 `RuntimeClientConfiguration`，在 `foodmate.runtime.transport=rocketmq` 且遗留 `agent-base-url` 存在时断言 `RuntimeClientPort`、`RuntimeGatewayPort` 和 `KnowledgeSearchPort` 均未注册。
- 同一测试以显式 `foodmate.runtime.transport=http` 验证三个兼容客户端 Bean 均能单例装配，保留兼容契约测试和人工回滚窗口能力。
- 原有反射契约继续锁定类级与方法级 `@ConditionalOnProperty`，防止后续删除或放宽条件。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am "-Dtest=RuntimeTransportConfigurationTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

定向测试 `RuntimeTransportConfigurationTest` 为 `5/5`；完整门禁 Shared `15`、Application `367`、Infrastructure `155`（跳过 `26` 个环境依赖测试）、API `101`、Bootstrap `88`（跳过 `43` 个环境依赖测试）通过，Spotless、Alibaba Checkstyle、ArchUnit 通过。真实 Chat/Embedding、付费 SQL Agent、在线 OWASP、生产 JWT/账单/人工校准、长稳容量和跨节点验收继续按当前授权跳过；本轮不修改数据库、Docker 数据卷或业务数据。

## 74. Java Runtime 缺省传输遗留地址隔离门禁（2026-11-14）

本轮补齐缺省传输的上下文级回归契约，避免仅配置遗留 `agent-base-url` 时误装配 HTTP 兼容客户端：

- `RuntimeTransportConfigurationTest` 使用 `ApplicationContextRunner` 在未配置 `foodmate.runtime.transport`、但存在遗留 `foodmate.runtime.agent-base-url` 的场景下，断言 `RuntimeClientPort`、`RuntimeGatewayPort` 和 `KnowledgeSearchPort` 均未注册。
- 该场景与显式 `rocketmq` 遗留地址场景并列覆盖，明确缺省值和正式 RocketMQ 传输都不会被历史 HTTP 地址改变；显式 `http` 的三个兼容客户端装配契约保持不变。
- 本轮只增加测试门禁，不修改运行时装配、配置默认值、数据库、Docker Compose 或业务数据。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am "-Dtest=RuntimeTransportConfigurationTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

验证结果：`RuntimeTransportConfigurationTest` 为 `6/6`；完整门禁 Shared `15`、Application `367`、Infrastructure `155`（跳过 `26` 个环境依赖测试）、API `101`、Bootstrap `89`（跳过 `43` 个环境依赖测试）通过，失败和错误均为 `0`，Spotless、Alibaba Checkstyle、ArchUnit 和 Compose 配置校验通过。真实 Chat/Embedding、付费 SQL Agent、在线 OWASP、生产 JWT/账单/人工校准、长稳容量和跨节点验收按当前授权跳过。

## 75. Java 模型 Provider 地址 fail-closed 收口（2026-11-14）

本轮继续收紧 Java-only 模型适配器的外部地址边界，避免错误协议、用户信息或查询参数进入 OpenAI-compatible 请求：

- `OpenAiCompatibleModelClient` 的 Chat 与 Embedding 基础地址现在必须是绝对 `http/https` URI，且必须包含主机。
- 地址不得包含用户信息、query 或 fragment，防止凭据被编码进 URL 或把未审计参数带入供应商请求；校验在 Bean/客户端构造阶段完成，失败不会等到网络请求阶段。
- Chat 与 Embedding 使用不同基础地址时分别校验，保留现有独立凭据、重试、超时、熔断和响应契约。
- 新增契约测试覆盖非 HTTP 协议、用户信息、query 和 fragment；本轮不发起真实 provider 请求，不修改数据库、Docker 数据卷或业务数据。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-infra -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-infra -am "-Dtest=OpenAiCompatibleModelClientTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
git diff --check
```

验证结果：`OpenAiCompatibleModelClientTest` 为 `8/8`，Spotless 和受影响模块编译通过；真实 Chat/Embedding、付费 SQL Agent、在线 OWASP 漏洞库、生产 JWT/账单/人工校准、长稳容量和跨节点验收按当前授权跳过。
全量 `verify -Palibaba-code-style` 复验通过；本轮没有发起真实 Chat/Embedding、付费 SQL Agent 或其他外部付费请求。
全量结果：Shared `15`、Application `367`、Infrastructure `156`（跳过 `26` 个环境依赖测试）、API `101`、Bootstrap `89`（跳过 `43` 个环境依赖测试），失败和错误均为 `0`；Compose 配置校验通过。

## 76. Java 模型 HTTP 启动配置 fail-closed 收口（2026-11-14）

本轮把模型 HTTP 适配器的运行时约束前移到 Bootstrap 启动校验，避免应用已经启动后才因地址、凭据或数值参数错误失败：

- `M03ConfigurationValidator` 仅在 `foodmate.model.http.enabled=true` 时校验模型配置；Chat 基础地址必须为绝对 `http/https` URI，必须包含主机且不得包含用户信息、query 或 fragment；Embedding 地址在显式提供时使用同一规则。
- 生产 profile 拒绝 `localhost`、`127.0.0.1`、`0.0.0.0` 和 `::1` 模型地址，并要求 provider code、Chat API key 和 Embedding API key 均非空；开发和测试 profile 保留无密钥本地 stub 能力。
- 请求超时、重试次数、重试退避、熔断失败阈值和熔断打开时长在启动期校验下限，非法数字或越过下限立即拒绝启动；校验不发起网络请求，也不会记录密钥。
- `M03ConfigurationValidatorTest` 新增生产非法地址、缺失 Chat/Embedding 凭据、完整生产配置和五类数值边界测试；不修改数据库、Docker 数据卷或业务数据。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am "-Dtest=M03ConfigurationValidatorTest,M03ProductionStartupMatrixTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

真实 Chat/Embedding、付费 SQL Agent、在线 OWASP 漏洞库、生产 JWT/账单/人工校准、长稳容量和跨节点验收按当前授权继续跳过。

## 77. 生产 Java-only 开关启动边界收口（2026-11-14）

本轮补齐生产 profile 对 Java-only 运行时开关的启动期保护，避免通过环境变量误关闭正式 Java 链路或重新暴露旧 HTTP 入口：

- `M03ConfigurationValidator` 在生产 profile 要求 `foodmate.runtime.java.enabled=true` 和 `foodmate.knowledge.java.enabled=true`；缺省值按正式配置中的 `true` 处理，显式 `false` 或非布尔值直接拒绝启动。
- 生产 profile 要求 `foodmate.runtime.legacy-http.enabled=false`；缺省值按正式配置中的 `false` 处理，显式开启或非布尔值直接拒绝启动。兼容 HTTP 仍由非生产契约测试和人工回滚窗口显式控制。
- 新增 `M03ConfigurationValidatorTest` 和 `M03ProductionStartupMatrixTest`，覆盖 Java Runtime、Knowledge Worker 和 legacy HTTP 三个生产开关的失败路径，同时保留缺省正式配置的通过路径。
- 本轮只增加启动配置校验和测试，不修改消息协议、数据库、Docker 数据卷或业务数据；真实 provider、付费 SQL Agent 和生产环境门禁继续按授权跳过。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am "-Dtest=M03ConfigurationValidatorTest,M03ProductionStartupMatrixTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

真实 Chat/Embedding、付费 SQL Agent、在线 OWASP 漏洞库、生产 JWT/账单/人工校准、长稳容量和跨节点验收按当前授权继续跳过。

## 78. Java-only 部署入口回归门禁（2026-11-14，提交 `83570ac9`）

本轮补齐部署层的 Java-only 回归保护，防止后续维护在 Compose 或镜像入口重新引入已经下线的 Python Runtime：

- 新增 `JavaOnlyDeploymentBoundaryTest`，读取当前 `docker/compose.yml` 和 `docker/java.Dockerfile`，锁定正式应用服务为 `foodmate`、构建入口为 Java Dockerfile、运行入口为 Bootstrap JAR，并拒绝旧 Runtime、LangGraph、RocketMQ Proxy 和 Python 容器端口标识；同时扫描 `script/local`、`script/ops` 的实际 PowerShell 入口，阻止旧 Runtime 调用回流。
- 测试只检查部署源文件，不启动容器、不修改数据库或 Docker 数据卷；Compose 的 CRLF/LF 行尾在断言前统一归一化，避免平台行尾造成误报。
- Maven 模块边界、生产配置启动校验与本轮部署入口契约共同形成 Java-only 回归门禁；真实 provider、付费 SQL Agent、在线 OWASP、生产 Secret、长稳容量和跨节点验收继续按授权保留为外部证据。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am "-Dtest=JavaOnlyDeploymentBoundaryTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

定向部署契约测试 `3/3` 通过；真实 Chat/Embedding、付费 SQL Agent、在线 OWASP 漏洞库、生产 JWT/账单/人工校准、长稳容量和跨节点验收按当前授权继续跳过。

## 79. Java 镜像构建规范门禁（2026-11-14）

本轮把 Java 镜像构建从仅打包提升为带 Alibaba Checkstyle 与 Spotless 校验的 `verify` 阶段：

- `docker/java.Dockerfile` 使用 `mvn -B -pl foodmate-bootstrap -am -DskipTests -Palibaba-code-style verify` 构建 Bootstrap JAR；跳过业务测试只用于控制镜像构建耗时，编译、打包、格式和代码规范检查仍必须通过。
- Windows 工作区启用 `core.autocrlf=true` 时，镜像构建先在 Linux 构建阶段将 Java 源文件统一为 LF；该处理只作用于镜像构建上下文，不改写宿主机工作区。
- `JavaOnlyDeploymentBoundaryTest` 锁定镜像构建命令，防止后续改回只执行 `package` 或重新引入旧 Runtime 构建入口。
- 本轮不改变运行时配置、消息协议、数据库或 Docker 数据卷；真实 provider、付费 SQL Agent、在线 OWASP、生产 Secret、长稳容量和跨节点验收继续按授权保留为外部证据。

本轮验证命令：

```powershell
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am spotless:apply
.\mvnw.cmd -B -ntp -pl foodmate-bootstrap -am "-Dtest=JavaOnlyDeploymentBoundaryTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
docker build --file docker/java.Dockerfile --tag foodmate:java-only-gate .
.\mvnw.cmd -B -ntp verify -Palibaba-code-style
docker compose --env-file .env -f docker/compose.yml config --quiet
git diff --check
```

真实 Chat/Embedding、付费 SQL Agent、在线 OWASP 漏洞库、生产 JWT/账单/人工校准、长稳容量和跨节点验收按当前授权继续跳过。
