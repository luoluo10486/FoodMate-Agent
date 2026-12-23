# FoodMate

FoodMate 是一个用 Java 21 实现的个人饮食 Agent 项目。它把一次对话拆成可观察的任务，按需调用工具，并在修改饮食记录前请用户确认。

**[Agent 流程优化方案](./docxs/完善/Agent流程优化方案.md)** · [文档索引](./docxs/文档索引.md)

## 一次对话怎么走

以「帮我记录早餐吃了 100 克燕麦」为例，最值得展示的是 Agent 何时停下来、用户确认了什么，以及系统如何知道写入成功。

1. **识别任务**。Java 创建一次运行（Run），根据请求和授权上下文选择工具，生成任务计划。
2. **准备操作**。记录饮食走 `food_log_writer`，查询摄入量走只读的 `database_query`。工具网关负责校验权限和参数。
3. **等待确认**。写入前展示待保存内容。用户拒绝就停止该次写入，确认后再执行。
4. **返回结果**。运行时接收工具结果、评估并生成回复。聊天页通过 SSE 展示进度和最终状态。

试着发送「帮我记一下，早餐吃了燕麦」，再回复「100 克」。确认前可以发「改成 80 克」更正份量。保存后另发「今天一共摄入多少热量？」查看汇总。同一餐可以记录多种食物。系统会逐项追问缺失份量，有可靠换算规则时也支持杯、个等单位。当天按北京时间计算。

## 一次请求完成记录、查询和推荐

在聊天中发送「帮我记录早餐吃了燕麦 100 克、牛奶 200 克，再查询今天摄入，再推荐晚餐」。

1. Agent 展开记录、查询和推荐三个任务。缺少份量时先追问。
2. 核对确认卡上的食物、份量和营养预览，再点击「确认保存」。取消后，本次组合请求的后续任务也会停止。
3. 保存成功后，Agent 查询当天已记录的摄入，标明未计入热量的条目，并给出晚餐搭配。可用的公开知识库来源会随回复展示。请求末尾可加「，目标 1800 千卡」，有完整热量数据时会按你提供的目标计算剩余量。

聊天页通过 SSE 展示各任务的待确认、执行、完成和跳过状态。结果卡提供当天明细入口；查询失败时可单独重试查询，已保存的记录会保留。

验证晚餐引用时，先在知识库导入、索引并发布一份资料。按环境变量示例使用本地确定性 Embedding 即可验证引用链。内存索引随应用重启清空，重启后需要重新索引并发布。选用云端 Embedding 时需启用 HTTP 模型客户端，并为所用模型配置一致的索引和检索参数。

更多对话场景与后续规划见 [Agent 对话与工具协作方案](./docxs/完善/Agent对话与工具协作优化实施方案.md)。

## 本地启动

准备 Docker Compose 和 Node.js。在仓库根目录参考 [环境变量示例](./docker/.env.example) 配置 `.env`，补齐数据库、MinIO 等凭据。示例模型路由为 `deterministic:local`，适合观察流程。请勿提交密钥。

首次建库先启动 PostgreSQL，按 [数据库说明](./script/sql/FoodMate/README.md) 执行迁移。应用容器不会自动迁移。已有数据库先核对版本。

```powershell
docker compose --env-file .env -f docker/compose.yml up -d postgres
```

数据库就绪后启动后端和前端。Compose 中的 `foodmate` 已包含 Java API、Agent 运行时和知识库 Worker。

```powershell
docker compose --env-file .env -f docker/compose.yml up -d --build foodmate
docker compose --env-file .env -f docker/compose.yml ps
Set-Location foodmate-ui
npm.cmd ci
$env:VITE_AGENT_MODE = 'real'
npm.cmd run dev
```

打开 [聊天应用](http://127.0.0.1:5173)，登录后开始对话。前端默认代理到本机 8080 端口。若修改了后端端口，启动前同步设置 `VITE_API_PROXY_TARGET`。容器配置见 [Docker 说明](./docker/README.md)。
