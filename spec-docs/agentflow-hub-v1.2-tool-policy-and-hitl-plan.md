# AgentFlow Hub V1.2 规划：写工具治理、最小 ToolPolicy 与人工审批（HITL）

> 文档状态：**NORMATIVE-PLANNING（规划已冻结，尚未施工）**  
> 权威范围：新 V1.2（Agent 第一梯队能力·下）目标、工具副作用分级、最小 `ToolPolicy`、`WAITING_APPROVAL` 持久化审批状态机、写工具幂等边界、数据/API/前端投影与 Release Gate  
> 前置依赖：`V1.0`（受控 MCP）与 `V1.1`（或可直接基于 `V1.0` 独立推进）；已应用历史 migration 严格不可变  
> 生效日期：2026-11-30

---

## 1. 目标与问题背景

截至 V1.1，AgentFlow Hub 的全部内置工具与 MCP 工具均被硬约束为 `READ_ONLY`。这保证了只读安全，但在真实企业 Agent 落地与面试深挖中，必然面临两个核心问题：

1. **只读之外的动作怎么控？** 当支付诊断完成，用户希望 Agent 进一步执行有副作用的动作（例如“为 `order_1024` 创建支付异常排查/退款工单”）时，不能把写操作直接暴露给模型静默执行；
2. **如何构建真正的 Human-in-the-Loop（HITL）？** `tool_definition` 从 V13 起就保留了 `requires_confirmation` 和 `permission_level` 字段，但正如 [agentflow-hub-agent-harness-design.md §5.5](agentflow-hub-agent-harness-design.md#55-人工确认) 所约定：在没有完整持久审批状态机之前，绝不能宣称实现了人工确认。

**V1.2 的核心目标**是把平台从“只读受控 Agent”升级为“**支持副作用治理与可恢复人工审批的生产级 Agent**”，建立：

```text
ToolRuntime 硬校验（不可绕过）
-> 最小 ToolPolicy 评估（ALLOW / ALLOW_WITH_WARNING / BLOCK / REQUIRE_APPROVAL）+ policy_check_log
-> 命中 REQUIRE_APPROVAL：创建持久 approval_request -> 挂起 task 为 WAITING_APPROVAL -> 释放工作线程
-> 审批人核对脱敏参数后 Approve / Reject（幂等、防篡改、有时效）
-> Approve：重新派发恢复执行该冻结写工具（带幂等键，零重复执行）-> 继续完成最终生成
-> Reject：记录拒绝审计 -> 注入安全 observation 供 Agent 收敛回答，禁止模型绕过重试
```

---

## 2. 已冻结的核心设计决策

| 决策项 | V1.2 冻结选择 | 理由与边界 |
| --- | --- | --- |
| **工具副作用分级** | 显式声明 `side_effect_class`：`READ_ONLY` / `IDEMPOTENT_WRITE` / `NON_IDEMPOTENT_WRITE` | V1.2 首期允许 `READ_ONLY` 与受控 `IDEMPOTENT_WRITE`（必须携带确定性幂等键）；`NON_IDEMPOTENT_WRITE` 默认被策略拒绝，避免不可逆副作用 |
| **策略位置与边界** | `ToolPolicyEvaluator` 位于 `ToolRuntime` **硬校验之后、执行器之前** | 工具存在、`ACTIVE`、snapshot `inputSchemaHash` 与参数校验仍是不可绕过的硬契约；Policy 只能做风控决策（`ALLOW` / `ALLOW_WITH_WARNING` / `BLOCK` / `REQUIRE_APPROVAL`），绝不能“放行”硬校验失败的调用 |
| **生命周期状态扩展** | `TaskStatus` 增量新增 `WAITING_APPROVAL`（非终态，`phase = NULL`） | 挂起时**必须释放 `TaskRunner` 线程与 V0.2-B 外部调用并发许可**，绝不在内存中阻塞线程死等人工点击 |
| **与 V0.2-A 重启恢复的兼容** | **`WAITING_APPROVAL` 在进程重启后保留挂起，不被 V0.2-A 误判为崩溃孤儿** | 等待审批是正常持久化业务态；仅当 `expires_at` 超时或用户取消时才收敛，保证跨重启的真实持久化审批体验 |
| **Deadline 分离语义** | 执行期 `deadline` 与审批窗口 `approval_expires_at` 分离 | 审批挂起期间暂停扣减执行期剩余时间（或恢复后按剩余执行预算重新计算 `resumeDeadlineAt`），防止 120s 任务超时把正常等待审批的请求直接杀掉 |
| **审批人权限模型** | 默认由任务 owner（或 `ADMIN`）在登录态下审批自身挂起任务；防越权枚举统一 `404` | 复用既有 `app_user`（`USER` / `ADMIN`），不在 V1.2 引入多级会签或企业组织 RBAC 平台 |
| **演示写操作工具** | 新增受控演示写工具 `payment_issue_ticket_create`（`IDEMPOTENT_WRITE`、`requires_confirmation = true`、`permission_level = HIGH`） | 在演示库新增 `demo_support_ticket` 表，幂等键绑定 `(task_id, step_id)`，使支付诊断全链路能完整演示“查询订单/日志/渠道 → 提出建单 → 人工审批 → 落库建单 → 输出单号与完整 Trace” |

---

## 3. 核心架构与状态机设计

### 3.1 `TaskStatus` 增量状态机

```mermaid
stateDiagram-v2
    [*] --> QUEUED
    QUEUED --> RUNNING: conditional claim
    QUEUED --> CANCELLED: cancel before claim
    QUEUED --> FAILED: dispatch rejected

    RUNNING --> WAITING_APPROVAL: ToolPolicy REQUIRE_APPROVAL (commit approval_request & release thread)
    WAITING_APPROVAL --> QUEUED: APPROVED (conditional resume re-enqueue with resume_token)
    WAITING_APPROVAL --> QUEUED: REJECTED (conditional resume to synthesize safe answer)
    WAITING_APPROVAL --> CANCELLED: user cancel
    WAITING_APPROVAL --> TIMED_OUT: approval expires_at exceeded (APPROVAL_EXPIRED)

    RUNNING --> COMPLETED: final answer committed
    RUNNING --> FAILED: execution error
    RUNNING --> CANCELLED: cancel observed
    RUNNING --> TIMED_OUT: execution deadline exhausted
```

**核心不变量（防竞态与防篡改）**：

1. **挂起原子提交**：进入 `WAITING_APPROVAL` 时，在同一短事务内完成：
   - 写入 `policy_check_log(decision='REQUIRE_APPROVAL')`；
   - 写入 `approval_request(status='PENDING', expires_at, tool_id, tool_code, input_schema_hash, arguments_snapshot, arguments_hash, resume_checkpoint_json)`；
   - 条件更新 `agent_task`：`RUNNING -> WAITING_APPROVAL`（`phase = NULL`）；
   - 写入持久事件 `APPROVAL_REQUIRED`（含 `approvalId`、`toolCode`、脱敏参数摘要、`expiresAt`）。
   - 事务提交后 `TaskRunner` 立即优雅退出当前执行线程，不占用线程池与并发许可。
2. **恢复与防重放**：
   - 审批接口 `POST /api/v1/approvals/{approvalId}/approve` 或 `/reject` 使用数据库条件更新 `approval_request`（`WHERE id = :id AND status = 'PENDING' AND expires_at > NOW()`）与 `agent_task`（`WHERE id = :taskId AND status = 'WAITING_APPROVAL'`）；
   - 同一审批请求重复点击 `approve` 幂等返回已决策结果，**绝不二次派发或二次执行写工具**；与 `cancel` / `expired` 并发时只有第一个条件更新生效；
   - `TaskRunner` 恢复执行时，从 `approval_request` 的不可变 `resume_checkpoint_json` + 既有 `agent_step` / 专项日志恢复状态，先校验当前 `tool_definition` 未被禁用/删除且 `input_schema_hash` 未漂移，再用冻结的 `arguments_snapshot` 和确定性幂等键 `taskId:stepId` 执行一次写工具。
3. **写工具结果未知保护**：
   - `IDEMPOTENT_WRITE` 工具在 `ToolRuntime` 超时/断连时，如果远端结果无法确认，记录 `OUTCOME_UNKNOWN`（或稳定未知错误码）且**禁止自动重试**，明确呈现在 Trace 与观察结果中，防止误报成功。
4. **拒绝后的闭环收敛**：
   - 审批人选择 `REJECT`（可附安全拒绝原因）后，任务恢复但**不调用该工具**，而是为该 `TOOL_CALL` step 写入 `REJECTED / TOOL_APPROVAL_REJECTED` 并向 `AgentEngine` 注入明确观察：“用户已拒绝执行工具 `X`，不得再次发起相同写操作，请基于已有只读证据生成最终说明”，让模型体面收敛；若模型顽固再次申请同一被拒动作，由 Engine 重复/被拒保护直接拦截或强制进入最终生成。

### 3.2 最小 `ToolPolicy` 规则集

V1.2 不建设复杂 DSL/可视化规则引擎，提供**确定性、可版本化、可审计**的内置策略规则（`policyVersion = 'tool-policy-v1'`）：

1. `RULE_NON_IDEMPOTENT_BLOCK`：`side_effect_class = 'NON_IDEMPOTENT_WRITE'` → `BLOCK`；
2. `RULE_CONFIRMATION_REQUIRED`：`requires_confirmation = true` 或 `side_effect_class = 'IDEMPOTENT_WRITE'` 或 `permission_level = 'HIGH'` → `REQUIRE_APPROVAL`；
3. `RULE_SENSITIVE_ARG_CHECK`：参数命中显式禁止的高危字段模式（如非法金额越界、未脱敏密钥字段注入）→ `BLOCK`；
4. 其余 `READ_ONLY` 低/中风险工具 → `ALLOW`。

每次策略评估无论结果如何，均写入 `policy_check_log`，与 `task_id`、`step_id` 强关联。

---

## 4. 数据模型演进规划（增量 Migration 草案）

> 在 V1.1 migration 之后以更高版本号增量演进，绝不回改历史 migration。

### 4.1 扩展 `tool_definition`

- 新增列 `side_effect_class VARCHAR(32) NOT NULL DEFAULT 'READ_ONLY'`（CHECK `IN ('READ_ONLY', 'IDEMPOTENT_WRITE', 'NON_IDEMPOTENT_WRITE')`）；
- Seed 一条演示写工具：`payment_issue_ticket_create`（`type='BUILTIN'`、`side_effect_class='IDEMPOTENT_WRITE'`、`requires_confirmation=TRUE`、`permission_level='HIGH'`、`status='ACTIVE'`）。

### 4.2 新增表：`demo_support_ticket`（演示写工具落地目标表）

- `id BIGINT PRIMARY KEY`
- `idempotency_key VARCHAR(128) NOT NULL UNIQUE`（格式 `task:{taskId}:step:{stepId}`，数据库级防重复建单）
- `user_id BIGINT NOT NULL`
- `task_id BIGINT NOT NULL REFERENCES agent_task(id)`
- `order_no VARCHAR(64) NOT NULL`
- `issue_type VARCHAR(64) NOT NULL`
- `summary VARCHAR(500) NOT NULL`
- `status VARCHAR(32) NOT NULL DEFAULT 'OPEN'`
- `created_at TIMESTAMPTZ NOT NULL`

### 4.3 新增表：`policy_check_log`

- `id BIGINT PRIMARY KEY`
- `task_id BIGINT NOT NULL`、`step_id BIGINT NOT NULL`（复合外键 `(step_id, task_id) REFERENCES agent_step(id, task_id)`）
- `tool_id BIGINT NOT NULL REFERENCES tool_definition(id)`、`tool_code VARCHAR(128) NOT NULL`
- `policy_version VARCHAR(64) NOT NULL`
- `decision VARCHAR(32) NOT NULL`（CHECK `IN ('ALLOW', 'ALLOW_WITH_WARNING', 'BLOCK', 'REQUIRE_APPROVAL')`）
- `policy_codes JSONB NOT NULL`（数组，如 `["RULE_CONFIRMATION_REQUIRED"]`）
- `safe_reason VARCHAR(500) NOT NULL`
- `input_fingerprint CHAR(64) NOT NULL`（canonical arguments SHA-256，不重复存敏感明文）
- `created_at TIMESTAMPTZ NOT NULL`

### 4.4 新增表：`approval_request`

- `id BIGINT PRIMARY KEY`
- `task_id BIGINT NOT NULL`、`step_id BIGINT NOT NULL`（复合外键 `(step_id, task_id) REFERENCES agent_step(id, task_id)`）
- `user_id BIGINT NOT NULL`（任务 owner）
- `tool_id BIGINT NOT NULL REFERENCES tool_definition(id)`
- `tool_code VARCHAR(128) NOT NULL`、`tool_name VARCHAR(128) NOT NULL`
- `side_effect_class VARCHAR(32) NOT NULL`
- `input_schema_hash CHAR(64) NOT NULL`
- `arguments_snapshot JSONB NOT NULL`（脱敏/有界冻结参数）
- `arguments_hash CHAR(64) NOT NULL`
- `policy_check_log_id BIGINT NOT NULL REFERENCES policy_check_log(id)`
- `status VARCHAR(32) NOT NULL`（CHECK `IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED')`）
- `decision_by BIGINT REFERENCES app_user(id)`
- `decision_comment VARCHAR(500)`
- `decided_at TIMESTAMPTZ`
- `expires_at TIMESTAMPTZ NOT NULL`
- `resume_checkpoint JSONB NOT NULL`（恢复执行所需的最小确定性检查点：已用预算计数、observations 摘要、挂起步骤引用）
- `created_at TIMESTAMPTZ NOT NULL`、`updated_at TIMESTAMPTZ NOT NULL`
- 唯一局部索引：`UNIQUE (task_id) WHERE status = 'PENDING'`（同一 task 最多一个待审批请求）。

### 4.5 扩展 `agent_task` 与 `agent_task_event` 约束

- 更新 `agent_task` 的 `ck_agent_task_status`、`ck_agent_task_status_shape`、`ck_agent_task_terminal_reason_mapping`：
  - `status` 新增 `'WAITING_APPROVAL'`（要求 `phase IS NULL AND termination_reason IS NULL AND started_at IS NOT NULL AND completed_at IS NULL`）；
  - `termination_reason` 新增 `'APPROVAL_EXPIRED'`（映射到 `TIMED_OUT`）；
  - 若与 V1.1 `conversation` 共存，活跃会话局部唯一索引覆盖 `status IN ('QUEUED', 'RUNNING', 'WAITING_APPROVAL')`。
- 持久事件新增语义类型：`APPROVAL_REQUIRED`、`APPROVAL_RESOLVED`（`APPROVED` / `REJECTED` / `EXPIRED`）。

---

## 5. 后端 API 规划草案

| 方法与路径 | 说明 |
| --- | --- |
| `GET /api/v1/approvals` | 查询当前用户待审批/历史审批列表（支持按 `status=PENDING` 筛选，分页） |
| `GET /api/v1/approvals/{approvalId}` | 查询单条审批详情（关联 `taskId`、工具名、风险等级、脱敏参数、`expiresAt`、审批状态） |
| `POST /api/v1/approvals/{approvalId}/approve` | 批准执行（可选 `{ "comment": "..." }`；幂等条件更新 + after-commit 重新投递任务恢复） |
| `POST /api/v1/approvals/{approvalId}/reject` | 拒绝执行（可选 `{ "comment": "..." }`；幂等条件更新 + 恢复任务以安全收敛回答） |
| `GET /api/v1/tasks/{taskId}` & `GET /api/v1/tasks/{taskId}/trace` | Task 详情新增可选 `pendingApproval` 摘要；Trace 新增 `policyChecks` 与 `approvals` 只读审计投影（Episode 同步兼容） |

**新增稳定错误码草案**：`TOOL_POLICY_BLOCKED`、`TOOL_APPROVAL_REJECTED`、`APPROVAL_NOT_FOUND`、`APPROVAL_ALREADY_DECIDED`、`APPROVAL_EXPIRED`。

---

## 6. 前端最小页面与交互规划

- **任务运行页（`/tasks/:taskId`）**：
  - `TaskStatus` 映射新增 `WAITING_APPROVAL`（文案：“等待人工确认”），SSE 收到 `APPROVAL_REQUIRED` 后展示清晰的**审批确认卡片**（工具名、副作用级别标签、脱敏参数 JSON、剩余过期时间倒计时、“批准执行”与“拒绝”按钮，防双击）；
  - 页面刷新后通过 `GET trace / task` 完整重建审批卡片；审批通过或拒绝后无缝继续订阅 SSE 直至终态。
- **待审批入口（导航角标或极简 `/approvals` 列表页）**：方便用户快速找回所有处于 `WAITING_APPROVAL` 的挂起任务并跳转处理。
- **Agent 配置页（`/agents/:agentId`）**：工具绑定列表明确标示 `只读` / `需人工确认（写操作）` 徽标，不误导用户把写工具当作静默只读工具。
- **Trace 页（`/tasks/:taskId/trace`）**：在 Tool Calls / Steps 面板展示对应的 `Policy Decision`、`policyCodes` 与审批人/审批时间/意见。

---

## 7. 分片施工路线（3 片）

### `V1.2-A`：副作用分级、最小 `ToolPolicy` 与 `policy_check_log`

- 扩展 `tool_definition.side_effect_class`、新增 `policy_check_log`、接入 `ToolPolicyEvaluator`（含 `BLOCK` / `ALLOW` / `ALLOW_WITH_WARNING`）与 Trace 只读投影；暂不激活 `WAITING_APPROVAL` 挂起。

### `V1.2-B`：`WAITING_APPROVAL` 持久状态机、审批 API、断点恢复与演示写工具

- 新增 `approval_request`、`demo_support_ticket`、更新 `agent_task` 状态约束与 V0.2-A 重启兼容（证明重启后 `WAITING_APPROVAL` 保持挂起）；实现挂起/恢复调度、幂等 approve/reject、过期定时收敛与 `payment_issue_ticket_create`；
- 重点验证并发审批与取消竞态、重复 approve 不二次建单、审批期间工具被禁用或 schema 变更被拒绝、跨重启恢复执行。

### `V1.2-C`：前端审批卡片、待审批列表与端到端验收

- 实现运行页审批卡片、刷新恢复、Trace 策略与审批展示；完成真实浏览器受控矩阵（批准、拒绝、过期、取消、重启保留）及真实模型端到端“诊断 → 申请建单 → 人工批准 → 落库单号 → 最终答复”闭环验收。

---

## 8. V1.2 明确不做（Stop-the-line 边界）

- 多级串行/会签审批流、组织架构角色树或自定义工作流引擎；
- 动态可视化规则脚本 / Groovy / SpEL 策略表达式；
- 不可逆非幂等外部写操作自动补偿（Saga 分布式事务平台）；
- 开放任意外部 MCP 写工具免审批执行。

---

## 9. V1.2 Release Gate（完成标准）

1. `ToolPolicy` 严格位于硬校验之后，任何策略都无法绕过 `ToolRuntime` 既有硬校验与 snapshot `inputSchemaHash`；
2. 挂起 `WAITING_APPROVAL` 立即释放执行线程与 V0.2-B 并发许可，且经历真实 JVM kill + 重启后任务仍保持可审批、可恢复；
3. `approve` / `reject` / `cancel` / `expire` 四向竞态严格单赢家，重复批准绝不导致写工具二次执行（`demo_support_ticket` 行数严格为 1）；
4. 真实浏览器 + 真实模型完成一次完整“查询证据 → 发起写工具 → 人工批准 → 落库 → 最终回答与 Trace/Episode 审计”端到端验证；
5. V0.1–V1.1 既有回归无退化。
