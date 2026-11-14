# FoodMate 数据库变更说明

## 2026-11-14 V43 Java-only Runtime Outbox RocketMQ 缺省值

- 新增 `migration/V43__m1_4_rocketmq_transport_default.sql`，将 `runtime_dispatch_outbox.transport` 的列默认值从历史 HTTP 兼容值收口为 `rocketmq`。
- 迁移只改变新记录的默认表达，不回写已有 Outbox 传输事实；配套 `validation/V43__m1_4_rocketmq_transport_default_validation.sql` 和 `rollback/R43__m1_4_rocketmq_transport_default_precheck.sql` 均为只读检查。
- 该迁移不由 Java 启动自动执行，目标环境必须按备份、人工执行、validation 和执行台账流程落地。

## 2026-08-23 V26 结构化 Agent 反馈配套登记

- V26 `agent_feedback` 迁移、validation 和只读 rollback precheck 已纳入 SQL 目录；该迁移不由 Java 启动自动执行。
- 反馈表只保存关联 ID、稳定原因代码、幂等键、参数摘要和高风险标记，不保存回答正文、Prompt、原始请求、令牌或敏感内容。
- 本轮只登记文件配套关系，未执行 V26 迁移、validation、rollback、truncate、备份恢复或数据清理；实际状态以 `EXECUTION_RECORD.md` 为准。

## 2026-08-23 SQL 配套状态矩阵复核

- 更新 SQL 根 README 和 `migration/README.md`，明确 V2-V26 的 validation/rollback 配套现状。
- V3-V4、V7-V12 保持只读复核边界；不为历史版本生成宽泛 `DROP`、`DELETE` 或 `TRUNCATE` 回滚脚本。
- 本轮只更新文档和执行台账，未执行迁移、校验、回滚或数据清理。

## 2026-08-15 M1-5 USDA foodPortions 单位换算 seed

- 人工执行 `seed/V2__nutrition_usda_portion_seed.sql`，补充 5 条有 USDA FoodData Central `foodPortions` 证据的食材级单位换算规则：米饭、鸡胸肉、熟鸡蛋、三文鱼和苹果。
- `validation/V2__nutrition_usda_portion_seed_validation.sql` 通过：5 条规则均为 `approved`，目标单位均为 `g`，保留 FDC ID/portion 序号；三文鱼 `3 oz=85 g` 按 `28.3333 g/oz` 归一化。
- `food_log_writer` HTTP 与 RocketMQ 跨进程回归扩展为各 11/11，新增换算 `matched`、无规则 `pending`、营养快照、`conversion_id` 和标准份量数据库断言。

## 2026-08-15 M1-5 写确认状态与 Tool Gateway 扩展

- Java 写确认服务已支持 `rejected`、`failed`、`superseded` 状态；同一用户、资源和操作的新 Proposal 会取代旧的 `pending`/`confirmed` 确认。
- `food_log_writer` 已支持 `create`、`update`、`delete`、`restore`，统一复用 `FoodLogService` 的归属、revision、营养匹配、幂等和审计逻辑。
- Tool Gateway 已校验 `proposal_type`/`tool_name`，并映射确认未完成、过期、拒绝、失败和 superseded 结果。
- 本轮没有新增数据库迁移；V13 的审批状态约束已包含上述状态。HTTP 与 RocketMQ 各 11 个真实跨进程回归用例均通过，覆盖拒绝无写入、失败事务回滚与失败审计、superseded、update/delete/restore、revision 冲突、成功 Proposal 幂等重放和官方单位换算分支。

## 2026-08-14 M1-5 营养目录与写入回归（历史快照）

- 人工执行 `seed/V1__nutrition_usda_seed.sql`，导入 5 条已核验的 USDA FoodData Central `SR Legacy` 食材：米饭、鸡胸肉、鸡蛋、三文鱼和苹果；重复执行返回 `INSERT 0 0`。
- `validation/V1__nutrition_usda_seed_validation.sql` 通过：5 条 seed 均为 `approved`，营养基准单位均为 `g`，未创建未经核实的家庭单位换算。
- 当时本地 `FoodMate` 数据量：`food_logs=8`、`food_log_items=11`、`nutrition_foods=5`、`nutrition_unit_conversions=0`、`approval_requests=6`、`runtime_tool_proposal_inbox=69`；其中已匹配明细 7 条、`pending` 明细 4 条。
- 新增并通过 `M15FoodLogWriterHttpE2ETest` 和 `M15FoodLogWriterProposalResultE2ETest`：真实 PostgreSQL 下分别验证 Service JWT HTTP 入口、RocketMQ Proposal/Result、确认绑定、营养匹配、资源 ID 回填和重放不重复创建。
- 详细命令、校验结果和范围见 [`EXECUTION_RECORD.md`](./EXECUTION_RECORD.md)。

## 2026-08-13 M1-5 第一切片复核

- V13/V14 未在本轮重复执行；当前本地 `FoodMate` 数据库已存在对应结构。
- 只读校验确认 `food_logs`、`food_log_items`、`nutrition_foods`、`nutrition_unit_conversions`、`approval_requests` 及 V14 幂等字段/索引存在，`food_logs` 旧 JSON 字段已移除。
- 截至本条历史记录，当时数据量为 `food_logs=1`、`food_log_items=1`、`nutrition_foods=0`、`nutrition_unit_conversions=0`、`approval_requests=1`；营养目录 seed 尚未导入。当前状态见上方 2026-08-14 记录。
- 审批审计已验证 `approval.propose`、`approval.confirm`、`approval.execute` 各 1 条成功记录。
- 详细复核记录见 [`EXECUTION_RECORD.md`](./EXECUTION_RECORD.md)。

## V2__m1_account_and_privacy.sql（待人工执行）

- 变更角色约束，加入 `superadmin`。
- 增加密码重置令牌、个人数据导出任务和账号注销清理任务表；只保存哈希、对象键和任务元数据，不保存明文凭据或文件二进制。
- 调整头像对象元数据，使私有 MinIO 签名 URL 不需要持久化。
- 增加认证会话按用户和有效状态查询索引。
- 执行前必须完成 `BACKUP_AND_ROLLBACK.md` 中的备份和恢复演练；执行后运行 `validation/V2__m1_account_and_privacy_validation.sql` 并填写 `EXECUTION_RECORD.md`。
- Flyway 保持关闭；本脚本不得由应用启动自动执行。

## V1 基线

- 脚本：`baseline/V1__init_core_schema.sql`
- 回滚：`rollback/R1__drop_core_schema.sql`
- 范围：29 张核心业务、认证和运行时表，以及索引、约束和中文注释。
- 执行方式：人工执行；Java profile 不自动运行 Flyway。
- 验收：执行 `validation.sql`，并保留输出记录。

## 增量变更规则

变更编号、影响表、锁与停机要求、备份位置、执行窗口、校验结果和回滚结论必须在 `EXECUTION_RECORD.md` 中登记。已执行版本禁止修改原文件。

## V13__m1_5_food_log_nutrition_approval.sql（本地结构已执行，当前仅复核）

- 调整 `food_logs` 为餐次主表：新增 `agent_run_id`、`idempotency_key`、`revision`，删除旧 `items_json`/`nutrition_json`。
- 新增 `food_log_items`、`nutrition_foods`、`nutrition_unit_conversions`、`approval_requests`，并建立外键、精度约束、状态约束、软删除字段和幂等索引。
- 不写入任何营养目录种子数值；目录数据必须另行核实官方来源、版本和许可证后再由人工 SQL 导入。
- 执行前置条件：`food_logs` 必须为空；否则脚本主动失败，不允许静默丢弃历史 JSON。
- 校验：`validation/V13__m1_5_food_log_nutrition_approval_validation.sql`。
- 回滚：`rollback/R13__m1_5_food_log_nutrition_approval.sql`；仅限 V13 新表均为空的开发数据库。

## V14__m1_5_operation_idempotency.sql（本地结构已执行，当前仅复核）

- 为 `operation_audits` 增加 `idempotency_key`、`parameters_digest`。
- 增加操作者 + 幂等键唯一索引，统一覆盖饮食记录创建、删除和恢复。
- 校验：`validation/V14__m1_5_operation_idempotency_validation.sql`。
- 回滚：`rollback/R14__m1_5_operation_idempotency.sql`。

## V15__m1_5_meal_plan_lifecycle.sql（本地已执行并校验）

- 为 `meal_plans` 增加 `idempotency_key`、`revision`、版本约束和生命周期索引。
- 支持计划修改、状态变更、软删除和恢复；修改后由应用软删除旧购物清单。
- 当前本地库保留既有餐食计划和购物清单，V15 校验确认字段/索引存在且 `revision` 均合法。
- 校验：`validation/V15__m1_5_meal_plan_lifecycle_validation.sql`。
- 回滚：`rollback/R15__m1_5_meal_plan_lifecycle.sql`；仅限已评审的开发数据库。
- 详细执行和 HTTP 回归记录见 [`EXECUTION_RECORD.md`](./EXECUTION_RECORD.md)。
