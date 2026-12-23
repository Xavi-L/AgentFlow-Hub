# V1.2-B 施工契约：`WAITING_APPROVAL` 状态机、审批 API、断点恢复与幂等写工具

> 文档日期：2026-12-24。
> 审查基线：V1.2-A commit `fb0cfe3`；已应用 Flyway migration `V1–V27` 保持严格不可变，本切片增量新增 `V28__create_approval_request_and_demo_support_ticket.sql`。
> 状态：**V1.2-B 实现与验收已完成（全量单元测试 + 真实临时 PostgreSQL 18 集成验收 + 真实 JVM `kill -9` 重启恢复验收全部通过）**。
> 契约来源：[V1.2 规划：写工具治理、最小 ToolPolicy 与人工审批（HITL）](../spec-docs/agentflow-hub-v1.2-tool-policy-and-hitl-plan.md)。

## 1. 目标与切片边界

- 1.1 纳入 V1.2-B：
  - 新增 `V28__create_approval_request_and_demo_support_ticket.sql`：
    - 种子化内置幂等写工具 `payment_issue_ticket_create`（`id = 300000000000000001`、`side_effect_class = 'IDEMPOTENT_WRITE'`、`requires_confirmation = TRUE`、`retry_count = 0`、`permission_level = 'HIGH'`）；
    - 新建受控演示写目标表 `demo_support_ticket`（`idempotency_key` 唯一约束 + 外键 `user_id`、`task_id`、`approval_request_id`）；
    - 新建持久化审批表 `approval_request`（状态约束 `PENDING / APPROVED / REJECTED / EXPIRED / CANCELLED`、部分唯一索引 `uk_approval_request_task_pending` 保障单任务至多一条 `PENDING` 审批、`resume_consumed_at` 保障单次审批至多驱动一次恢复执行）；
    - 扩展 `agent_task` 状态与终结原因约束（新增 `WAITING_APPROVAL`、`APPROVAL_EXPIRED`，允许恢复后 `QUEUED` 保留首次 `started_at`，扩展会话单活唯一索引 `uk_agent_task_conversation_active` 覆盖 `WAITING_APPROVAL`）；
    - 扩展 `agent_task_event` CHECK 约束，新增 `APPROVAL_REQUIRED` 与 `APPROVAL_RESOLVED`。
  - 新增演示工单模块 `com.agentflow.demo`（`DemoSupportTicket`、`DemoSupportTicketMapper`、`DemoSupportTicketService`、`DemoSupportTicketResponse`）与 `PaymentIssueTicketCreateToolHandler`：基于 `task:{taskId}:step:{stepId}` 幂等键执行 `INSERT ... ON CONFLICT (idempotency_key) DO NOTHING`，冲突时回查原工单并标记 `reusedExisting = true`，绝不产生重复写入。
  - 新增 `com.agentflow.agent.approval` 模块：
    - `ApprovalController`：`GET /api/v1/approvals`（支持 `status` 过滤与分页，普通用户仅看本人、ADMIN 可看全量）、`GET /api/v1/approvals/{approvalId}`（越权统一 404 `APPROVAL_NOT_FOUND` 防止枚举）、`POST /api/v1/approvals/{approvalId}/approve`、`POST /api/v1/approvals/{approvalId}/reject`（反序列化器 `ApprovalDecisionRequestDeserializer` 仅允许可选 `comment`，拒绝未知字段与超长/含 NUL 字符串）；
    - `ApprovalTransactionService` 与 `ApprovalService`：统一锁序（所有四方竞争路径均先 `SELECT ... FOR UPDATE agent_task`，再 `SELECT ... FOR UPDATE approval_request`），实现挂起原子提交、同态决策幂等、异态决策 409 `APPROVAL_ALREADY_DECIDED`、过期惰性提交先落库再返 409 `APPROVAL_EXPIRED`、与 `AfterCommitTaskDispatchCoordinator.dispatchCommitted` 解耦投递（消除循环依赖）；
    - `ApprovalExpirationSweeper`：通过 `@EnableScheduling` 定时批量扫描过期 `PENDING` 审批并原子推进 `approval_request -> EXPIRED`、关闭挂起步骤、推进 `agent_task -> TIMED_OUT / APPROVAL_EXPIRED` 并落盘 `APPROVAL_RESOLVED` + `TASK_TIMED_OUT`。
  - 扩展执行引擎、任务生命周期与重启恢复：
    - `DefaultToolRuntime` 与 `TaskSnapshotAgentExecutor`：命中 `REQUIRE_APPROVAL` 且处于可挂起任务上下文时抛出 `ToolApprovalRequiredException` 触发原子挂起并释放 worker 线程；审批批准恢复时通过 `ApprovalExecutionGrant` 复检激活态、快照 `inputSchemaHash` 与 `argumentsHash` 后执行写工具，且写工具超时/中断一律映射 `OUTCOME_UNKNOWN`（`ErrorCode.TOOL_OUTCOME_UNKNOWN`）且绝不自动重试；
    - 审批拒绝恢复时记录 `tool_call_log(REJECTED, TOOL_APPROVAL_REJECTED)` 并关闭挂起步骤，注入结构化 `TOOL_APPROVAL_REJECTED` 观察与拒绝规则提示词；若模型顽固再次请求同一被拒写动作，引擎拦截二次审批创建并强制进入最终回答收敛；
    - 期限分离：挂起时将剩余执行时间 `remainingExecutionMs` 写入 `resume_checkpoint`，人工等待窗口受 `approval_request.expires_at` 独立约束，恢复后按 `remainingExecutionMs` 重新计算执行截止时间；
    - `AgentTaskLifecycleTransactionService` 与 `AgentStepMapper`：在 `WAITING_APPROVAL` 取消、以及“刚恢复到 `QUEUED` 但尚未被 worker 领走时遭遇取消或派发拒绝”的竞态下，均原子关闭未完成的挂起步骤，保证终态 Episode 无悬空 `RUNNING` 步骤；
    - V0.2-A 重启兼容：`TaskRecoveryMapper` 仅回收 `QUEUED / RUNNING`，`WAITING_APPROVAL` 在 `CONTROLLED_SINGLE_HOST` 重启恢复中完全原样保留；`TaskRecoveryTransactionService` 区分 `started_at == null` 与恢复后 `QUEUED`，防止误报 `QUEUED_HAS_EXECUTION_EVIDENCE`。
    - 扩展 `AgentTaskResponse`（内嵌 `pendingApproval`）、`SafeTaskEventProjector`（`APPROVAL_REQUIRED` / `APPROVAL_RESOLVED` 字段白名单投影）、`PublicTaskTraceResponse` / `PublicTaskTraceProjector` / `TaskEpisodeQueryService`（新增 `approvals` 公开投影并剥离内部 `resume_checkpoint`）。
- 1.2 明确不纳入 V1.2-B：
  - 前端审批卡片、`/approvals` 列表页、顶部导航待审批徽标与 Trace Policy/Approval 界面展示（归属 V1.2-C）；
  - 真实外部模型 + 真实浏览器的端到端审批流验证（归属 V1.2-C）；
  - 多级审批流、外部写型 MCP 工具开放或任意自定义写工具开放。

## 2. 公开接口与安全契约

- `GET /api/v1/approvals?status=PENDING&page=1&pageSize=20`：分页查询审批单；不暴露 `resume_checkpoint`、`input_schema_hash`、`resume_consumed_at` 等内部恢复字段。
- `GET /api/v1/approvals/{approvalId}`：查看单条审批单；非 owner 且非 ADMIN 返回 HTTP 404 `APPROVAL_NOT_FOUND`。
- `POST /api/v1/approvals/{approvalId}/approve` & `/reject`：可选 body `{"comment":"..."}`（最多 500 字符，脱敏后落库）；
  - `PENDING -> APPROVED / REJECTED`：原子推进任务回 `QUEUED` 并追加 `APPROVAL_RESOLVED`，事务提交后重新入队；
  - 同态重复调用（如连点两次 approve）：HTTP 200 幂等返回原决策，不重复入队、不覆盖原备注；
  - 异态冲突（如已批准再拒绝、已取消再批准）：HTTP 409 `APPROVAL_ALREADY_DECIDED`；
  - 已超期（含未等后台 sweeper 扫描到的惰性超期）：先独立事务提交 `EXPIRED + TIMED_OUT(APPROVAL_EXPIRED)`，再返回 HTTP 409 `APPROVAL_EXPIRED`。
- `GET /api/v1/tasks/{taskId}` 与 `GET /api/v1/tasks/{taskId}/trace`：任务处于 `WAITING_APPROVAL` 时返回脱敏 `pendingApproval`；Trace 返回完整 `policyChecks` 与 `approvals` 列表（不包含 `resumeCheckpoint`）。

## 3. 验收结果与证据分层

- 3.1 单元测试：
  - 后端非回环全量单元测试（含新增 `ApprovalControllerTest` 2/2、`PaymentIssueTicketCreateToolHandlerTest` 1/1、扩展的 `SafeTaskEventProjectorTest` 16/16 与 `TaskScopedToolRuntimeTest` 写工具挂起与超时 `OUTCOME_UNKNOWN` 单测）：**1,117 通过，0 失败，0 错误**（115 个 PG 集成测试默认跳过）；
  - 回环 HTTP 单测 `SpringAiOpenAiCompatibleLlmGatewayHttpTest`：**16/16 通过**。
- 3.2 真实临时 PostgreSQL 18 集成验收 + 真实 JVM `kill -9` 重启验收：
  - `bash scripts/v12b-approval-acceptance.sh`（证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v12b-approval.9RtRhn`）：
    - `[1/2]` PG18 + Flyway `V1–V28` 集成测试 **16/16 通过**（含 `V12BApprovalPostgresIntegrationTest` **5/5** 与 `V12AToolPolicyPostgresIntegrationTest` **3/3**）：
      1. 挂起 → 跨用户 404 防枚举 / ADMIN 可读且无 `resumeCheckpoint` → 重复 approve 幂等 + 异态 reject 409 → 单工单幂等落库（`task:{taskId}:step:{stepId}`）→ `policyChecks(2)` + `approvals(1)` + `COMPLETE` Episode；
      2. 拒绝审批 + 顽固模型重复调用同一写工具 → 拦截二次审批创建、强制生成最终回答、0 工单落库、`tool_call_log = REJECTED:TOOL_APPROVAL_REJECTED`、`COMPLETE` Episode；
      3. 四方并发竞态（双 approve + reject + task cancel 同屏障起跑）→ 严格单一胜者、至多 1 张工单、无死锁、无残留 `RUNNING` 步骤、`COMPLETE` Episode；
      4. 会话单活锁在 `WAITING_APPROVAL` 期间阻断同会话第 2 轮（409 `CONVERSATION_TASK_IN_PROGRESS`）+ 后台 sweeper 与惰性过期双重收口至 `TIMED_OUT / APPROVAL_EXPIRED`；
      5. 审批等待期间工具被禁用 → 恢复执行在 `ToolRuntime` 实时复检失败（`TOOL_NOT_FOUND`）、0 工单落库。
    - `[2/2]` 真实双 JVM 进程 `kill -9` + `CONTROLLED_SINGLE_HOST` 重启验收：JVM #1 将任务挂起至 `WAITING_APPROVAL` → `kill -9` 强杀 JVM #1 → JVM #2 以 `CONTROLLED_SINGLE_HOST` 启动并完成恢复检查 → 任务仍稳态保持 `WAITING_APPROVAL` → 重复 approve 幂等恢复 → 成功创建 1 张 `demo_support_ticket` 且 Episode 为 `COMPLETE`。
- 3.3 不可从本切片证据推出的结论：
  - 本切片仅覆盖后端单测、受控 LLM/向量的真实 PostgreSQL 18 集成测试与真实双 JVM 重启测试；尚未验证前端审批交互和真实外部大模型（`glm-5.2`）端到端调用（归属 V1.2-C）。

## 4. 面试问题与回答

- **问题 1：为什么审批等待（`WAITING_APPROVAL`）不能在执行线程池里 `sleep` 或 `CountDownLatch.await`，而要拆成持久化断点挂起 + 恢复重入队？**
  - **回答**：人工审批可能耗时数分钟甚至更久，如果在 `BoundedTaskDispatcher` 的有限执行线程里阻塞等待，少量待审批任务就会把 worker 池耗尽造成级联雪崩，而且进程重启后内存态直接丢失。V1.2-B 在 `TaskSnapshotAgentExecutor` 捕获 `ToolApprovalRequiredException` 后，把剩余执行预算（`remainingExecutionMs`）、已消耗轮次/工具数/Token、历史 observations 与已拒动作集合序列化为 `ApprovalResumeCheckpoint` 存入 `approval_request.resume_checkpoint`，原事务内将任务切为 `WAITING_APPROVAL` 后立即退出 worker 线程；批准或拒绝时再原子把任务推进回 `QUEUED` 并投递执行。这一机制已通过真实 `kill -9` + 重启验收，证明审批态不依赖 JVM 内存。
- **问题 2：面对“并发双 approve + reject + task cancel + 过期扫描”四方竞态，如何同时保证不死锁、不重复执行写工具、且终态审计不残留脏步骤？**
  - **回答**：第一，统一锁序：`ApprovalTransactionService` 中所有状态推进（挂起、审批决策、取消等待审批、过期收口）均严格按“先锁 `agent_task`（`SELECT ... FOR UPDATE`）、再锁 `approval_request`”的顺序加锁，消除 PostgreSQL 交叉锁死锁；第二，幂等与单次消费：同态重复决策直接返回 200 且 `shouldDispatch=false` 不重复入队，`approval_request.resume_consumed_at` 保证审批结果至多被恢复逻辑认领一次，`demo_support_ticket.idempotency_key = task:{taskId}:step:{stepId}` 唯一索引兜底数据库层绝不双写；第三，我们在 4 线程 `CyclicBarrier` 竞态压测中实测发现了“approve 刚把任务推回 `QUEUED`、尚未被 worker 领走时被并发 cancel 命中，导致挂起的 `TOOL_CALL` 步骤残留 `RUNNING` 使 Episode 变为 `PARTIAL`”的边界问题，随后在 `AgentTaskLifecycleTransactionService.requestCancellation` 和 `markDispatchRejected` 中补充了 `closeSuspendedStepsOnQueuedTermination`，确保任意竞态路径收口后均为 `COMPLETE` Episode。
- **问题 3：如果人工拒绝了写工具调用，但模型下一轮“不听话”继续请求同一个写工具怎么办？**
  - **回答**：我们做了两层收敛保护。首先在恢复阶段把带有审批意见的结构化 `TOOL_APPROVAL_REJECTED` 观察以及 `APPROVAL_REJECTION_RULES` 约束注入决策上下文，明确要求模型不得再次调用该写操作、应基于已有只读证据收尾；其次在引擎侧维护 `rejectedActionKeys`（并持久化在 `resume_checkpoint` 中），若模型依然发起同一 `toolCode + canonical arguments` 的调用，`TaskSnapshotAgentExecutor` 会直接拦截而不创建第二条 `approval_request`，抛出 `ForceFinalAnswerSignal` 强制跳出决策循环进入最终回答阶段（已在 `V12BApprovalPostgresIntegrationTest.shouldConvergeCleanlyOnRejectionEvenWhenModelStubbornlyRetriesWriteTool` 中验证仅 1 条审批单、0 张工单、任务 `COMPLETED`）。
- **问题 4：写工具在审批通过后如果发生超时或线程中断，为什么标记为 `OUTCOME_UNKNOWN` 且不允许自动重试？**
  - **回答**：写操作一旦发出，超时或中断只说明调用方没收到明确响应，并不代表远端/数据库没有落盘。对写工具做自动重试可能造成二次副作用或放大异常。因此 `DefaultToolRuntime` 对 `IDEMPOTENT_WRITE` 强制 `retry_count = 0`，并在超时或中断路径把错误码显式映射为 `OUTCOME_UNKNOWN`（`ErrorCode.TOOL_OUTCOME_UNKNOWN`），记录到 `tool_call_log` 与 Trace 中供人工核查，而不是伪装成确定的失败或悄悄重发（已在 `TaskScopedToolRuntimeTest` 中覆盖单测）。
- **问题 5：如果管理员在审批等待期间停用了某个写工具，用户稍后点“批准执行”会发生什么？**
  - **回答**：审批通过只代表“人工授权了这次快照动作”，绝不跳过执行期的安全门禁。任务恢复进入 `DefaultToolRuntime.executeTask` 时，仍会先做实时硬校验（检查 `tool_definition` 当前仍为 `ACTIVE` 且未删除、快照 `inputSchemaHash` 一致、且审批授权的 `argumentsHash` 与待执行参数逐字节一致），全部通过后才放行写工具。若等待期间工具已被禁用，执行会在落库前直接拦截并返回 `TOOL_NOT_FOUND`，保证 0 条工单被创建（已在 `V12BApprovalPostgresIntegrationTest` 中实测通过）。
