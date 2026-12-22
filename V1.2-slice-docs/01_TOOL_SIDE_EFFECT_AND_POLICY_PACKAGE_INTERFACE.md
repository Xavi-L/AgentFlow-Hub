# V1.2-A 施工契约：工具副作用分级、最小 `ToolPolicy` 与 `policy_check_log`

> 文档日期：2026-12-22。
> 审查基线：V1.1 基线 commit `1d7f71b`（tag `v1.1`）；已应用 Flyway migration `V1–V26` 保持严格不可变，本切片增量新增 `V27__add_tool_side_effect_class_and_policy_check_log.sql`。
> 状态：**V1.2-A 实现与验收已完成（单元测试 + 真实临时 PostgreSQL 18 集成验收全部通过；暂不激活 `WAITING_APPROVAL` 人工审批挂起）**。
> 契约来源：[V1.2 规划：写工具治理、最小 ToolPolicy 与人工审批（HITL）](../spec-docs/agentflow-hub-v1.2-tool-policy-and-hitl-plan.md)。

## 1. 目标与切片边界

- 1.1 纳入 V1.2-A：
  - 新增 `V27__add_tool_side_effect_class_and_policy_check_log.sql`：
    - 扩展 `tool_definition` 新增列 `side_effect_class VARCHAR(32) NOT NULL DEFAULT 'READ_ONLY'` 及 CHECK 约束 `IN ('READ_ONLY', 'IDEMPOTENT_WRITE', 'NON_IDEMPOTENT_WRITE')`；
    - 新增审计表 `policy_check_log`（含复合外键 `(step_id, task_id) -> agent_step(id, task_id)`、外键 `tool_id -> tool_definition(id)`、`decision CHECK IN ('ALLOW', 'ALLOW_WITH_WARNING', 'BLOCK', 'REQUIRE_APPROVAL')`、`policy_codes` 非空 JSONB 数组校验与 64 位小写十六进制 `input_fingerprint` SHA-256 校验）及 `task_id` / `step_id` 索引。
  - 新增 `ToolSideEffectClass` 枚举并贯通 `ToolDefinitionRow`、`ToolDefinitionMapper`、`ToolDefinition`、`ToolDefinitionService`、`ToolDefinitionResponse`、`BoundToolDefinitionRow`、`AgentToolBindingMapper`、`AgentTaskExecutionSnapshot.ToolSnapshot`（向后兼容历史无该字段的快照，默认回落 `READ_ONLY`）与 `AgentTaskSnapshotResolver`。
  - 新增 `com.agentflow.tool.policy` 包（`ToolPolicyDecision`、`ToolPolicyEvaluation`、`ToolPolicyEvaluator`、`PolicyCheckLogRecord`、`PolicyCheckLogMapper`、`PolicyCheckLogService`、`ToolPolicyBlockedException`、`ToolApprovalRequiredException`），实现确定性版本化策略 `tool-policy-v1`：
    1. `RULE_NON_IDEMPOTENT_BLOCK`：`NON_IDEMPOTENT_WRITE` → `BLOCK`；
    2. `RULE_SENSITIVE_ARG_CHECK`：敏感键名、凭据模式（`Bearer`、`sk-`、JWT、私钥头、`api_key=`/`password=` 等）或非法金额越界（`< 0` 或 `> 1,000,000`）→ `BLOCK`；
    3. `RULE_CONFIRMATION_REQUIRED`：`requires_confirmation = true` 或 `IDEMPOTENT_WRITE` 或 `permission_level = 'HIGH'` → `REQUIRE_APPROVAL`；
    4. `RULE_LARGE_ARGUMENTS_WARNING`：规范化参数 UTF-8 字节数超过 4096 字节的只读调用 → `ALLOW_WITH_WARNING`；
    5. 其余只读工具 → `ALLOW`（`RULE_READ_ONLY_ALLOW`）。
  - 在 `DefaultToolRuntime.executeTask` 与 `validateTaskSnapshot` 中接入 `ToolPolicyEvaluator` 与 `PolicyCheckLogService`：严格置于所有硬校验（工具激活状态、快照归属、handler/MCP 一致性、`inputSchemaHash`、`sideEffectClass`/`requiresConfirmation` 一致性与 JSON Schema 参数校验）**之后**、执行器分发**之前**；任何策略都无法放行硬校验失败的调用。
  - 扩展 `ErrorCode` 新增 `TOOL_POLICY_BLOCKED`（HTTP 403）。
  - 扩展 `TaskTraceView`、`PublicTaskTraceResponse`、`PublicTaskTraceProjector`、`TaskTraceQueryService`、`EpisodeInventoryMapper`、`TaskEpisodeQueryService` 与 `TaskRecoveryMapper`，实现 `policyChecks` 只读 Trace 投影与 `COMPLETE` Episode 完整性校验兼容。
- 1.2 明确不纳入 V1.2-A：
  - `WAITING_APPROVAL` 任务挂起状态机、`approval_request` 表、审批 REST API 与断点恢复（归属 V1.2-B）；
  - 演示写工具 `payment_issue_ticket_create` 与 `demo_support_ticket` 表（归属 V1.2-B）；
  - 前端审批卡片与 Trace Policy/Approval 界面改造（归属 V1.2-C）；
  - 动态脚本策略引擎或修改历史迁移 `V1–V26`。

## 2. 核心安全与审计契约

- 2.1 **硬校验绝对优先于策略评估**：
  - 缺少必填参数、类型错误、快照缺失或 `inputSchemaHash` 漂移时，`DefaultToolRuntime` 直接记录 `tool_call_log(REJECTED)` 并抛出硬校验异常，不会进入 `ToolPolicyEvaluator`，也不会产生 `policy_check_log` 记录。
- 2.2 **敏感参数零明文落盘**：
  - `policy_check_log` 仅保存规范化参数的 SHA-256 摘要 `input_fingerprint` 与固定安全文案 `safe_reason`，不复制敏感参数明文；`RULE_SENSITIVE_ARG_CHECK` 优先级高于 `RULE_CONFIRMATION_REQUIRED`，防止携带泄漏凭据或越界金额的写操作进入审批流程。
- 2.3 **未激活审批前的安全闭合**：
  - 在 V1.2-A 中，即使策略返回 `REQUIRE_APPROVAL`，`DefaultToolRuntime` 仍会持久化 `policy_check_log(decision='REQUIRE_APPROVAL')` 并阻断执行（抛出 `TOOL_POLICY_BLOCKED`），绝不静默放行执行器。

## 3. 验收结果与证据分层

- 3.1 单元测试：
  - 后端全量默认单测（含新增 `ToolPolicyEvaluatorTest` 5/5 与更新后的 `ToolControllerTest` 7/7）：非回环单测全部通过，回环 `SpringAiOpenAiCompatibleLlmGatewayHttpTest` 16/16 独立复验通过，0 失败。
- 3.2 真实临时 PostgreSQL 18 集成验收：
  - `bash scripts/v12a-tool-policy-acceptance.sh`（证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v12a-policy.txpIT3`）：**62/62 通过**（含 `V12AToolPolicyPostgresIntegrationTest` **3/3**），在真实 PG18 + Flyway `V1–V27` 下验证：
    - `V27` 迁移与 CHECK 约束（非法 `side_effect_class` 触发 `DataIntegrityViolationException`）；
    - `order_query` 正常执行写入 `policy_check_log(ALLOW, ["RULE_READ_ONLY_ALLOW"])`，公开 Trace 投影 `policyChecks` 与快照 `sideEffectClass=READ_ONLY`，Episode `status=COMPLETE` 且 `counts.policyChecks=1`；
    - 注入 `sk-...` 凭据参数通过 Schema 字符串校验后被 `ToolPolicyEvaluator` 阻断（`BLOCK / RULE_SENSITIVE_ARG_CHECK`），`safeReason` 不含泄漏密文，`tool_call_log` 记为 `REJECTED:TOOL_POLICY_BLOCKED`，任务以 `TOOL_POLICY_BLOCKED` 终结且 Episode 完整；
    - 缺失参数（`TOOL_ARGUMENT_INVALID`）与篡改 `inputSchemaHash`（`TOOL_SNAPSHOT_MISMATCH`）均在硬校验拦截，产生 `0` 条 `policy_check_log`；`NON_IDEMPOTENT_WRITE` 被策略阻断并写入 `BLOCK:RULE_NON_IDEMPOTENT_BLOCK`。
- 3.3 不可从本切片证据推出的结论：
  - 本切片仅覆盖单元测试与受控 LLM/向量的真实 PostgreSQL 18 验收，尚未调用真实外部模型，也尚未实现人工审批挂起/恢复与写工具执行（归属 V1.2-B/C）。

## 4. 面试问题与回答

- **问题 1：为什么 `ToolPolicyEvaluator` 必须放在 `ToolRuntime` 硬校验之后、执行器之前，而不是放在 `AgentEngine` 决策解析之后直接拦？**
  - **回答**：把策略评估固定在 `DefaultToolRuntime.executeTask` 的硬校验之后、执行器分发之前，建立单一不可绕过门禁。第一，参数 Schema 校验、工具存在性/启用态和快照 `inputSchemaHash` 属于硬契约，绝不能被任何策略规则“放行”或跳过；第二，先过硬校验再跑策略，可以避免非法参数或漂移工具污染 `policy_check_log`（已在 `V12AToolPolicyPostgresIntegrationTest` 中断言缺参和篡改 `inputSchemaHash` 产生 0 条策略日志）；第三，所有 BUILTIN 与 MCP 工具共用同一 `ToolRuntime` 入口，不存在策略旁路。
- **问题 2：`policy_check_log` 为什么只存 `input_fingerprint`（SHA-256）而不把工具参数原文再存一份？**
  - **回答**：一方面，`RULE_SENSITIVE_ARG_CHECK` 专门用于拦截携带凭据或高危字段的参数，如果 `policy_check_log` 原样复制参数明文，就会把被拦截的密文二次落盘造成泄漏；另一方面，完整脱敏参数已有 `tool_call_log.arguments`（以及 V1.2-B 的 `approval_request.arguments_snapshot`）承接，`policy_check_log` 通过 `ConfigCanonicalJson.sha256` 保存确定性指纹即可实现跨表关联与篡改比对，同时保证 `safe_reason` 与日志零密文泄漏。
- **问题 3：规则优先级为什么把 `RULE_SENSITIVE_ARG_CHECK` 排在 `RULE_CONFIRMATION_REQUIRED` 之前？**
  - **回答**：写操作工具通常同时命中 `IDEMPOTENT_WRITE` / `requires_confirmation=true`。如果先命中 `REQUIRE_APPROVAL`，就会把包含非法越界金额（如负数或超过 `1,000,000`）或密钥注入参数的调用推进人工审批队列，增大审批人误点风险并把敏感文本暴露到审批卡片。按 `BLOCK`（非幂等写 + 敏感/越界参数）严格优先于 `REQUIRE_APPROVAL`，确保高危违规调用直接硬阻断。
- **问题 4：新增 `side_effect_class` 和 `policyChecks` 后，如何保证历史任务快照与 V0.3 Episode 完整性不退化？**
  - **回答**：`ToolSnapshot` 新增的 `sideEffectClass`、`requiresConfirmation`、`permissionLevel` 均采用 `@JsonInclude(NON_NULL)` 并提供默认值回落（`effectiveSideEffectClass()` 默认 `READ_ONLY`），保证反序列化历史 V0.1–V1.1 快照无破坏；同时同步扩展了 `PublicTaskTraceProjector`、`EpisodeInventoryMapper`（增加 `policyChecks` 计数与字节预算统计）和 `TaskEpisodeQueryService.completeness`，确保开启策略审计后所有终态任务的 Episode 仍通过 `UNPROJECTED_RECORDS` 检查并保持 `COMPLETE`。
