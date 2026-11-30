# AgentFlow Hub V1.1 规划：Native Tool Calling 与轻量多轮对话

> 文档状态：**NORMATIVE-PLANNING（规划已冻结，尚未施工）**  
> 权威范围：新 V1.1（Agent 第一梯队能力·上）目标、Native Tool Calling 决策适配、轻量多轮 `conversation` 上下文、数据/API/前端投影、分片顺序与 Release Gate  
> 前置依赖：`V1.0`（受控 MCP 工具接入）之后立项，可独立于旧版后端基建归档推进；已应用 migration（含 V1.0 新增版本）保持不可变  
> 生效日期：2026-11-30

---

## 1. 目标与问题背景

在完成 V1.0 受控 MCP 工具接入后，Agent 已经同时具备 `BUILTIN` 与 `MCP` 两类受控工具。当前主链路仍有两个高频且直接影响 Agent 智能度与交互闭环的缺口：

1. **决策协议仅支持 Prompt 约束的严格 JSON（`STRICT_JSON`）**
   - 现有 `AgentEngine` 依赖 Prompt 规则 + 可选 `json_object` / `json_schema` 让模型输出 `CALL_TOOL / FINISH` JSON；
   - 在 V0.3-B 真实 12 例基线中，已有 10 例模型未调用固定工具。业内主流模型对原生 Function / Tool Calling 的微调覆盖度更高，且需要用同一套评测基线验证“严格 JSON vs 原生 Tool Calling”的真实差异。
2. **任务仅支持孤立单轮输入，无法承接澄清追问**
   - 例如 V0.3-B 的 `P02` 场景（用户提问未提供订单号，Agent 要求补充订单号）：由于缺少跨轮次上下文关联，用户补充订单号后无法在同一会话语境中继续诊断。

**V1.1 聚焦解决这两项 Agent 核心执行与对话短板**，同时坚守平台既有的 `AgentTask` 根对象、不可变执行快照、`ToolRuntime` 硬校验、预算守卫与 Trace/Episode 权威模型。

---

## 2. 已冻结的核心设计决策

| 决策项 | V1.1 冻结选择 | 理由与边界 |
| --- | --- | --- |
| **Native Tool Calling 位置** | `NativeToolCallDecisionAdapter`（位于 `AgentEngine` 决策适配层） | **绝不启用 Spring AI / 框架自动工具执行**；原生 `tool_calls` 必须先归一化为平台唯一内部模型 `AgentDecision(CALL_TOOL / FINISH)`，再走既有 `ToolRuntime`、预算、去重和 Trace |
| **决策协议共存模式** | 配置项 `decisionProtocolMode`：`STRICT_JSON`（默认兼容） / `NATIVE_TOOL_CALL` | 不破坏历史 Agent 和 V0.1–V1.0 契约；纳入 `AgentConfigVersion` 与 `AgentTaskExecutionSnapshot`，支持 V0.3 Evaluation CLI 同基线严格 A/B 对比 |
| **并行多工具返回约束** | V1.1 首期显式设置 `parallel_tool_calls = false`（或在单决策步仅接受单工具调用；收到多个 tool call 时按稳定协议拒绝或明确配置上限） | 避免破坏单 `LLM_DECISION` → 单 `TOOL_CALL` 的预算计数与重复检测契约；若后续需并行工具执行另立契约 |
| **多轮对话数据模型** | **Conversation → 多个独立 `AgentTask`**（每轮提问创建一个标准 `AgentTask`） | 不引入第二套执行状态机，不破坏 `AgentTask` 生命周期、幂等键、SSE 游标、Trace 与 Episode；多轮只是为新 Task 构造**有界、不可变的历史上下文快照** |
| **历史上下文截断策略** | 确定性有界滑动窗口（例如最近 `N` 轮已 `COMPLETED` 任务的用户输入 + 安全截断的最终答案，受独立 `maxConversationHistoryTokens` 预算约束） | 拒绝把无限历史或原始工具大日志塞进 Prompt；不依赖不透明的黑盒长期记忆模型 |
| **会话范围边界** | 单 Agent 绑定单 Conversation，严格 `owner-scoped` | 防止跨用户、跨 Agent 混串上下文；跨 owner 一律返回 `404 COMMON_NOT_FOUND` |

---

## 3. 核心架构设计

### 3.1 Native Tool Calling 适配链路

```text
AgentEngine (DECIDING)
  -> 根据 snapshot.executionSettings.decisionProtocolMode 选择决策通道：
     ├── STRICT_JSON      -> 既有 TaskPromptBuilder + AgentDecisionParser
     └── NATIVE_TOOL_CALL -> NativeToolCallDecisionAdapter
                             ├── 将 snapshot.tools（含 BUILTIN + MCP）投影为 OpenAI-compatible tools[] 定义
                             ├── 调用 LlmGateway.chatWithTools(request)（禁用框架自动执行，parallel_tool_calls=false）
                             ├── 若返回 tool_call -> 严格校验单调用、toolCode 属于 snapshot、arguments 为合法 JSON object -> 映射为 AgentDecision.callTool(...)
                             ├── 若返回无 tool_call 的正常文本/stop -> 映射为 AgentDecision.finish(answerPlan) -> 仍进入独立 LLM_FINAL_GENERATION（或由冻结契约明确是否保留独立最终生成）
                             └── 非法/多调用/未绑定工具 -> 映射为稳定错误 AGENT_INVALID_DECISION
  -> 后续 ToolRuntime / 预算 / 重复检测 / ExecutionRecorder / TaskEventAppender 100% 复用既有逻辑
```

**关键红线**：

- **保留独立 `LLM_FINAL_GENERATION`（推荐默认）**：`NATIVE_TOOL_CALL` 模式下模型停止调工具时，仍由 `AgentEngine` 统一进入独立 Final Generation 执行 citation 白名单验证与最终答案落盘，避免把原生决策文本直接当作绕过 citation 校验的最终答案；
- **完整审计**：`llm_call_log.request_snapshot` 记录实际下发的 `tools` 摘要（不含内部 `config`/URL/凭据）与 `decisionProtocolMode`；`response` 记录解析后的标准化 `tool_calls` 摘要（不记录隐藏思维链）；
- **能力白名单门禁**：复用现有 `AgentExecutionSettingsPolicy` 机制，只有部署白名单声明支持 `nativeToolCalling` 的模型 profile 才允许选择 `NATIVE_TOOL_CALL`，防止向不支持原生工具调用的模型静默发送不兼容字段。

### 3.2 轻量多轮对话（`conversation`）上下文链路

```text
用户创建会话（或首轮自动建会话）
  -> POST /api/v1/conversations/{conversationId}/tasks（或 POST /api/v1/agents/{agentId}/tasks 携带可选 conversationId）
  -> 同一事务内：
     1. 校验 conversation 归属当前 userId、匹配 agentId、状态 ACTIVE；
     2. 校验同会话无其他 QUEUED/RUNNING 任务（可选串行锁，防止并发乱序污染轮次顺序）；
     3. 选取该会话最近 K 轮 COMPLETED 任务（排除 FAILED/CANCELLED/TIMED_OUT 的未完成噪声，按 turn_index 升序）；
     4. 按确定性 token/字符预算截断并脱敏，冻结为 snapshot.conversationContext；
     5. 插入 agent_task（绑定 conversation_id + turn_index）与 TASK_CREATED 事件。
  -> AgentEngine 将 snapshot.conversationContext 放入 Prompt 的独立 conversationHistory 分区（明确标记为历史对话参考，不可覆盖 Runtime Rules）
```

**关键红线**：

- **历史上下文进入快照即不可变**：任务创建后删除会话或新增后续轮次，不改变历史任务的 `execution_snapshot`、`Trace` 与 `Episode`；
- **并发防乱序**：同一 `conversation` 同时只允许一个非终态任务（若已有 `QUEUED/RUNNING` 任务，新提交返回 `409 CONVERSATION_TASK_IN_PROGRESS`），确保每轮上下文线性可解释；
- **独立 Token 预留**：`conversationHistory` 必须受 `maxConversationHistoryTokens` 上限裁剪，不得挤占 `reservedFinalOutputTokens` 或知识库证据空间；
- **不把多轮对话变成第二套 RAG**：前置 RAG 查询默认使用当前轮 `userInput`（后续如需 query rewrite 另行评测立项，不在 V1.1 隐式改写用户查询）。

---

## 4. 数据模型演进规划（增量 Migration 草案）

> 在 V1.0 migration 之后使用更高版本号（如 `V25` / `V26`）增量演进，绝不回改已有 migration。

### 4.1 `agent_app` 扩展（Decision Protocol Mode）

- 新增可空列 `decision_protocol_mode VARCHAR(32)`（CHECK `IN ('STRICT_JSON', 'NATIVE_TOOL_CALL')`，`NULL` 表示继承部署默认 `STRICT_JSON`）；
- 同步纳入 `AgentConfiguration` 与 V0.3 `AgentConfigVersion` 规范化哈希计算（向后兼容历史配置版本缺失值）。

### 4.2 新增表：`agent_conversation`

- `id BIGINT PRIMARY KEY`
- `user_id BIGINT NOT NULL`
- `agent_id BIGINT NOT NULL`
- `title VARCHAR(128) NOT NULL`（默认取首轮提问安全截断摘要，可重命名）
- `status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE'`（CHECK `IN ('ACTIVE', 'ARCHIVED')`）
- `turn_count INT NOT NULL DEFAULT 0`
- `last_task_id BIGINT`
- `created_at TIMESTAMPTZ NOT NULL`
- `updated_at TIMESTAMPTZ NOT NULL`
- `deleted_at TIMESTAMPTZ`
- 复合外键：`(agent_id, user_id) REFERENCES agent_app(id, user_id)`；唯一键 `(id, user_id, agent_id)` 供 `agent_task` 复合外键引用。

### 4.3 `agent_task` 扩展

- 新增可空列 `conversation_id BIGINT NULL`、`turn_index INT NULL`；
- 复合外键：`(conversation_id, user_id, agent_id) REFERENCES agent_conversation(id, user_id, agent_id)`；
- 约束：`CHECK ((conversation_id IS NULL AND turn_index IS NULL) OR (conversation_id IS NOT NULL AND turn_index >= 1))`；
- 唯一索引：`UNIQUE (conversation_id, turn_index) WHERE conversation_id IS NOT NULL`；
- 活跃任务唯一局部索引：`UNIQUE (conversation_id) WHERE conversation_id IS NOT NULL AND status IN ('QUEUED', 'RUNNING')`（数据库级保证同会话串行，零竞态）。

### 4.4 幂等指纹与快照扩展

- 请求指纹 `request_fingerprint`：当请求携带 `conversationId` 时纳入新版本指纹域（与历史无 `conversationId` 请求兼容，同 `Idempotency-Key` 变更 `conversationId` 返回 `409 TASK_IDEMPOTENCY_CONFLICT`）；
- `AgentTaskExecutionSnapshot`：新增可选 `conversationContext`（含 `conversationId`、`turnIndex`、`windowPolicyVersion`、`historyTurns[]`）与 `executionSettings.decisionProtocolMode`，历史快照缺省安全反序列化。

---

## 5. 后端 API 规划草案

| 方法与路径 | 说明 |
| --- | --- |
| `PUT /api/v1/agents/{agentId}`（及创建/详情 DTO） | 在 `executionSettings` 中新增可选 `decisionProtocolMode`（`STRICT_JSON` / `NATIVE_TOOL_CALL` / `null`）；能力查询接口返回当前部署支持的协议选项 |
| `POST /api/v1/agents/{agentId}/conversations` | 创建绑定指定 Agent 的新会话（owner-scoped） |
| `GET /api/v1/agents/{agentId}/conversations` | 分页查询当前用户在该 Agent 下的会话列表（按 `updatedAt DESC`） |
| `GET /api/v1/conversations/{conversationId}` | 查询会话详情与有序任务轮次列表（仅返回摘要与关联 `taskId`，完整 Trace 走既有任务接口） |
| `PATCH /api/v1/conversations/{conversationId}` | 更新会话标题或归档（`ARCHIVED` 会话拒绝新提交任务） |
| `POST /api/v1/agents/{agentId}/tasks` | 新增可选字符串字段 `conversationId`（沿用既有 `Idempotency-Key` 与可选 `configVersionId`）；任务详情及 `Trace.task` 返回可选 `conversation={conversationId, turnIndex}` |

**新增稳定错误码草案**：`DECISION_PROTOCOL_UNSUPPORTED`、`CONVERSATION_NOT_FOUND`、`CONVERSATION_ARCHIVED`、`CONVERSATION_TASK_IN_PROGRESS`。

---

## 6. 前端最小页面与交互改造规划

- **Agent 配置页（`/agents/:agentId`）**：在“高级执行设置”中增加“决策协议模式”下拉选择（`继承部署默认` / `严格 JSON` / `原生 Tool Calling`，按部署能力白名单置灰/提示不支持项）。
- **Agent 运行页（`/agents/:agentId/run` 与 `/tasks/:taskId`）**：
  - 左侧增加简洁的“会话列表 + 新建会话”栏；
  - 选中会话后，主区域按轮次纵向展示历史 `userInput` + `finalAnswer`（每轮附带“查看任务 / 查看 Trace”链接），底部输入框继续向当前会话提交下一轮（底层仍走标准 `POST /api/v1/agents/{agentId}/tasks` + `Idempotency-Key` + 既有可恢复 SSE）；
  - 当会话中有任务正在执行时禁用重复提交并明确提示，不破坏现有单任务直达 `/tasks/:taskId` 路由。
- **Trace 页（`/tasks/:taskId/trace`）**：Overview 展示本次冻结的 `decisionProtocolMode` 与（若有）`conversationId / turnIndex` 及截断后的历史轮次数。

---

## 7. 分片施工路线（2 片）

### `V1.1-A`：Native Tool Calling 决策适配与 V0.3 评测 A/B 验证

- **范围**：`LlmGateway` 原生工具调用请求/响应扩展、`NativeToolCallDecisionAdapter`、`agent_app.decision_protocol_mode` 迁移与 `AgentConfigVersion` 兼容、`AgentPage` 协议选择项；
- **验收重点**：
  - 受控测试覆盖 `STRICT_JSON` 与 `NATIVE_TOOL_CALL` 双模式、未绑定工具/非法参数/多工具返回拒绝、完整预算与重复循环保护、Trace/Episode 审计一致性；
  - **使用 V0.3 Evaluation CLI** 在同一固定 12 例评测集上对比 `STRICT_JSON` vs `NATIVE_TOOL_CALL`（明确标注真实调用与覆盖率，不跳过 B 比较门禁）。

### `V1.1-B`：轻量多轮 `conversation` 上下文与运行页连续对话

- **范围**：`agent_conversation` 与 `agent_task.conversation_id/turn_index` 迁移、串行并发约束、确定性滑动窗口快照冻结、会话 API 与前端运行页会话栏；
- **验收重点**：
  - 真实 PostgreSQL 验证跨 owner 隔离、并发提交触发 `409 CONVERSATION_TASK_IN_PROGRESS`、历史轮次截断边界与预算保护、失败轮次不污染后续上下文；
  - 浏览器端到端验证“第 1 轮提问缺订单号 → Agent 澄清追问 → 第 2 轮仅回复 `order_1024` → Agent 结合上下文调用工具并输出诊断结论 → 刷新恢复一致”。

---

## 8. V1.1 明确不做（Stop-the-line 边界）

- 框架自动多步 Tool Loop（Spring AI 自动函数回调）；
- 单次决策并行执行多个工具（`parallel_tool_calls = true`）；
- LLM 自动生成会话摘要或跨会话长期记忆（Long-term Memory）；
- Query Rewrite（用大模型改写用户问题再去检索）；
- 写操作工具或人工审批状态机（归属 V1.2）。

---

## 9. V1.1 Release Gate（完成标准）

1. `STRICT_JSON` 与 `NATIVE_TOOL_CALL` 两种决策模式均走同一 `AgentDecision`、`ToolRuntime`、预算守卫与 Trace/Episode 路径，无旁路执行；
2. 完成至少一次真实模型下 `NATIVE_TOOL_CALL` 的端到端混合工具任务（含 `BUILTIN + MCP`）验收，并在 V0.3 Evaluation CLI 中留存可回查的对比报告证据；
3. 多轮 `conversation` 的串行局部唯一索引、有界窗口裁剪、不可变快照、浏览器两轮澄清追问闭环与刷新恢复全部通过；
4. V0.1–V1.0 既有受控回归、前端测试/构建无退化。
