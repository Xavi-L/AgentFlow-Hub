# V1.1-A 施工契约：Native Tool Calling 决策适配与 V0.3 评测 A/B 验证

> 文档日期：2026-12-22。
> 审查基线：V1.0 基线 commit `d8440c8`（tag `v1.0`）；已应用 Flyway migration `V1–V24` 保持不可变，本切片增量新增 `V25__add_agent_decision_protocol_mode.sql`。
> 状态：**V1.1-A 实现与验收已完成（单元测试 + 真实临时 PostgreSQL 18 + 真实回环 HTTP/MCP + 真实 `glm-5.2` 混合编排 + V0.3 Evaluation CLI 12 例 A/B 对比均已执行并留存证据）**；不含 V1.1-B（轻量多轮 `conversation` 上下文与运行页会话栏）。
> 契约来源：[V1.1 规划：Native Tool Calling 与轻量多轮对话](../spec-docs/agentflow-hub-v1.1-decision-and-conversation-plan.md)。

## 1. 目标与切片边界

- 1.1 纳入 V1.1-A：
  - 新增 `V25__add_agent_decision_protocol_mode.sql`，在 `agent_app` 新增可空列 `decision_protocol_mode VARCHAR(32)`（`CHECK IN ('STRICT_JSON', 'NATIVE_TOOL_CALL')`，`NULL` 表示继承部署默认 `STRICT_JSON`）。
  - 扩展 `ErrorCode` 新增 `DECISION_PROTOCOL_UNSUPPORTED`（HTTP 400）；扩展 `AgentExecutionPolicyProperties`（`nativeToolCallingModels` 白名单）、`TaskExecutionProperties`（`decisionProtocolMode` 默认 `STRICT_JSON`）、`AgentExecutionOptionsResponse`、`ResolvedAgentExecutionSettings` 与 `AgentExecutionSettingsPolicy`。
  - 扩展 `AgentApp`、`AgentAppMapper`、`AgentAppService`、创建/更新/详情 DTO 及 `AgentConfiguration.Overrides`（`decisionProtocolMode == null` 时按 `@JsonInclude(NON_NULL)` 省略以保持历史 5 字段 `configHash` 完全不变；显式设置时进入规范化哈希与 `AgentTaskExecutionSnapshot`）。
  - 扩展 `LlmGateway` 新增 `chatWithTools(LlmToolChatRequest)` 与 DTO（`LlmToolDefinition`、`LlmToolCall`、`LlmToolChatRequest`、`LlmToolChatResult`）；在 `SpringAiOpenAiCompatibleLlmGateway` 实现 OpenAI-compatible `tools[]`、`tool_choice="auto"`、`parallel_tool_calls=false`，并始终强制 `internalToolExecutionEnabled(false)`、不注册任何 Spring AI `ToolCallback`。
  - 新增 `NativeToolCallDecisionAdapter`：将冻结快照工具（`BUILTIN` + `MCP`）安全投影为无凭据/无 `config` 的函数定义；将模型原生响应归一化为平台唯一 `AgentDecision`（单工具 `ToolCallDecision` 或无工具 `FinalAnswerDecision`），对多工具并发返回、未绑定工具、非对象/重复键/畸形参数统一拒绝为 `AGENT_INVALID_DECISION`；文本结束仍强制进入独立 `LLM_FINAL_GENERATION` 执行引用白名单校验。
  - 扩展 `TaskPromptBuilder.nativeDecision(...)`、`TaskSnapshotAgentExecutor`、`TracePayloadSanitizer` 与 `PublicTaskTraceProjector`，记录并安全投影 `decisionProtocolMode`、`parallelToolCalls=false`、脱敏 `tools[]` 与标准化 `toolCalls` 摘要（不含隐藏思维链）。
  - 前端改造 `AgentConfigurationForm.vue`、`agent-api.ts`（按能力白名单开放/置灰“原生 Tool Calling”）与 `TracePage.vue`（Overview 展示冻结决策协议模式）。
  - 新增受控验收 `scripts/v11a-native-tool-calling-acceptance.sh`、真实混合编排验收 `scripts/v11a-real-provider-acceptance.sh` 与 V0.3 Evaluation CLI 12 例 A/B 验收 `scripts/v11a-eval-ab-acceptance.sh`。
- 1.2 明确不纳入 V1.1-A：
  - V1.1-B：多轮 `agent_conversation` 表、串行并发约束、滑动窗口历史快照、会话 API 与前端运行页会话栏。
  - Stop-the-line：Spring AI 自动工具执行、单决策步并行多工具（`parallel_tool_calls=true`）、写操作工具、人工审批、Query Rewrite 或修改 `V1–V24` migration。

## 2. 决策协议与安全契约

- 2.1 能力白名单门禁：
  - 仅当 `agentflow.agent.execution-policy.native-tool-calling-models` 精确包含目标 `modelName` 时，`GET /api/v1/agents/execution-options` 返回 `capabilities.nativeToolCalling = true`，且允许保存或执行 `decisionProtocolMode = NATIVE_TOOL_CALL`；否则返回 `400 DECISION_PROTOCOL_UNSUPPORTED`。
  - 若部署默认配置为 `NATIVE_TOOL_CALL` 但模型不在白名单内，自动回落到 `STRICT_JSON` 并标注来源 `DEPLOYMENT_DEFAULT_FALLBACK`。
- 2.2 禁止旁路执行与单工具约束：
  - `SpringAiOpenAiCompatibleLlmGateway.chatWithTools` 显式设置 `internalToolExecutionEnabled(false)`、空 `toolCallbacks`、`parallelToolCalls(false)`，不附带 `response_format` / `response_schema`。
  - 当绑定的工具列表为空时省略请求中的 `tools` 字段，避免 OpenAI-compatible 服务端拒绝空 `tools: []`。
  - 即使远端模型忽略 `parallel_tool_calls=false` 返回多个 `tool_calls`，`NativeToolCallDecisionAdapter` 仍以 `AGENT_INVALID_DECISION` 拒绝，绝不绕过单 `LLM_DECISION` → 单 `TOOL_CALL` 预算与重复检测契约。
- 2.3 独立最终生成与完整审计：
  - `NATIVE_TOOL_CALL` 收到无工具调用的正常文本时，清理 `<think>/<reasoning>/<analysis>` 标签后截断为 `answerPlan` 并映射为 `FinalAnswerDecision`，仍由 `TaskSnapshotAgentExecutor` 统一进入独立 `LLM_FINAL_GENERATION`，执行 `[S数字]` 引用白名单校验。
  - `TracePayloadSanitizer` 与 `PublicTaskTraceProjector` 对 `llm_call_log.request_snapshot` 新增严格白名单字段：`decisionProtocolMode`（`STRICT_JSON` | `NATIVE_TOOL_CALL`）、`parallelToolCalls`（必须 `false`）、`tools[]`（仅允许 `name` / `description` / `inputSchema`），禁止与 `responseFormat`/`responseSchema` 混用。

## 3. 验收结果与证据分层

- 3.1 单元测试与离线构建：
  - 后端重点测试（10 类含 `NativeToolCallDecisionAdapterTest`、`SpringAiOpenAiCompatibleLlmGatewayTest`、`AgentExecutionSettingsPolicyTest`、`AgentConfigurationTest`、`TaskSnapshotAgentExecutorTest`、`TracePayloadSanitizerTest`、`PublicTaskTraceProjectorTest`、`AgentAppMapperTest`、`AgentAppServiceTest`、`AgentAppControllerTest`）：**171/171 通过**。
  - 前端单测与生产构建（`npm --prefix frontend test && npm --prefix frontend run build`）：**12 文件 148/148 通过**，`vue-tsc`/Vite 构建通过（2.08s）。
- 3.2 真实临时 PostgreSQL 18 + 真实回环 HTTP / `demo-mcp-server`：
  - `bash scripts/v11a-native-tool-calling-acceptance.sh`（证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v11a-native.rV2DDe`）：**19/19 通过**（`SpringAiOpenAiCompatibleLlmGatewayHttpTest` **16/16** + `V11ANativeToolCallingPostgresIntegrationTest` **3/3**），覆盖 Flyway `V1–V25`、能力门禁 `400 DECISION_PROTOCOL_UNSUPPORTED`、配置版本双模式切换、`BUILTIN + MCP` 原生混合执行、并行多调用/未绑定工具/重复循环拒绝与 `COMPLETE` Episode。
- 3.3 真实外部服务 `NATIVE_TOOL_CALL` 混合编排 E2E：
  - `python3 scripts/evaluation-with-ide-env.py --target v11a`（证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v11a-real.wQM6NX`）：生产构建直连真实智谱 `glm-5.2` + DashScope `text-embedding-v4` + 本机 Qdrant + 临时 PG18 + 关闭故障控制的回环 `demo-mcp-server`，**10/10 一次通过**，自动重试 0。
  - 任务 `2135373739084636162` 为 `COMPLETED/ANSWERED`，4 次原生决策 + 1 次独立最终生成（10,152 `EXACT` tokens），`order_query`（`BUILTIN`）、`payment_log_query`（`BUILTIN`）、`mcp__demo_pay__payment_channel_status_query`（`MCP`）全部 `SUCCESS`（`retryCount=0`），`[S1]` 引用对齐 generation 0，`Episode` `COMPLETE`，零凭据/URL 泄漏。
- 3.4 V0.3 Evaluation CLI 固定 12 例 A/B 对比（`eval/payment-diagnosis-v1`）：
  - `python3 scripts/evaluation-with-ide-env.py --target v11a-eval-ab`（证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v11a-eval-ab.qTjZtU`；结构化摘要见 [V1.1-A-20261222.json](./evidence/V1.1-A-20261222.json)）。
  - 同库、同 Qdrant 语料、同编译产物、同协议中立 `systemPrompt`，仅变更 `configuration.executionSettings.decisionProtocolMode`（`STRICT_JSON` vs `NATIVE_TOOL_CALL`）：
    - **Run A (`STRICT_JSON`)**：12/12 终态（11 `COMPLETED` + 1 预期 `FAILED/COMMON_NOT_FOUND`），`Expected behavior pass rate = 2/12`，`Behavior coverage = 11/12`，`Quality coverage = 0/11`（`NOT_EVALUATED`），`Hit@K = 1.0`，`MRR@K = 0.8194`，`EXACT` 用量 39,473 tokens。
    - **Run B (`NATIVE_TOOL_CALL`)**：12/12 终态（11 `COMPLETED` + 1 预期 `FAILED/COMMON_NOT_FOUND`），`Expected behavior pass rate = 3/12`，`Behavior coverage = 12/12`，`Quality coverage = 0/11`（`NOT_EVALUATED`），`Hit@K = 1.0`，`MRR@K = 0.8194`，`EXACT` 用量 44,770 tokens。
    - **`evaluation.py compare` 结果**：`actualDifferences` 仅包含 `configuration.executionSettings.decisionProtocolMode`（`unexpectedDifferences = []`）；严格遵守 B 比较门禁，由于四维人工质量判定尚未录入，输出 `comparability = NOT_COMPARABLE`、`conclusion = NO_QUALITY_IMPROVEMENT_CONCLUSION`（未伪造人工结论、未跳过门禁）。
- 3.5 不可从本切片证据推出的结论：
  - 单次 12 例 A/B 观测且人工质量未评，不能得出“原生 Tool Calling 统计稳定优于严格 JSON”的因果或泛化结论；
  - 本切片尚未包含多轮对话（V1.1-B）或写工具审批（V1.2）。

## 4. 面试问题与回答

- **问题 1：为什么在接入 Spring AI 原生 Tool Calling 时要显式关闭 `internalToolExecutionEnabled`，而不是直接注册 `ToolCallback` 让框架自动循环执行？**
  - **回答**：AgentFlow Hub 的核心不变量是 `AgentTask` 执行快照、预算守卫（`maxDecisionTurns`/`maxToolCalls`/`maxTotalTokens`）、重复调用缓存与循环拦截（`AGENT_DUPLICATE_TOOL_LOOP`）、V0.2-B 并发许可与取消隔离以及 `ToolRuntime` 运行期二次校验（MCP 禁用即时熔断与 `TOOL_DEFINITION_CHANGED`）。如果启用框架自动回调，工具调用会绕过上述治理边界并破坏单 `LLM_DECISION` → 单 `TOOL_CALL` 的事件/步骤模型。因此在 `SpringAiOpenAiCompatibleLlmGateway.chatWithTools` 中始终设置 `internalToolExecutionEnabled(false)` 且不注册任何 `ToolCallback`，只把 `OpenAiApi.FunctionTool` 发给模型，再由 `NativeToolCallDecisionAdapter` 归一化为 `AgentDecision` 走既有执行链路。
- **问题 2：为什么 V1.1 要固定 `parallel_tool_calls = false`，并且在服务端收到多个 `tool_calls` 时直接判 `AGENT_INVALID_DECISION`？**
  - **回答**：现有预算计数、重复调用去重（第 2 次缓存复用、第 3 次触发循环中止）以及 `TOOL_STARTED`/`TOOL_FINISHED` 序列都是围绕“单决策步至多一次工具调用”建立的。远端 OpenAI-compatible 供应商可能忽略请求中的 `parallel_tool_calls=false` 字段，因此必须在请求侧显式下发 `parallel_tool_calls=false` 并在响应侧由 `NativeToolCallDecisionAdapter` 做硬校验：一旦 `toolCalls.size() > 1` 直接失败为 `AGENT_INVALID_DECISION`（已由 `NativeToolCallDecisionAdapterTest` 与 `V11ANativeToolCallingPostgresIntegrationTest.a04` 实测验证）。并行工具执行若未来需要应另立状态机和预算契约。
- **问题 3：为什么 `NATIVE_TOOL_CALL` 模式下模型停止调用工具并返回文本时，不直接把这段文本作为最终答案，而是仍然执行独立的 `LLM_FINAL_GENERATION`？**
  - **回答**：因为决策阶段输出可能夹杂规划措辞或隐藏推理，且未经过平台统一的最终答案提示约束与 `[S数字]` 引用白名单校验。将无工具文本清理 `<think>/<reasoning>/<analysis>` 后截断为 `answerPlan` 映射为 `FinalAnswerDecision`，再统一进入 `LLM_FINAL_GENERATION`，保证了 `STRICT_JSON` 与 `NATIVE_TOOL_CALL` 两条路径在 citation 验证、答案落盘和 Episode 完整性（`FINAL_CALL_RECORDS_MISSING` 校验）上完全一致（已在真实 `glm-5.2` 任务 `2135373739084636162` 中验证 4 次决策 + 1 次独立最终生成）。
- **问题 4：新增 `decision_protocol_mode` 如何保证不破坏 V0.3 历史 `AgentConfigVersion` 哈希和旧任务快照的反序列化？**
  - **回答**：三层兼容设计：第一，数据库 `V25` 新增可空列 `decision_protocol_mode`，历史 Agent 行为不变；第二，`AgentConfiguration.Overrides` 仅在该字段上使用 `@JsonInclude(NON_NULL)`，当为 `null`（继承部署默认）时序列化保持原有 5 个字段，`configHash` 与 V0.3 历史版本完全一致，仅当显式配置 `STRICT_JSON` 或 `NATIVE_TOOL_CALL` 时才改变哈希；第三，`ResolvedAgentExecutionSettings` 允许反序列化缺失该字段的历史 v2 快照并通过 `effectiveDecisionProtocolMode()` 默认回退到 `STRICT_JSON`。
- **问题 5：你们如何防止向不支持原生工具调用的模型静默下发 `tools[]`，又如何用 V0.3 Evaluation CLI 公平验证两种协议？**
  - **回答**：通过 `AgentExecutionPolicyProperties.nativeToolCallingModels` 部署级精确模型名白名单控制；未验证模型选择 `NATIVE_TOOL_CALL` 在配置校验层即返回 `400 DECISION_PROTOCOL_UNSUPPORTED`。评测方面使用 `scripts/v11a-eval-ab-acceptance.sh` 在同一临时 PG18、同一 Qdrant 语料、同一编译构建和同一协议中立 `systemPrompt` 下分别运行 `STRICT_JSON` 与 `NATIVE_TOOL_CALL` 各 12 例，再用 `evaluation.py compare --changed-path configuration.executionSettings.decisionProtocolMode` 核对差异（`unexpectedDifferences=[]`），同时严格保留 B 比较门禁（人工四维质量未评时保持 `NOT_COMPARABLE`，不夸大统计结论）。
