# FoodMate

FoodMate 是一个用 Java 21 实现的个人饮食 Agent 项目。它把一次对话拆成可观察的任务，按需调用工具，并在修改饮食记录前请用户确认。

**[Agent 流程优化方案](./docxs/完善/Agent流程优化方案.md)** · [文档索引](./docxs/文档索引.md)

## 一次对话怎么走

以「帮我记录早餐吃了 100 克燕麦」为例，最值得展示的是 Agent 何时停下来、用户确认了什么，以及系统如何知道写入成功。

1. **识别任务**。Java 创建一次运行（Run），根据请求和授权上下文选择工具，生成任务计划。
2. **准备操作**。记录饮食走 `food_log_writer`，查询摄入量走只读的 `database_query`。工具网关负责校验权限和参数。
3. **等待确认**。写入前展示待保存内容。用户拒绝就停止该次写入，确认后再执行。
4. **返回结果**。运行时接收工具结果、评估并生成回复。聊天页通过 SSE 展示进度和最终状态。

试着发送「帮我记一下，早餐吃了燕麦」，再回复「100 克」。确认前可以发「改成 80 克」更正份量。保存后另发「今天一共摄入多少热量？」查看汇总。当前聊天规则支持一次记录一种食物，份量使用克或 g，当天按北京时间计算。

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
