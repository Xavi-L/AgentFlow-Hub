# V1.2-C 施工契约：前端审批卡片、待审批列表、Trace 策略/审批视图与端到端验收

> 文档日期：2026-12-24。
> 审查基线：V1.2-B commit `11c266a`；本切片完成 V1.2 前端人工审批交互、Trace 策略与审批可视化、受控浏览器 5 场景矩阵、真实模型 + 真实浏览器端到端闭环，以及 V0.1–V1.2 全量回归验收。
> 状态：**V1.2-C 实现与验收已完成（前端单测/构建 + 受控浏览器 5/5 + 真实 `glm-5.2`/DashScope/Qdrant + 真实 Chromium 端到端 1/1 + 全量历史回归全部通过）**。
> 契约来源：[V1.2 规划：写工具治理、最小 ToolPolicy 与人工审批（HITL）](../spec-docs/agentflow-hub-v1.2-tool-policy-and-hitl-plan.md)。

## 1. 目标与切片边界

- 1.1 纳入 V1.2-C：
  - **协议与状态层**（`frontend/src/lib/types.ts`、`events.ts`、`approval-api.ts`、`stores/runtime.ts`、`presentation.ts`、`trace-tools.ts`）：
    - 扩展 `TaskStatus` 支持非终态 `WAITING_APPROVAL`（文案“等待人工确认”）；扩展 `EVENT_TYPES` 支持 `APPROVAL_REQUIRED` 与 `APPROVAL_RESOLVED` 并接入 `validateEvent` 严格字段校验；
    - 新增 `approvalApi`（`list` / `get` / `approve` / `reject`）及轻量事件通知总线 `onApprovalsChanged` / `notifyApprovalsChanged`，保留无损大整数字符串 ID 校验；
    - 扩展 `createTaskRuntime`：实时接收 `APPROVAL_REQUIRED` 后在不断开 SSE 连接的前提下切入 `WAITING_APPROVAL` 并填充 `pendingApproval`，收到 `APPROVAL_RESOLVED` 后无缝清空审批卡片并继续消费后续事件直至终态校验收敛；
    - 在 `presentation.ts` 补齐 `TOOL_POLICY_BLOCKED`、`TOOL_APPROVAL_REJECTED`、`APPROVAL_NOT_FOUND`、`APPROVAL_ALREADY_DECIDED`、`APPROVAL_EXPIRED`、`OUTCOME_UNKNOWN` 的可读错误指引。
  - **审批交互与页面**：
    - 新增 [ApprovalCard.vue](../frontend/src/components/ApprovalCard.vue)：展示目标工具名与 `toolCode`、副作用标签（`需人工确认（写操作）` + `IDEMPOTENT_WRITE`）、脱敏参数 JSON、每秒更新的过期倒计时、可选备注输入，以及带 `busy` 防双击锁的“批准执行”/“拒绝”按钮；
    - 更新 [TaskPage.vue](../frontend/src/pages/TaskPage.vue) 与 [TasksPage.vue](../frontend/src/pages/TasksPage.vue)：在任务运行页及多轮会话运行轮次中内嵌 `ApprovalCard`，页面刷新后通过 `GET /tasks/{taskId}/trace` 完整重建审批卡片；
    - 新增 [ApprovalsPage.vue](../frontend/src/pages/ApprovalsPage.vue)（路由 `/approvals`）并在 [App.vue](../frontend/src/App.vue) 顶部导航增加“待审批”入口与实时未决数量徽标：支持按 `PENDING / ALL / APPROVED / REJECTED / EXPIRED / CANCELLED` 筛选、分页、跳转任务页/Trace 页以及列表页内联批准/拒绝；
    - 更新 [agent-api.ts](../frontend/src/lib/agent-api.ts) 与 [AgentPage.vue](../frontend/src/pages/AgentPage.vue)：开放内置受控写工具 `payment_issue_ticket_create` 绑定，并为所有可选工具显式标注 `只读` 或 `需人工确认（写操作）`（同时保留 MCP 工具原有的 `READ_ONLY` 标识以维持 V1.0-C 向后兼容）；
    - 更新 [EventTimeline.vue](../frontend/src/components/EventTimeline.vue) 与 [TracePage.vue](../frontend/src/pages/TracePage.vue)：时间线支持 `APPROVAL_REQUIRED` / `APPROVAL_RESOLVED` 详情，Trace 概览新增“策略 / 审批”计数，冻结工具快照标注副作用级别，工具调用卡片内联展示对应的 Policy 决策与审批状态，并新增 `策略审计` 与 `人工审批` 独立标签页展示 `policyVersion`、`policyCodes`、`safeReason`、`inputFingerprint`、`decisionBy`、`decidedAt`、`decisionComment` 与脱敏参数快照。
  - **兼容性微调（回归发现并即时修复）**：
    - `AgentTaskLifecycleTransactionService` 与 `TaskRunner` 的 `ApprovalTransactionService` 构造注入改为 `ObjectProvider<ApprovalTransactionService>`，确保未加载审批 Bean 的 V0.2-B 最小切片测试 `TaskSettlementPostgresIntegrationTest` 保持兼容；
    - `V12ApprovalAcceptanceFixture` 注解由 `@Configuration` 改为 `@TestConfiguration`，防止在其他测试 fixture 启动时被 `@SpringBootApplication` 扫描产生双 `@Primary LlmGateway` 冲突。
- 1.2 明确不纳入 V1.2-C：
  - 多级审批流、WebSocket 推送替代 SSE、自定义审批模板或动态策略编辑器；
  - 开放外部写型 MCP 工具免审批执行。

## 2. 验收结果与证据分层

- 2.1 前端单元测试与生产构建：
  - `npm --prefix frontend test && npm --prefix frontend run build`：**14 个测试文件 155/155 通过**（含新增 `approval-api.test.ts` 与扩展的 `events.test.ts`、`runtime.test.ts`、`agent-api.test.ts`、`trace-tools.test.ts`）；`vue-tsc --noEmit && vite build` 零错误通过（1.98s）。
- 2.2 受控浏览器 5 场景矩阵验收：
  - `bash scripts/v12c-browser-acceptance.sh`（证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v12c-browser.BQs6Zd`）：**5/5 通过（9.9s）**：
    1. Agent 页验证 `只读` vs `需人工确认（写操作）` 标签 → 提交任务实时 SSE 弹出审批卡片 + 顶部徽标 `1` → `page.reload()` 刷新重建审批卡片 → `/approvals` 列表查看并跳回任务页 → 批准执行后无缝收敛 `COMPLETED` → PG `demo_support_ticket = 1` → Trace 展示 `ALLOW + REQUIRE_APPROVAL` 策略与 `已批准` 审批审计 → `COMPLETE` Episode；
    2. 拒绝审批 + 顽固重试拦截 → 收敛 `COMPLETED`、0 张工单、1 条 `REJECTED` 审批；
    3. `WAITING_APPROVAL` 期间点击取消任务 → 立即转 `CANCELLED`、审批单转 `CANCELLED`、0 张工单；
    4. 审批过期 → 后台 sweeper 推送实时 SSE 至浏览器收敛 `TIMED_OUT / APPROVAL_EXPIRED`、0 张工单；
    5. 真实后端 JVM `kill -9` + `CONTROLLED_SINGLE_HOST` 重启 → 浏览器刷新仍保留原 `approvalId` 审批卡片 → 批准后完成并落库 1 张工单。
- 2.3 真实大模型 + 真实浏览器端到端验收（Release Gate #4）：
  - `python3 scripts/evaluation-with-ide-env.py --target v12c`（生产代码 classpath，零测试类/零 mock，真实智谱 `glm-5.2` + 真实 DashScope `text-embedding-v4` 1024d + 本机 Qdrant + 临时 PG18 + Vite + 真实 Chromium 浏览器，证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v12c-real.N98amo`）：**1/1 通过（13.0s）**：
    - 浏览器内新建知识库 → 上传 `v12c-hitl-payment-ticket.md` → 解析 + 真实 DashScope/Qdrant 向量化至 `READY` → 新建 `glm-5.2` Agent 绑定知识库与 `order_query` + `payment_log_query` + `payment_issue_ticket_create` → 提交排查并建单任务（task `2135789886833651713`）；
    - 真实 `glm-5.2` 依次调用 `order_query`（`ALLOW`）与 `payment_log_query`（`ALLOW`）核实证据，随后发起 `payment_issue_ticket_create`（`REQUIRE_APPROVAL`）进入 `WAITING_APPROVAL`（审批单 `2135789905611550722`，此时 `demo_support_ticket = 0`）；
    - 浏览器 `page.reload()` 刷新验证持久化恢复后，填写审批备注点击“批准执行” → 真实 `glm-5.2` 恢复执行写工具并生成最终中文答复（含 `order_1024` 与 `[S1]` 引用）；
    - PostgreSQL 核实恰好落库 1 张工单（`ticketId = 2135789908534980609`、`idempotency_key = task:2135789886833651713:step:2135789905565413378`、`order_no = order_1024`）；Trace 页 `策略审计`（3 条）与 `人工审批`（1 条 `已批准`）展示完整；Episode `completeness.status = COMPLETE`（`missingSources = []`、`steps = 9`、`llmCalls = 5`、`toolCalls = 3`、`policyChecks = 3`、`approvals = 1`、`events = 29`、`executionLatencyMs = 9086`）。
- 2.4 不可从本切片证据推出的结论：
  - 真实模型端到端验收为单次固定支付样本下的 `glm-5.2` 验证，不能外推为任意第三方模型在任意复杂业务下 100% 不误调用写工具；真实环境中写操作安全仍由服务端 `ToolPolicyEvaluator` 与 `WAITING_APPROVAL` 强门禁兜底。

## 3. 面试问题与回答

- **问题 1：前端收到 `APPROVAL_REQUIRED` 后为什么不断开 SSE 连接，而页面刷新后又能无损重建审批卡片？**
  - **回答**：`WAITING_APPROVAL` 在 `frontend/src/lib/types.ts` 中被定义为非终态，因此 `createTaskRuntime` 的 `pump()` 循环在应用 `APPROVAL_REQUIRED` 事件时直接通过事件载荷更新 `task.status = 'WAITING_APPROVAL'` 与 `task.pendingApproval`，并保持现有 SSE 长连接持续监听。这样用户点击“批准执行”或“拒绝”后，服务端写入的 `APPROVAL_RESOLVED`、`TOOL_FINISHED`、`ANSWER_CHUNK`、`TASK_COMPLETED` 会沿着同一游标无缝推进，无需前端轮询或重连；如果用户关闭或刷新页面，重新进入 `/tasks/:taskId` 时会先调用 `GET /api/v1/tasks/{taskId}/trace`，由后端从 `approval_request` 表还原权威 `task.pendingApproval`，并从 `task.lastEventSequence` 续订 SSE。
- **问题 2：用户在审批卡片上快速双击“批准执行”甚至同时开两个标签页分别点批准和拒绝，前后端怎么配合防止重复建单？**
  - **回答**：采用前端体验防抖 + 后端强一致双重保障。前端 `ApprovalCard.vue` 与 `ApprovalsPage.vue` 在点击瞬间即通过 `busy` 锁定批准/拒绝两个按钮，避免同一页面重复发起请求；更重要的是，任何前端防护都不可替代服务端一致性——多标签页并发点击时，后端 `ApprovalTransactionService.decideLocked` 按 `agent_task -> approval_request` 锁序加行锁，同态重复批准幂等返回 200 且不二次入队，异态冲突拒绝返回 409 `APPROVAL_ALREADY_DECIDED` 并在前端用 `taskFailureMessage` 提示清晰原因，数据库层的 `resume_consumed_at` 与 `demo_support_ticket.idempotency_key` 唯一索引则确保即使异常重入也最多落库 1 张工单。
- **问题 3：这次 V1.2 全量回归时发现了哪些跨版本兼容问题，是如何定位和修复的？**
  - **回答**：在跑全量 V0.1–V1.2 回归时实际拦截并修复了三处真实问题：第一，`V0.3-A` 回归中的 `TaskSettlementPostgresIntegrationTest` 只加载最小结算切片上下文而不加载审批 Bean，导致新增的 `ApprovalTransactionService` 构造参数报错，改为 `ObjectProvider<ApprovalTransactionService>` 后解决；第二，`V0.2-A` 重启回归启动自带 fixture 时因 `V12ApprovalAcceptanceFixture` 误标了 `@Configuration` 被组件扫描进上下文触发双 `@Primary LlmGateway` 冲突，改为 `@TestConfiguration` 后彻底隔离；第三，`V1.0-C` 浏览器回归检查 MCP 工具仍带 `READ_ONLY` 文本，在 `AgentPage.vue` 保留 MCP `READ_ONLY` 标签并与新的 `只读` / `需人工确认（写操作）` 副作用标签并存后全部恢复全绿。
- **问题 4：在真实模型 + 真实浏览器 E2E 中，如何证明写工具确实是在人工批准后才执行，而不是模型在挂起前偷偷落库？**
  - **回答**：在 `v12c-real-approval.spec.ts` 中，我们在浏览器观察到 `task-status = WAITING_APPROVAL` 且 `ApprovalCard` 出现后、点击“批准执行”**之前**，直接查询 PostgreSQL 断言 `SELECT count(*) FROM demo_support_ticket WHERE task_id = ...` 严格等于 `0`；执行 `page.reload()` 确认挂起态持久化后，才在真实浏览器点击“批准执行”；终态 `COMPLETED` 后再断言 `demo_support_ticket` 计数变为 `1`，且 Trace 的事件序列顺序满足 `APPROVAL_REQUIRED -> APPROVAL_RESOLVED -> TOOL_FINISHED -> TASK_COMPLETED`，Episode 完整度为 `COMPLETE`。
