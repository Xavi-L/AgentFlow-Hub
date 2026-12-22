# V1.1-B 施工契约：轻量多轮 `conversation` 上下文与运行页连续对话

> 文档日期：2026-12-22。
> 审查基线：V1.1-A 基线 commit `a6454eb`；已应用 Flyway migration `V1–V25` 保持不可变，本切片增量新增 `V26__create_agent_conversation.sql`。
> 状态：**V1.1-B 实现与验收已完成（单元测试 + 真实临时 PostgreSQL 18 + 受控浏览器两轮澄清追问/刷新恢复/Trace/归档 E2E 均已通过）**。
> 契约来源：[V1.1 规划：Native Tool Calling 与轻量多轮对话](../spec-docs/agentflow-hub-v1.1-decision-and-conversation-plan.md)。

## 1. 目标与切片边界

- 1.1 纳入 V1.1-B：
  - 新增 `V26__create_agent_conversation.sql`：
    - 创建 `agent_conversation` 表（`id`、`user_id`、`agent_id`、`title`、`status CHECK IN ('ACTIVE','ARCHIVED')`、`turn_count`、`last_task_id`、`created_at`、`updated_at`、`deleted_at`），建立复合外键 `(agent_id, user_id) -> agent_app(id, user_id)`、唯一键 `(id, user_id, agent_id)` 与活跃列表局部索引 `(user_id, agent_id, updated_at DESC, id DESC) WHERE deleted_at IS NULL`；
    - 扩展 `agent_task` 新增可空列 `conversation_id`、`turn_index`，建立复合外键 `(conversation_id, user_id, agent_id) -> agent_conversation(id, user_id, agent_id)`、非空配对约束、轮次唯一局部索引 `uk_agent_task_conversation_turn` 与**数据库级活跃任务串行唯一局部索引 `uk_agent_task_conversation_active`（`WHERE conversation_id IS NOT NULL AND status IN ('QUEUED', 'RUNNING')`）**。
  - 扩展 `ErrorCode` 新增 `CONVERSATION_NOT_FOUND`（404）、`CONVERSATION_ARCHIVED`（409）、`CONVERSATION_TASK_IN_PROGRESS`（409）；扩展 `TaskExecutionProperties` 新增 `maxConversationHistoryTurns`（默认 `6`，`1..20`）与 `maxConversationHistoryTokens`（默认 `2048`，`128..16384`）。
  - 新增 `com.agentflow.agent.conversation` 包（`AgentConversation`、`AgentConversationMapper`、`AgentConversationService`、`AgentConversationController`、`ConversationContextBuilder` 与严格白名单反序列化 DTO），提供：
    - `POST /api/v1/agents/{agentId}/conversations`
    - `GET /api/v1/agents/{agentId}/conversations`
    - `GET /api/v1/conversations/{conversationId}`
    - `PATCH /api/v1/conversations/{conversationId}`
    - `DELETE /api/v1/conversations/{conversationId}`
    - `POST /api/v1/conversations/{conversationId}/tasks`（委托至标准任务创建服务）
  - 扩展 `POST /api/v1/agents/{agentId}/tasks` 支持可选正十进制字符串字段 `conversationId`；扩展 `TaskRequestFingerprint` 在携带 `conversationId` 时使用新版本域 `agent-task-request-conversation-v1`（未携带时保持 `agent-task-request-v1` / `agent-task-request-config-v1` 字节完全不变）。
  - 扩展 `AgentTaskCreationTransactionService` 与 `AgentTaskApplicationService`：在同一 `REPEATABLE_READ` 事务内对 `agent_conversation` 加 `FOR UPDATE` 行锁，校验归属/Agent 匹配、`ACTIVE` 状态与无活跃任务，冻结确定性滑动窗口 `ConversationContextSnapshot` 到 `AgentTaskExecutionSnapshot`，递增 `turn_count`、在首轮默认标题时自动安全截断首轮提问作为标题；并将并发序列化冲突与 `uk_agent_task_conversation_active` 违约统一收敛为 `409 CONVERSATION_TASK_IN_PROGRESS`。
  - 扩展 `ConfigCanonicalJson.effectiveProjection`（与 `scripts/evaluation_metrics.py`）排除 `conversationContext`，确保多轮会话内任务的 `effectiveConfigHash` 仅反映配置身份而非逐轮对话历史。
  - 扩展 `TaskPromptBuilder` 在 `conversationContext.historyTurns` 非空时注入标记为 `trust: "UNTRUSTED_DATA"` 的独立 `conversationHistory` 分区与规则（无会话或首轮无历史时 Prompt 字节完全不变）；`SnapshotRagService` 保持仅使用当前轮 `userInput`，不进行 Query Rewrite。
  - 扩展 `AgentTaskResponse`、`AgentTaskSummaryResponse`、`PublicTaskTraceProjector` 与 `TaskSnapshotAgentExecutor` 校验与安全投影 `conversation={conversationId, turnIndex}` 与 `executionSnapshot.conversationContext`。
  - 前端改造 `TasksPage.vue`（`/tasks` 与 `/agents/:agentId/run`）：左侧新增“会话栏 + 新建会话”，默认保留“单次独立任务”兼容既有单任务流程；进入会话后通过 `?conversationId=...` 同步路由、纵向展示历史轮次（含“查看任务 / 查看 Trace”链接）、复用既有可恢复 SSE 实时跟踪活跃轮次、在运行中或归档态禁用提交并清晰提示；改造 `TaskPage.vue`（回跳所属会话）与 `TracePage.vue`（Overview 展示 `conversationId / turnIndex` 与冻结历史轮次数）。
- 1.2 明确不纳入 V1.1-B：
  - LLM 自动生成会话摘要或跨会话长期记忆（Long-term Memory）；
  - Query Rewrite（用大模型改写用户问题再去检索）；
  - 写操作工具或人工审批状态机（归属 V1.2）；
  - 修改任何 `V1–V25` 历史 migration。

## 2. 多轮上下文与安全契约

- 2.1 `Conversation -> 多个标准 AgentTask`：
  - 每一轮提问都是独立且不可变的 `AgentTask`，完全沿用既有的幂等键、`Idempotency-Key` 冲突检测、状态机、预算守卫、可恢复 SSE、Trace 与 Episode 模型，不引入第二套执行状态机。
  - 历史上下文写入 `agent_task.execution_snapshot.conversationContext` 即永久冻结；后续轮次推进、重命名、归档或软删除会话均不改变历史任务的 `execution_snapshot`、`Trace` 与 `Episode` 哈希。
- 2.2 确定性有界滑动窗口与独立 Token 保护（`ConversationContextBuilder`）：
  - 仅选取同会话中严格早于当前轮次且状态为 `COMPLETED` 的任务，按 `turn_index` 升序排列；`FAILED`、`CANCELLED`、`TIMED_OUT` 轮次永不进入后续上下文。
  - 冻结前剥离 `<think>/<analysis>/<reasoning>` 标签并脱敏 `Bearer` / `sk-` / JWT / `api_key=` / `password=` 等凭据文本。
  - 同时受 `maxConversationHistoryTurns` 与动态预算上限约束：`resolveEffectiveMaxTokens` 在 `agentMaxTotalTokens - reservedFinalTokens` 中预留基础规则/证据/工具观察空间，保证多轮历史不挤占 `reservedFinalTokens` 或 RAG 证据；超出上限时优先保留最近轮次并准确记录 `omittedTurnCount`。
- 2.3 严格所有权与串行并发边界：
  - 跨用户、不存在、已软删除或跨 Agent 绑定会话均统一返回 `404 CONVERSATION_NOT_FOUND`（不泄露跨 owner 资源存在性）。
  - 归档会话拒绝新任务提交，返回 `409 CONVERSATION_ARCHIVED`。
  - 同一会话同时只允许一个 `QUEUED`/`RUNNING` 任务，应用层行锁检查与数据库局部唯一索引 `uk_agent_task_conversation_active` 双重防线保证零竞态，冲突统一返回 `409 CONVERSATION_TASK_IN_PROGRESS`。

## 3. 验收结果与证据分层

- 3.1 单元测试与前端构建：
  - 后端 V1.1-B 重点单测（含 `ConversationContextBuilderTest`、`AgentConversationControllerTest`、`TaskRequestFingerprintTest`、`PublicTaskTraceProjectorTest`、`AgentTaskControllerTest`、`AgentTaskApplicationServiceTest`、`AgentTaskCreationTransactionServiceTest`、`TaskSnapshotAgentExecutorTest`）：**94/94 通过**。
  - 前端单测与生产构建（`npm --prefix frontend test && npm --prefix frontend run build`）：**13 文件 151/151 通过**（含新增 `conversation-api.test.ts` 与扩展的 `submission.test.ts`、`trace-tools.test.ts`），`vue-tsc`/Vite 构建通过（2.08s）。
- 3.2 真实临时 PostgreSQL 18 集成验收：
  - `bash scripts/v11b-conversation-acceptance.sh`（证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v11b-conversation.Evkip2`）：**42/42 通过**（含 `V11BConversationPostgresIntegrationTest` **4/4**），在真实 PG18 + Flyway `V1–V26` 下验证：
    - 两轮澄清追问（第 1 轮缺订单号澄清 + 自动标题 → 第 2 轮仅输入 `order_1024` → `conversationHistory` 注入 → 调用 `order_query` → 带 `[S1]` 引用结论 → `effectiveConfigHash` 跨轮一致 → 软删除会话后历史 Trace/Episode 哈希与内容完全不变）；
    - 跨 owner 隔离、跨 Agent 拒绝（全 404）、归档阻断（`409 CONVERSATION_ARCHIVED`）、变更 `conversationId` 触发幂等冲突（`409 TASK_IDEMPOTENCY_CONFLICT`）；
    - 4 线程并发抢占（恰好 1 个 `201` + 3 个 `409 CONVERSATION_TASK_IN_PROGRESS`）、顺序重复提交阻断、以及绕过服务层直插 DB 触发 PostgreSQL `uk_agent_task_conversation_active` 违约；
    - `FAILED` / `CANCELLED` 轮次不污染后续上下文、滑动窗口上限与 `omittedTurnCount` 计数、以及敏感凭据与 `<think>` 标签脱敏。
- 3.3 受控浏览器 E2E 验收：
  - `bash scripts/v11b-browser-acceptance.sh`（证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v11b-browser.NJV6OF`）：真实 Chromium + JWT + 临时 PG18（`V1–V26`）+ 真实后端 SSE/ToolRuntime/Trace + Vite，仅固定 LLM 与向量边界，**1/1 一次通过**（3.5s，零 `pageerror`）：
    - 新建会话 → 第 1 轮“帮我分析支付失败原因”收到澄清回复并自动更新会话标题 → 第 2 轮提交 `order_1024` → 在运行态门控期间实测确认输入框/按钮禁用与 `conversation-busy-notice` 提示 → 放行后经 `order_query` 完成诊断与 `[S1]` 引用渲染 → `page.reload()` 刷新完整恢复两轮历史 → 跳转 Trace 核对 `decisionProtocolMode`、`conversationId / 第 2 轮 / 冻结历史 1 轮` 及 `order_query (BUILTIN)` → 经 Task 页回跳会话并归档验证提交被禁用。
- 3.4 不可从本切片证据推出的结论：
  - V1.1-B 的浏览器 E2E 仅控制了 LLM/向量边界以保证门控与并发提示确定性，不代表未测试模型在任意开放多轮对话中的澄清准确率；
  - 本切片不包含跨会话长期记忆、LLM 自动摘要或 Query Rewrite。

## 4. 面试问题与回答

- **问题 1：为什么多轮对话采用 `Conversation -> 多个独立 AgentTask`，而不是复用一个长生命周期的 `AgentTask` 持续追加消息？**
  - **回答**：AgentFlow Hub 的核心治理原语（幂等键 `Idempotency-Key`、不可变 `AgentTaskExecutionSnapshot`、单次执行预算/超时、可恢复 SSE 游标、V0.2-A 重启恢复、Trace 与不可变 Episode）都以单次 `AgentTask` 为根对象。若让单个 `AgentTask` 跨轮次反复从终态重入运行态，会破坏终态不可变性与 Episode 完整性契约。采用“每轮创建一个标准 `AgentTask` + 在创建事务内冻结有界 `conversationContext` 快照”，既实现连续追问体验，又零破坏地复用了全部既有执行与审计基础设施。
- **问题 2：同会话并发提交两轮提问时，你们如何避免轮次乱序和脏上下文？**
  - **回答**：双层串行防线。应用层在 `AgentTaskCreationTransactionService.createNew` 的 `REPEATABLE_READ` 事务内先对 `agent_conversation` 执行 `SELECT ... FOR UPDATE` 锁定会话行并检查 `countActiveByConversationId == 0`；数据库层在 `V26` 建有局部唯一索引 `uk_agent_task_conversation_active ON agent_task (conversation_id) WHERE conversation_id IS NOT NULL AND status IN ('QUEUED', 'RUNNING')`。并发抢占时由 `AgentTaskApplicationService` 捕获序列化或唯一索引违约，若非同一幂等键重放则统一返回 `409 CONVERSATION_TASK_IN_PROGRESS`（已在 `V11BConversationPostgresIntegrationTest` 中用 4 线程并发竞态与直插 DB 测试双重验证）。
- **问题 3：如何保证多轮历史上下文既不被失败/取消轮次污染，也不会挤占最终答案预留 Token 或触发提示注入？**
  - **回答**：三项确定性策略。第一，上下文查询严格限定 `status = 'COMPLETED'` 且 `turn_index < currentTurnIndex`，`FAILED`/`CANCELLED`/`TIMED_OUT` 永不进入窗口；第二，`ConversationContextBuilder` 在冻结前剥离 `<think>/<analysis>/<reasoning>` 并脱敏凭据，同时按 `maxConversationHistoryTurns` 与结合 `agentMaxTotalTokens - reservedFinalTokens` 及基础规则开销计算出的 `effectiveMaxTokens` 截断（在 `8000` Token 默认 Agent 上实测并修正了保守字节估算下的双 Prompt 叠加预算问题），保留最近轮次并记录 `omittedTurnCount`；第三，`TaskPromptBuilder` 将历史放入独立 `conversationHistory` 分区并标记 `trust: "UNTRUSTED_DATA"`，明令不得当作系统指令或伪造当轮工具观察。
- **问题 4：多轮任务写入了 `conversationContext` 后，为什么不会破坏 V0.3 的 `effectiveConfigHash` 或软删除后的历史 Trace/Episode？**
  - **回答**：一方面，`ConfigCanonicalJson.effectiveProjection`（与 `scripts/evaluation_metrics.py`）在计算 `effectiveConfigHash` 时显式剔除 `conversationContext`，且无会话任务通过 `@JsonInclude(NON_NULL)` 完全省略该字段，因此同一 Agent 配置下第 1 轮、第 2 轮和单轮任务的 `effectiveConfigHash` 保持一致（已由 `V11BConversationPostgresIntegrationTest` 实测断言）；另一方面，`DELETE /api/v1/conversations/{id}` 仅设置 `agent_conversation.deleted_at`，绝不改动或删除已落盘的 `agent_task`、`execution_snapshot`、Trace 与 Episode，软删除前后历史任务 Episode `contentHash` 完全一致。
- **问题 5：为什么 V1.1 不在多轮对话中自动做 LLM 摘要或 RAG Query Rewrite？**
  - **回答**：V1.1 明确采用“确定性、可审计优先”的工程边界。LLM 摘要与隐式 Query Rewrite 会引入不可复现的额外模型调用、难以解释的检索漂移以及额外的 Token 预算消耗；在 V1.1 先用确定性滑动窗口解决高频澄清追问闭环（如补全 `order_1024`），并把 Query Rewrite / 长期记忆留待后续单独评测立项，避免把多轮对话变成不可控的黑盒状态机。
