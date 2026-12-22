# FoodMate Agent 流程优化方案

**目标**　在一次早餐记录中，让观看者看懂 Agent 选了什么工具、为什么暂停、用户确认后发生了什么。聊天入口沿用 Java 状态机、工具网关和 SSE。当前规则支持单种食物、克数和当天热量查询。多种食物、杯数和个数需要分开输入并换算成克。

## 1. 用一段对话展示决策

以下是建议的演示脚本，文案和食物数据仅作示例。

| 用户操作 | 聊天页应展示的内容 | Agent 的处理 |
| --- | --- | --- |
| 「帮我记一下，早餐吃了燕麦」 | 「吃了多少克？」 | 识别为记录饮食。缺少份量，先追问，保留早餐和燕麦。 |
| 「100 克」 | **待确认**　今天 · 早餐 · 燕麦 100 克　「确认保存」「取消」 | 补全同一条记录，生成一次写入提案，等待用户决定。 |
| 点击「确认保存」 | 「处理中…」→「已记录饮食日志。」 | 对原提案依次调用确认和执行接口，等待服务端返回写入结果。 |
| 「今天一共摄入多少热量？」 | 展示当天可统计的热量，注明尚未匹配的食物 | 另起一次只读查询，按当前用户和日期汇总。没有数据时说明原因。 |

演示时可在确认处停一下。此时用户仍能取消，饮食记录尚未改变。若选择取消，收起确认按钮并显示「已取消保存」。如果工具执行失败，保留失败提示，不能把生成的回复当作写入凭据。

## 2. 实现要点

### 先让聊天内容决定任务

[MealChatRequest](../../foodmate-application/src/main/java/com/foodmate/application/runtime/service/impl/MealChatRequest.java) 解析请求。[RouterNode](../../foodmate-application/src/main/java/com/foodmate/application/runtime/engine/RouterNode.java) 根据具体请求和授权选择工具。单独的「100 克」只会补到当前会话中等待用户回复的单餐草稿里。没有对应草稿时先询问餐次和食物。

[AgentRunCommandServiceImpl](../../foodmate-application/src/main/java/com/foodmate/application/runtime/service/impl/AgentRunCommandServiceImpl.java) 在接收消息时确定北京时间当天的起止时间。只读查询经过工具网关校验，按用户范围汇总热量，同时统计有多少项食物缺少热量数据。

### 让页面进度跟随真实事件

[RuntimeStateMachine](../../foodmate-application/src/main/java/com/foodmate/application/runtime/engine/RuntimeStateMachine.java) 发布任务事件。[前端事件处理](../../foodmate-ui/src/lib/agentEvent.ts) 将两种计划事件归为同一阶段。

| 事件或业务事实 | 页面反馈 |
| --- | --- |
| `run.tasks_planned` 或 `run.planned` | 已识别任务，显示「记录早餐」或「查询今日摄入」 |
| `run.checkpoint_saved` | 工具等待期间保持当前状态，不弹出恢复提示 |
| `run.clarification_requested` | 缺字段时展示问题，有待确认提案时展示内容和操作按钮 |
| `run.tool_started` / `run.tool_finished` | 显示工具用途和返回状态。仍待确认的提案继续保留确认卡片 |
| `run.completed` / `run.failed` / `run.cancelled` | 收起进度，保留本次结果、失败原因或取消状态 |

### 让确认内容和执行结果对得上

[工具网关](../../foodmate-application/src/main/java/com/foodmate/application/runtime/service/impl/ToolGatewayServiceImpl.java) 生成待审批提案，聊天页显示网关筛选后的餐次、时间和食物。用户修改份量时，新任务替代原任务，旧提案失效。

[审批服务](../../foodmate-application/src/main/java/com/foodmate/application/food/service/impl/ApprovalServiceImpl.java) 校验用户和提案参数摘要。单餐确认卡片走确认、执行两个接口，跳过批量任务恢复。取消时只走拒绝接口。最终状态由服务端事件更新。

## 3. 做到哪里就可以停

主线是「追问 → 确认 → 保存 → 只读查询」。知识库引用、长期偏好和备餐规划留作可选演示。管理后台、部署拓扑、压测数字和迁移历史从主讲流程中省去。

完成标准是能从聊天记录直接看出用户确认的内容、工具执行结果和查询依据。真实环境验收时，按上面的对话操作，核对饮食列表只新增一条记录，查询汇总与当天记录一致。
