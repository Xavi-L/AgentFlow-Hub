# V1.0-B 施工契约：Agent 绑定、快照冻结、ToolRuntime MCP 执行与全链路审计

> 文档日期：2026-12-01。
> 审查基线：V1.0-A 基线 commit `78bd951`；已应用 Flyway migration `V1–V24` 保持不可变，V1.0-B 不新增 SQL migration。
> 状态：**V1.0-B 实现与受控验收已完成（单元测试 + 真实临时 PostgreSQL 18 + 真实回环 `demo-mcp-server` 均已通过）**；不包含 V1.0-C（前端页面、浏览器 E2E、真实模型 + DashScope + Qdrant 混合编排与 V1.0 Release Gate）。本文冻结 V1.0-B 接口、运行时安全与审计契约，并在 §6.1 归档实际执行证据。
> 契约来源：[V1.0 MCP 规划](../spec-docs/agentflow-hub-v1-mcp-plan.md) 与 [V1.0-A 契约](./01_MCP_SERVER_MANAGEMENT_AND_SYNC_PACKAGE_INTERFACE.md)。

## 1. 目标与切片边界

- 1.1 纳入 V1.0-B：
  - `GET /api/v1/tools` MCP 工具发现扩展（DTO 安全新增 `mcpServerCode`、`mcpServerName`、`readonly`，零敏感字段泄漏）。
  - `AgentBindingService` / `AgentToolBindingMapper` 与 `AgentConfigVersionTransactions` 放开已审核启用的只读 `MCP` 工具绑定与配置版本发布（沿用 20 个工具上限，继续拒绝 `report_generate` 及未启用/漂移/缺失/非只读 MCP 工具）。
  - `agent-task-snapshot-v2` 兼容扩展：`AgentTaskExecutionSnapshot.ToolSnapshot` 新增可选 `@JsonInclude(NON_NULL)` 字段 `toolType`、`mcpServerId`、`mcpServerCode`，兼容历史 v1/v2 快照与 `ConfigCanonicalJson.effectiveConfigHash`。
  - `DefaultToolRuntime` 引入 `ToolExecutorRouter` + `McpToolExecutor` + `McpToolCallClient` + `StreamableHttpMcpClient.callTool`，保持单向依赖：`AgentEngine`（`TaskSnapshotAgentExecutor` / `TaskPromptBuilder`）不 import MCP SDK、`McpServer`、`McpServerMapper` 或 `infra.mcp`。
  - 接入 V0.2-B `TaskExternalCallDeadline` 并发许可、组合超时截断 `min(frozen.timeoutMs, current.timeoutMs, server.timeoutMs, remainingTaskDeadlineMs)`、取消与迟到结果隔离。
  - `McpToolResultNormalizer`：处理 `isError=true`、标准化、多行凭据/嵌入 JSON/回显 URL 与密钥递归脱敏、超限安全截断与 `UNTRUSTED_TOOL_RESULT` 包装。
  - `tool_call_log` / `PublicTaskTraceResponse` / `TaskEpisodeResponse` 安全投影扩展，并修复 `TaskEpisodeQueryService` 对合法缓存复用 `TOOL_CALL` 步骤（`summary.reused == true`）误报 `STEP_CALL_RECORDS_MISSING` 的问题。
  - `demo-mcp-server` 向后兼容新增故障键 `largeContentBytes` 与单测。
  - 单元测试、`scripts/v10b-mcp-execution-acceptance.sh` + `V10BMcpExecutionPostgresIntegrationTest`（9 项覆盖 B01–B10）真实临时 PG18 + 真实回环验收与全量回归。
- 1.2 明确不纳入 V1.0-B：
  - V1.0-C：前端 `/mcp-servers`、`/mcp-servers/:serverId`、`/agents/:agentId`、`/tasks/:taskId`、`/tasks/:taskId/trace` 页面、浏览器 E2E、真实模型 + DashScope + Qdrant + BUILTIN + 演示 MCP Server 混合编排与 V1.0 Release Gate。
  - Stop-the-line：`stdio`/子进程传输、MCP `Resources`/`Prompts`/`Sampling`/`Roots`、写操作工具、自动重试（固定 `retryCount=0`）、人工审批状态机 `WAITING_APPROVAL`、通用 `ToolPolicy`/`PolicyGuard` 规则引擎、新增或回改 `V1–V24` migration。

## 2. 发现、绑定、不可变快照与配置版本契约

- 2.1 `GET /api/v1/tools` 发现契约：
  - `ToolDefinitionMapper` 通过 `tool_definition td LEFT JOIN mcp_server ms` 返回 `ACTIVE` 的 `BUILTIN` 工具，以及满足以下全部条件的 `MCP` 工具：`td.status='ACTIVE'`、`td.deleted_at IS NULL`、`ms.status='ACTIVE'`、`ms.deleted_at IS NULL`、`ms.transport_type='STREAMABLE_HTTP'`、`config->>'readonly'='true'`、`COALESCE(config->>'schemaDrifted','false')!='true'`、`COALESCE(config->>'remoteMissing','false')!='true'`。
  - `ToolDefinitionResponse` 共 15 个字段，本次新增 `mcpServerCode`、`mcpServerName`、`readonly`；严禁返回 `config`、`endpointUrl`、`secretRef`、`authHeaderName`。
- 2.2 Agent 绑定与 V0.3 `AgentConfigVersion` 兼容：
  - `AgentToolBindingMapper.selectBindableToolIds`（原 `selectBindableV01ToolIds`）放开上述合格 `MCP` 工具，同时保持 `BUILTIN` 仅允许 `order_query` 与 `payment_log_query`（继续拒绝 `report_generate`），总数上限保持 20。
  - `AgentConfigVersionTransactions` 与 `AgentTaskSnapshotResolver.resolveConfiguration` / `resolveSnapshot` 共用准入校验，发布配置版本与按 `configVersionId` 创建任务冻结一致的 MCP 工具定义，并与 `ConfigCanonicalJson.effectiveConfigHash` 及 `PublicTaskTraceProjector.executionSnapshot` 对齐。
- 2.3 不可变执行快照（`agent-task-snapshot-v2`）与单向依赖边界：
  - 沿用 `SNAPSHOT_VERSION = "agent-task-snapshot-v2"`，`ToolSnapshot` 新增可选 `@JsonInclude(NON_NULL)` 字段 `toolType`、`mcpServerId`、`mcpServerCode`，提供 `effectiveToolType()`（null/blank 默认 `"BUILTIN"`）。历史 v1/v2 快照无需迁移即可反序列化。
  - `ToolSnapshot` 绝不包含 `endpointUrl`、`authType`、`authHeaderName`、`secretRef`、Header 或明文密钥。
  - `TaskSnapshotAgentExecutor` 仅校验冻结快照中 `effectiveToolType()` 属于 `BUILTIN`/`MCP`（`MCP` 时校验正数 `mcpServerId` 与非空 `mcpServerCode`），不依赖任何 `infra.mcp` / `mcp` 包类。

## 3. ToolRuntime 路由、运行期校验与 V0.2-B 可靠性契约

- 3.1 路由与独立调用边界：
  - `DefaultToolRuntime` 通过 `ToolExecutorRouter` 分发：`BUILTIN -> BuiltinToolExecutor`，`MCP -> McpToolExecutor`。
  - 非任务态 `executeStandalone` 明确拒绝非 `BUILTIN` 工具，返回 `COMMON_PARAM_INVALID` 并写入 `REJECTED` 状态的 `tool_call_log`。
- 3.2 运行期二次校验与即时熔断（`McpToolExecutor.validateAndResolveTarget`）：
  - 同时用于真实执行与重复调用缓存复用（`TaskSnapshotAgentExecutor` 在 `occurrences == 2` 时先调 `validateTaskSnapshot`），确保禁用 Server 或工具后同时阻断新执行与缓存复用。
  - 关键错误码映射表：

| 错误码 | HTTP | 触发条件 |
| --- | --- | --- |
| `TOOL_NOT_FOUND` | 404 | `tool_definition` 不存在、软删或已禁用 |
| `MCP_SERVER_NOT_FOUND` | 404 | 所属 `mcp_server` 不存在或已软删 |
| `MCP_SERVER_DISABLED` | 409 | 所属 `mcp_server` 非 `ACTIVE`（即时熔断） |
| `MCP_TOOL_SCHEMA_DRIFT` | 409 | 工具存在未处理 `schemaDrifted=true` |
| `TOOL_DEFINITION_CHANGED` | 409 | MCP 工具运行期契约漂移或篡改（`type`/`mcpServerId`/`serverCode`/`transportType`/`readonly`/`remoteMissing`/`retryCount!=0`/`requiresConfirmation`/`inputSchemaHash`/`implementationVersion` 不一致或 schema 校验不通过）；本次新增至 `ErrorCode`；`BUILTIN` 工具维持历史 `TOOL_SNAPSHOT_MISMATCH` 以保证 V0.1–V0.3 零回归 |
| `TOOL_ARGUMENT_INVALID` | 400 | 入参未通过 `ToolArgumentValidator` 校验 |
| `MCP_ENDPOINT_NOT_ALLOWED` | 400 | SSRF/allowlist/DNS 复检拒绝或上游返回 3xx 重定向 |
| `MCP_RESULT_TOO_LARGE` | 502 | 远端传输响应体超过 256 KiB 硬上限 |
| `MCP_TOOL_EXECUTION_FAILED` | 502 | 远端返回 `isError=true`、非 2xx、401/403 或执行失败 |
| `MCP_PROTOCOL_ERROR` | 502 | 远端返回非法 JSON-RPC/MCP 结构 |
| `TOOL_TIMEOUT` | — | 经 `McpToolTimeoutException` -> `ToolTaskExecutionException("TOOL_TIMEOUT")`，组合超时触发 |

- 3.3 `StreamableHttpMcpClient.callTool` 协议与边界：
  - 严格在数据库事务外执行 `initialize` -> `notifications/initialized` -> `tools/call`；每次请求执行 `McpEndpointValidator` SSRF + DNS 复检，禁止跟随 3xx。
  - 同时支持 `application/json` 与 `text/event-stream`（SSE 按请求 id `call-1` 匹配）；步间与 `readBounded` 读取循环中均检查 `boundaryCheck` 与线程中断，防止把取消/边界中止误判为超时。
  - 固定 `retryCount=0`，不做自动重试。
- 3.4 V0.2-B 并发许可、组合超时、取消与迟到结果隔离：
  - `DefaultToolRuntime` 将 MCP 调用纳入 `TaskExternalCallDeadline` 并发许可池，计算 `effectiveTimeoutMs = min(frozen.timeoutMs, current.timeoutMs, server.timeoutMs, remainingTaskDeadlineMs)`。
  - `TaskExecutionAbort` 调整为 `public`，`DefaultToolRuntime` 原样透传 `BusinessException`、`ToolTaskExecutionException` 与 `TaskExecutionAbort`。任务取消或超时后，迟到线程返回不得再写入 `tool_call_log`、`agent_step` 或 `agent_task_event`，终态不被污染。

## 4. 结果标准化、脱敏、截断与 Trace / Episode 安全投影

- 4.1 `McpToolResultNormalizer`：
  - `isError=true` 立即以 `MCP_TOOL_EXECUTION_FAILED` 失败，不作为成功观测返回。
  - 依次标准化 `structuredContent`、可解析 JSON 对象的文本内容、普通文本内容，并安全省略非文本项（记录省略数量）。
  - 递归脱敏敏感键、文本内嵌 JSON 对象/数组、多行凭据赋值（`(?im)...[^\r\n]*`）、`Bearer`/`sk-`/JWT，并清除任何回显的 `endpointUrl` 与当前请求解析的密钥值。
  - 截断阈值 `min(32 KiB, max(4096, toolMaxBytes - 8192))`，超限时按 UTF-8 codepoint 安全截断为 `{truncated: true, originalBytes, excerpt}`；与传输层 256 KiB `MCP_RESULT_TOO_LARGE` 硬上限分层清晰。
  - 观测内容经 `TaskPromptBuilder` 的 `UNTRUSTED_TOOL_RESULT` 包装进入模型上下文。
- 4.2 Trace / Episode 安全投影与缓存复用完整性修复：
  - `SafeTaskPayloadProjector` 与 `TracePayloadSanitizer` 新增敏感键 `endpointurl`、`secretref`、`authheadername`。
  - `PublicTaskTraceProjector` 在 `executionSnapshot.tools[]` 透传 `toolType`/`mcpServerId`/`mcpServerCode`（历史快照不凭空补造字段），并在 `steps[].toolCalls[]` 仅依据任务不可变快照标注 `toolType`（缺省 `"BUILTIN"`）与 `mcpServerCode`（`BUILTIN` 为 `null` 且按 `NON_NULL` 省略，`MCP` 为 `serverCode`），绝不反查今日 `mcp_server`。
  - `TaskEpisodeResponse` 自动继承上述投影（位于 `source.steps[].toolCalls[]`）。
  - `TaskEpisodeQueryService.completeness(...)` 对 `summary.reused == true`（严格 JSON 布尔 `true`）的合法缓存复用 `TOOL_CALL` 步骤免检 `STEP_CALL_RECORDS_MISSING`（与 `TaskSnapshotAgentExecutor` 不为缓存复用伪造 `tool_call_log` 保持一致）；对未复用 `TOOL_CALL` 缺 `tool_call_log` 及 `counts.toolCalls < task.toolCallsUsed` 仍严格判 `PARTIAL`。

## 5. `demo-mcp-server` V1.0-B 增量契约

- 在测试故障控制（默认关闭）中向后兼容新增 `largeContentBytes`（整数，默认 `0`）：大于 0 时向工具响应追加 `"diagnosticDump": "D" * N`，配合既有 `oversizedBytes` 分别验证 B08（64 KiB–256 KiB 安全截断）与 B07（>256 KiB 传输硬上限拒收）；新增单测 `test_large_content_bytes_fault_and_reset`。

## 6. 验收矩阵（B01–B10）与证据口径

| ID | 验收点 | 证据层级 | 当前状态 |
| --- | --- | --- | --- |
| B01 | `GET /api/v1/tools` 仅返回 `ACTIVE` 的 `BUILTIN` 与已审核启用/只读/无漂移/未缺失且所属 Server `ACTIVE` 的 `MCP` 工具，返回 `mcpServerCode`/`mcpServerName`/`readonly` 且不泄露 `config`/URL/密钥。 | 单元 + 真实临时 PG18 + 回环 | 已通过：`ToolControllerTest`、`ToolDefinitionMapperTest` + `V10BMcpExecutionPostgresIntegrationTest.b01AndB02DiscoveryBindingSnapshotAndConfigVersion` + `V10AMcpServerPostgresIntegrationTest.a07` |
| B02 | Agent 绑定与 V0.3 `AgentConfigVersion` 放开合格只读 MCP 工具（拒绝未启用/漂移/缺失/非只读及 `report_generate`）；冻结 `agent-task-snapshot-v2` 快照含 `toolType`/`mcpServerId`/`mcpServerCode`，不含 URL/Header/密钥；`effectiveConfigHash` 对齐。 | 单元 + 真实临时 PG18 | 已通过：`AgentBindingMapperTest`、`AgentBindingServiceTest`、`AgentTaskSnapshotResolverTest` + `b01AndB02DiscoveryBindingSnapshotAndConfigVersion` |
| B03 | 混合编排执行（`BUILTIN` `order_query` + 演示 MCP Server JSON 与 SSE 双路径 + 缓存复用），事务外执行外部 HTTP、`retryCount=0`、`UNTRUSTED_TOOL_RESULT` 包装、Trace/Episode 完整（`completeness.status=COMPLETE`）且零凭据/URL 泄漏。 | 真实临时 PG18 + 回环演示 Server（受控 LLM/RAG） | 已通过：`b03AndB10HybridExecutionJsonAndSseTraceEpisodeAndZeroLeakage` |
| B04 | 即时熔断：运行期禁用 `mcp_server`（`MCP_SERVER_DISABLED`）或禁用 `tool_definition`（`TOOL_NOT_FOUND`）立即阻断新执行与重复调用缓存复用（`occurrences == 2` 走 `validateTaskSnapshot`）。 | 单元 + 真实临时 PG18 + 回环 | 已通过：`McpToolExecutorTest`、`TaskScopedToolRuntimeTest` + `b04KillSwitchServerAndToolDisableBlocksExecutionAndCachedReuse` |
| B05 | 运行期篡改/漂移阻断：远端或库内修改已冻结 MCP 工具契约/hash/版本/漂移标志触发 `TOOL_DEFINITION_CHANGED` 或 `MCP_TOOL_SCHEMA_DRIFT`，不继续调用远端。 | 单元 + 真实临时 PG18 + 回环 | 已通过：`McpToolExecutorTest` + `b05RuntimeSchemaTamperAndDriftTriggersToolDefinitionChanged` |
| B06 | 入参校验与 SSRF/重定向防线：非法参数被 `TOOL_ARGUMENT_INVALID` 拦截且不发外部 HTTP；远端 302 重定向被 `MCP_ENDPOINT_NOT_ALLOWED` 拒绝；非任务态 `executeStandalone` 拒绝 MCP（`COMMON_PARAM_INVALID` + `REJECTED` 日志）。 | 单元 + 真实临时 PG18 + 回环 | 已通过：`DefaultToolRuntimeTest`、`StreamableHttpMcpClientTest` + `b06ArgumentValidationAndRedirectGuard` |
| B07 | 远端失败分类：MCP `isError=true` 归为 `MCP_TOOL_EXECUTION_FAILED`、非法 JSON-RPC 归为 `MCP_PROTOCOL_ERROR`、传输体 >256 KiB 归为 `MCP_RESULT_TOO_LARGE`，且零自动重试。 | 单元 + 真实临时 PG18 + 回环 | 已通过：`StreamableHttpMcpClientTest`、`McpToolResultNormalizerTest` + `b07RemoteFailureClassificationIsErrorInvalidJsonRpcAndOversizedTransport` |
| B08 | 结果标准化、脱敏与截断：64 KiB–256 KiB 合法响应（`largeContentBytes`）在 `McpToolResultNormalizer` 触发 UTF-8 codepoint 安全截断 `{truncated:true, originalBytes, excerpt}`，敏感键/多行凭据/嵌入 JSON/回显 URL 与密钥脱敏生效，任务仍安全完成。 | 单元 + 真实临时 PG18 + 回环 | 已通过：`McpToolResultNormalizerTest` + `b08LargeContentTruncationBetween64KAnd256K` |
| B09 | V0.2-B 并发许可、组合超时截断（`min(frozen, current, server, remainingDeadline)`）、任务取消与迟到结果隔离：慢响应按组合超时中止（`TOOL_TIMEOUT`）或响应取消，迟到线程返回不污染终态且不新增日志/步骤/事件。 | 单元 + 真实临时 PG18 + 回环 | 已通过：`TaskScopedToolRuntimeTest`、`StreamableHttpMcpClientTest` + `b09CombinedTimeoutCancellationAndLateResultIsolation` |
| B10 | 历史快照与投影兼容：旧 `agent-execution-v1` / 无 MCP 字段的 v2 快照在 Trace 与 Episode 中仍按 `BUILTIN` / `mcpServerCode=null`（`NON_NULL` 省略）投影，不反查今日 `mcp_server`；新增 MCP 快照在 Trace 与 `Episode.source` 完整保留 `toolType` 与 `mcpServerCode`。 | 单元 + 真实临时 PG18 | 已通过：`PublicTaskTraceProjectorTest` + `b10HistoricalLegacySnapshotProjection` & `b03AndB10HybridExecutionJsonAndSseTraceEpisodeAndZeroLeakage` |

### 6.1 已执行验收结果与失败修复记录
- `bash scripts/v10b-mcp-execution-acceptance.sh`：
  - 首轮至第三轮发现并闭环修复 3 个真实问题：
    1. Spring Boot Jackson 默认 `NON_NULL` 会省略 `BUILTIN` 的 `null mcpServerCode`，修正 `V10BMcpExecutionPostgresIntegrationTest` 断言同时兼容 `isMissingNode() || isNull()`；
    2. `TaskEpisodeResponse` 将 Trace 投影放在 `source` 字段而非 `trace`，修正测试读取路径；
    3. `b03` 暴露 `TaskEpisodeQueryService.completeness(...)` 将合法缓存复用 `TOOL_CALL` 步骤（`summary.reused == true`，按工具设计故意不写 `tool_call_log`）误报为 `STEP_CALL_RECORDS_MISSING` 导致 `PARTIAL`；已修复 `TaskEpisodeQueryService`（仅严格 JSON 布尔 `reused == true` 免检），并在 `V03BEpisodePostgresIntegrationTest` 新增双向真实 PG 用例 `cachedToolReuseStepIsCompleteWhileUnreusedMissingLogRemainsPartial` 验证未复用缺日志仍严格判 `PARTIAL`。
  - 最终通过证据：`/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v10b-mcp.vSQO2G`（完成时间 `2026-12-01T12:05:58Z`）——`demo-mcp-server` Python 回环单测 **23/23 通过**（11.609s），`V10BMcpExecutionPostgresIntegrationTest` **9/9 通过**（0 failures / 0 errors / 0 skipped）。
- 默认后端全量单元测试（`JAVA_HOME=/Users/xavier/Library/Java/JavaVirtualMachines/ms-21.0.11/Contents/Home mvn -f backend/pom.xml -DargLine=-javaagent:/Users/xavier/.m2/repository/org/mockito/mockito-core/5.17.0/mockito-core-5.17.0.jar test`）：**1,084 项运行（984 通过、100 项 opt-in 真实 PG 用例跳过、0 failures / 0 errors）**；涵盖本次新增/更新单测 `StreamableHttpMcpClientTest`、`McpToolResultNormalizerTest`、`McpToolExecutorTest`、`ToolExecutorRouterTest`、`DefaultToolRuntimeTest`、`TaskScopedToolRuntimeTest`、`TaskSnapshotAgentExecutorTest`、`ToolControllerTest`、`ToolDefinitionMapperTest`、`AgentTaskSnapshotResolverTest`、`PublicTaskTraceProjectorTest`、`AgentBindingMapperTest`、`AgentBindingServiceTest`。
- V1.0-A 真实临时 PostgreSQL 18 + 回环回归（`bash scripts/v10a-mcp-acceptance.sh`，证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v10a-mcp.uFH6EB`）：**7/7 通过**（`a07` 已同步更新为“启用前不可见/不可绑定、启用后可见/可绑定、未启用兄弟工具仍不可见/不可绑定”）。
- V0.1–V0.3 全量 10 类真实临时 PostgreSQL 18 回归（`bash scripts/v03a-postgres-acceptance.sh`，证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v03a-postgres.8cPrCM`）：**10/10 类、100/100 通过**（其中 `V03BEpisodePostgresIntegrationTest` **9/9 通过**）。
- 前端回归（`npm --prefix frontend test && npm --prefix frontend run build`，本切片未改动前端代码）：**100/100 通过**，生产构建通过（1.83s）。
- 独立代码审查闭环修复记录：
  - `StreamableHttpMcpClient.readBounded` 与 `send` 在遇到中断 `IOException` 时优先执行 `boundaryCheck`/中断识别，避免把取消误映射为超时；
  - `McpToolResultNormalizer` 修正多行凭据赋值正则为 `(?im)...[^\r\n]*`（防止单行正则吞掉后续行），并补齐文本内嵌 JSON 对象的递归脱敏；
  - `TaskEpisodeQueryService` 修复缓存复用 `TOOL_CALL` 步骤误报 `PARTIAL`。
- **不可从本切片证据推出的结论**：本切片的真实 PG18 验收全部使用受控 LLM/RAG 边界与本地回环 `demo-mcp-server`，**不能**据此推出前端页面、浏览器 E2E、真实大模型 + DashScope + Qdrant 混合编排或生产公网 MCP Server 已通过验收；上述内容仍归属 V1.0-C（未实现、未验收）。

## 7. 明确不做
- 不改造任何前端页面（`/mcp-servers`、`/mcp-servers/:serverId`、`/agents/:agentId`、`/tasks/:taskId`、`/tasks/:taskId/trace`）与浏览器 E2E；留待 V1.0-C。
- 不执行真实模型 + DashScope + Qdrant 混合编排端到端与 V1.0 Release Gate；留待 V1.0-C。
- 不实现 `stdio`/子进程传输、MCP `Resources`/`Prompts`/`Sampling`/`Roots`、写操作工具、自动重试（固定 `retryCount=0`）、人工审批状态机 `WAITING_APPROVAL` 或通用 `ToolPolicy`/`PolicyGuard` 规则引擎（Stop-the-line）。
- 不新增或回改 Flyway `V1–V24` migration。
- 不允许 `AgentEngine`（`TaskSnapshotAgentExecutor` / `TaskPromptBuilder`）直接依赖 MCP SDK、`McpServer`、`McpServerMapper` 或 `infra.mcp`。
- 不允许将 `endpointUrl`、鉴权 Header、密钥或 `secretRef` 写入 `ToolSnapshot`、Prompt、`tool_call_log`、SSE 事件、Trace、Episode、日志或错误消息。

## 面试问题与回答

**问题1：为什么在 `ToolRuntime` 内部引入 `ToolExecutorRouter` + `McpToolExecutor`，而不让 `TaskSnapshotAgentExecutor` 直接调用 MCP？非任务态 `executeStandalone` 为什么拒绝 MCP？**

回答：这是为了把“编排”与“执行治理”解耦。`TaskSnapshotAgentExecutor` 只面对抽象工具运行时，`ToolExecutorRouter` 按 `toolType` 把 `BUILTIN` 与 `MCP` 分派给各自执行器，从而让 `AgentEngine` 不直接依赖 MCP SDK、`McpServer`、`McpServerMapper` 或 `infra.mcp`，也避免把 SSRF、超时、并发许可、结果脱敏等横切逻辑散落到编排层。`executeStandalone` 是非任务态入口，没有冻结的任务快照可供 `validateTaskSnapshot` 校验，也就无法保证“冻结契约—运行期契约”一致、无法纳入任务级审计/取消/超时治理，因此直接拒绝 MCP，返回 `COMMON_PARAM_INVALID` 并写 `REJECTED` 日志。该行为由 `DefaultToolRuntimeTest`、`ToolExecutorRouterTest` 与 `b06ArgumentValidationAndRedirectGuard` 覆盖；这是本地/真实 PG18 + 回环证据，不代表生产公网场景。

**问题2：为什么沿用 `agent-task-snapshot-v2` 并通过可选字段扩展 `ToolSnapshot`，同时运行期还要二次校验 `mcp_server` 与 `tool_definition`？缓存复用为什么也要走 `validateTaskSnapshot`？**

回答：沿用 `agent-task-snapshot-v2` 并以可选字段扩展 `toolType`/`mcpServerId`/`mcpServerCode`，可以在不引入新版本、不破坏旧 v2/`agent-execution-v1` 读取的前提下完成增量演进，降低迁移与兼容成本。但快照只冻结“当时”的契约，运行期数据库与远端仍可能被禁用、改 hash、改版本或置漂移标志，因此每次执行（包括缓存复用）都必须二次校验 `mcp_server` 与 `tool_definition`；否则禁用或篡改后仍可能用旧缓存重放，熔断就失效了。兼容性取舍是：`BUILTIN` 保持既有 `TOOL_SNAPSHOT_MISMATCH`，`MCP` 使用新增 `TOOL_DEFINITION_CHANGED`（409），避免改变旧工具错误语义。`b04KillSwitchServerAndToolDisableBlocksExecutionAndCachedReuse`（`occurrences == 2` 仍走 `validateTaskSnapshot`）与 `b05RuntimeSchemaTamperAndDriftTriggersToolDefinitionChanged` 是实证；均为真实临时 PG18 + 回环，不覆盖真实公网 MCP。

**问题3：MCP `tools/call` 如何接入 V0.2-B 的并发许可、组合超时截断、取消与迟到结果隔离？为什么外部 HTTP I/O 绝不能持有数据库事务？**

回答：MCP 调用复用 V0.2-B 的任务作用域运行时：先获取并发许可，再以 `TaskExternalCallDeadline` 计算组合超时 `min(frozen, current, server, remainingDeadline)` 作为本次外部调用上限；取消通过 `TaskExecutionAbort` 公开透传，`StreamableHttpMcpClient.readBounded` 与 `send` 在中断 `IOException` 时优先做 `boundaryCheck`/中断识别，区分“取消”与“超时”，避免把取消误报成 `TOOL_TIMEOUT`。迟到线程返回后只做隔离处理，不写终态、不新增日志/步骤/事件。外部 HTTP I/O 必须放在数据库事务之外：否则长网络等待会长时间占用连接与锁、放大连接池耗尽与死锁风险，也会让取消/超时难以安全落地。`b09CombinedTimeoutCancellationAndLateResultIsolation` 与 `TaskScopedToolRuntimeTest`、`StreamableHttpMcpClientTest` 覆盖该路径；证据为本地回环，未验证真实公网延迟分布。

**问题4：为什么把 256 KiB 传输硬上限（`MCP_RESULT_TOO_LARGE`）与 `McpToolResultNormalizer` 归一化截断拆成两层？多行凭据、嵌入 JSON 与回显密钥如何防泄漏？**

回答：两层职责不同。传输层硬上限在读取阶段就以 256 KiB 为界拒收超限体并归为 `MCP_RESULT_TOO_LARGE`，目的是在解析/归一化前保护内存与协议边界；归一化层处理所有未超过 256 KiB 传输上限的合法响应，并在归一化载荷超过 `min(32 KiB, max(4096, toolMaxBytes - 8192))` 阈值时（如 B08 注入 64 KiB–256 KiB 载荷）按 UTF-8 codepoint 安全截断为 `{truncated:true, originalBytes, excerpt}`，避免截断半个多字节字符。防泄漏上，敏感键擦除、多行凭据赋值使用 `(?im)...[^\r\n]*` 只匹配当前行、对文本内嵌 JSON 对象递归脱敏，并擦除回显的 URL/密钥，确保结果即使回显也不落入 Prompt/Trace/日志。`largeContentBytes` 与 `oversizedBytes` 分别驱动 B08 与 B07：`b08LargeContentTruncationBetween64KAnd256K`、`b07RemoteFailureClassificationIsErrorInvalidJsonRpcAndOversizedTransport` 及 `McpToolResultNormalizerTest` 为实证；均为受控回环，不代表任意恶意远端的完备防护。

**问题5：Trace 和 Episode 如何在不反查当前 `mcp_server` 的前提下标注 `toolType` 和 `mcpServerCode`？为什么验收中修复了 `TaskEpisodeQueryService` 的缓存复用判定？**

回答：Trace/Episode 只读取任务不可变快照：`executionSnapshot.tools[]` 透传 `toolType`/`mcpServerId`/`mcpServerCode`，`steps[].toolCalls[]` 仅依据快照标注 `toolType`（缺省 `"BUILTIN"`）与 `mcpServerCode`，绝不反查今日 `mcp_server`，因此历史快照不会因当前配置变化而被“改写”。历史兼容上，`BUILTIN` 的 `null mcpServerCode` 按 `NON_NULL` 省略，旧 `agent-execution-v1`/无 MCP 字段的 v2 仍投影为 `BUILTIN`。验收中修复 `TaskEpisodeQueryService` 是因为合法缓存复用 `TOOL_CALL` 步骤按设计不写 `tool_call_log`，原逻辑误报 `STEP_CALL_RECORDS_MISSING` 导致 `PARTIAL`；现仅对严格 JSON 布尔 `summary.reused == true` 免检，未复用缺日志仍严格判 `PARTIAL`。证据为 `b03AndB10HybridExecutionJsonAndSseTraceEpisodeAndZeroLeakage`、`b10HistoricalLegacySnapshotProjection` 与 `V03BEpisodePostgresIntegrationTest` 9/9（真实临时 PG18 + 回环）。

**问题6：V1.0-B 已经证明了什么，哪些能力仍明确未证明、留待后续切片？**

回答：本切片已证明的是：默认后端全量单元测试 **1,084 项运行（984 通过、100 项 opt-in 真实 PG 跳过、0 failures / 0 errors）**；真实临时 PostgreSQL 18 + 本地回环 `demo-mcp-server` 的 `V10BMcpExecutionPostgresIntegrationTest` **9/9**、回环 Python 单测 **23/23**；V1.0-A 真实临时 PG18 + 回环 **7/7**；V0.1–V0.3 真实临时 PG18 回归 **10/10 类、100/100**；前端未改代码回归 **100/100** 且构建通过。仍明确未证明、留待 V1.0-C 或后续切片的包括：前端 `/mcp-servers`、`/agents/:agentId`、`/tasks/:taskId/trace` 等页面与浏览器 E2E；真实大模型 + DashScope + Qdrant 混合编排端到端与 V1.0 Release Gate；生产公网 MCP Server；以及 `stdio`/`Resources`/`Prompts`/`Sampling`/`Roots`、写操作工具、自动重试、`WAITING_APPROVAL` 人工审批与通用 `ToolPolicy`/`PolicyGuard`（Stop-the-line）。以上未纳入本切片，不能由本地回环或 mock 证据外推为线上能力。
