# AgentFlow Hub V1.0 规划：受控 MCP 工具接入

> 文档状态：**NORMATIVE-PLANNING（规划已冻结，尚未施工）**  
> 权威范围：新 V1.0 版本目标、受控 MCP Adapter 架构、安全边界、数据/API/前端投影、演示 MCP Server、分片顺序与 Release Gate  
> 起点基线：`v0.3-baseline`（`ee4d789`）；已应用 migration `V1–V23` 保持不可变  
> 生效日期：2026-11-30  
> 旧版规划归档：[legacy-v1-v2-roadmap-backup-2026-11-30.md](archive/legacy-v1-v2-roadmap-backup-2026-11-30.md)

---

## 1. 背景与定位调整

2026-11-30 起，AgentFlow Hub 明确聚焦 **Agent 核心工程能力**，暂缓旧版 V1.0 中偏通用后端基建的事项（PDF、MinIO、RabbitMQ、多实例部署、用户级限流、Evaluation UI 等，均已完整备份归档），直接以 `v0.3-baseline` 为起点，将 **受控 MCP（Model Context Protocol）工具接入** 定义为新的 **V1.0**。

新 V1.0 的目标不是简单引入一个 MCP Client 示例，而是证明外部协议工具能够在平台既有护栏下**可控、可审计、可防漂移、可端到端验证**地参与 Agent 多步执行：

```text
Admin 注册受控 MCP Server（仅 Streamable HTTP）
-> 服务端发起 initialize + tools/list 同步
-> 校验 Schema 子集并映射为 tool_definition(type='MCP', status='DISABLED')
-> Admin 显式审核启用（防 Rug Pull / 工具投毒）
-> Agent 显式绑定 BUILTIN + MCP 工具
-> Task 创建时冻结 AgentTaskExecutionSnapshot（含 inputSchemaHash / implementationVersion）
-> AgentEngine 决策 CALL_TOOL
-> ToolRuntime 硬校验 + V0.2-B 外部并发许可与超时/取消边界
-> McpToolExecutor 通过 Streamable HTTP 调用 tools/call
-> 结果截断/脱敏 -> tool_call_log / Trace / SSE / Episode 完整可回查
```

---

## 2. 已冻结的核心设计决策

| 决策项 | V1.0 冻结选择 | 理由与边界 |
| --- | --- | --- |
| **版本归属** | 新的 **V1.0**（`v0.3-baseline` 之后） | 项目聚焦 Agent 方向；旧版 V1.0–V2.0 规划归档备份，不阻塞本版本 |
| **架构位置** | `tool.adapter.mcp`，作为 `ToolRuntime` 下属执行器 | **MCP 不是第二个 Agent Runtime**；模型永远只见平台 `AgentToolSpec`，绝不直接操作 MCP Client 或感知 Server URL/凭据 |
| **传输协议** | **仅支持 Streamable HTTP** | 符合多用户服务端安全边界；明确**不支持 `stdio`**（避免任意子进程执行、命令注入与进程泄漏） |
| **MCP 能力子集** | **仅支持 Tools（`initialize`、`tools/list`、`tools/call`）** | 不纳入 MCP `Resources`、`Prompts`、`Sampling`、`Roots` 或双向通知 |
| **副作用约束** | **仅支持 `READ_ONLY` 只读工具，`retryCount = 0`** | 写操作工具、非幂等补偿与人工审批（`WAITING_APPROVAL`）保留在后续版本，不在 V1.0 制造虚假审批 |
| **权限模型** | 复用既有 `app_user.role`（`ADMIN` / `USER`） | Server 注册/编辑/同步/启停与 MCP 工具审核启停限 `ADMIN`；普通登录用户 `USER` 只读可见已启用工具并绑定到自己的 Agent |
| **演示与验收载体** | 仓库内提供**独立轻量演示 MCP Server** | 走真实 MCP Streamable HTTP 协议，提供支付渠道状态等只读工具，补齐支付诊断中“渠道侧实时状态未知”的业务缺口，且不依赖不稳定公网服务 |
| **前端页面范围** | **简单但完整**：MCP 管理页 + Agent 绑定页改造 + Trace 页改造 | 保持既有 Vue 3 / Pinia / Element Plus 简洁风格，提供完整可演示 UI，不做复杂可视化编排器 |

---

## 3. 核心架构与安全护栏

### 3.1 模块与依赖方向

严格沿用 [agentflow-hub-agent-harness-design.md](agentflow-hub-agent-harness-design.md#8-依赖方向) 的单向依赖：

```text
mcp controller / service  -> tool_definition & mcp_server repositories
                          -> tool.adapter.mcp (sync client)

AgentEngine -> ToolRuntime -> ToolExecutorRouter
                              ├── BUILTIN -> BuiltinToolExecutor (exact allowlist)
                              └── MCP     -> McpToolExecutor -> infra.mcp (Streamable HTTP client)
```

禁止：

- `AgentEngine` 直接依赖 MCP SDK 或 `McpServer` 实体；
- `McpToolExecutor` 反向修改 `AgentTask`、`AgentStep` 或触发模型调用；
- 模型在 `CALL_TOOL` 中指定任意 MCP Server URL、Header 或未映射的远端工具名。

### 3.2 安全红线（必须全部落实并纳入验收）

1. **防 SSRF 与 Allowlist 校验**
   - 仅允许 `http` / `https`（生产/默认配置可强制 `https`，本地演示与受控验收需显式开启部署级 allowlist，例如 `agentflow.mcp.allowed-hosts` / `allow-loopback-for-local`）；
   - 发起 `tools/list` 与 `tools/call` 前均执行 URL 解析与 DNS 解析后 IP 校验：默认拒绝私网（`10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`）、链路本地与云 metadata（`169.254.0.0/16`）、回环地址（除非显式命中最窄本地白名单）、未指定/多播地址，并禁止自动跟随跨主机 HTTP 重定向（防止 302 绕过 SSRF 检查）。
2. **凭据零泄漏**
   - `mcp_server` 只保存 `auth_type`（`NONE` / `BEARER_TOKEN` / `API_KEY_HEADER`）、`auth_header_name` 和 `secret_ref`（引用服务端环境变量或配置映射键），**不存明文密钥**；
   - `endpoint_url`、Header、Token 永不进入模型 Prompt、SSE 事件、`tool_call_log.result`、公开 Trace、Episode 或错误消息。
3. **防工具投毒与 Rug Pull（Schema 漂移防护）**
   - `sync` 拉取到的新 MCP 工具**默认 `status = DISABLED`**，必须由 `ADMIN` 核对名称、描述、只读声明与 `inputSchema` 后显式启用；
   - 同步时必须校验远端 `inputSchema` 符合平台现有 `ToolArgumentValidator` 支持的受控 JSON Schema 子集（`type=object`、禁止不受支持关键字），不合规工具记录跳过原因且不得启用；
   - 已有 MCP 工具在再次 `sync` 时若远端 `description` 或 `inputSchema` 哈希变化：标记 `schema_drifted = true`（或自动禁用等待重新审核），**禁止静默覆盖已启用工具契约**；
   - 任务运行期继续执行既有 `ToolSchemaFingerprint.sha256` 校验：当前 `tool_definition.input_schema` 与任务冻结 `ToolSnapshot.inputSchemaHash` 不一致时立即拒绝（`TOOL_DEFINITION_CHANGED`）。
4. **紧急熔断（Kill Switch）**
   - 禁用或软删除 `mcp_server`，或禁用对应 `tool_definition`，运行中任务在下次进入 `ToolRuntime` 硬校验时立即拒绝执行，不等待任务自然结束。
5. **并发许可、超时、取消与结果边界**
   - `McpToolExecutor` 复用 V0.2-B `TaskExternalCallDeadline` 外部调用并发许可，超时上限取 `min(tool.timeoutMs, server.timeoutMs, remainingTaskDeadline)`；
   - 发生任务取消、超时或迟到响应时，遵循 V0.2-B 既有契约：许可在真实调用退出 `finally` 后归还，迟到结果不得覆写已终结的 `tool_call_log`、`agent_step` 或 `agent_task`；
   - MCP 响应体与解析后的 `CallToolResult` 施加严格字节上限（如响应体上限 256 KiB、标准化写入 Prompt/日志的安全摘要与数据上限复用现有 `TracePayloadProperties`），并标记为 **untrusted data** 注入后续观察结果，且执行敏感字段脱敏。
6. **不引入自动重试**
   - V1.0 全部 MCP 工具固定 `retryCount = 0`，避免超时后结果未知造成重复外部请求。

---

## 4. 数据模型演进规划（`V24` 草案）

> 已应用 migration `V1–V23` 严格不可变；所有 V1.0 表结构变更通过 `V24`（及必要时的更高版本）增量添加。

### 4.1 新增表：`mcp_server`

核心逻辑列规划（精确类型与 CHECK 在 `V1.0-A` 切片冻结）：

- `id BIGINT PRIMARY KEY`
- `server_code VARCHAR(64) NOT NULL UNIQUE`（小写蛇形/短横线，稳定业务标识，不可原地改名）
- `name VARCHAR(128) NOT NULL`
- `description TEXT NOT NULL DEFAULT ''`
- `transport_type VARCHAR(32) NOT NULL`（CHECK `IN ('STREAMABLE_HTTP')`）
- `endpoint_url VARCHAR(512) NOT NULL`
- `auth_type VARCHAR(32) NOT NULL DEFAULT 'NONE'`（CHECK `IN ('NONE', 'BEARER_TOKEN', 'API_KEY_HEADER')`）
- `auth_header_name VARCHAR(64)`（仅 `API_KEY_HEADER` 时非空）
- `secret_ref VARCHAR(128)`（`NONE` 时必须为 NULL；其余非空，仅存服务端密钥引用名）
- `timeout_ms INTEGER NOT NULL DEFAULT 5000`（CHECK `BETWEEN 500 AND 30000`）
- `max_tools INTEGER NOT NULL DEFAULT 32`（CHECK `BETWEEN 1 AND 100`）
- `status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE'`（CHECK `IN ('ACTIVE', 'DISABLED')`）
- `last_synced_at TIMESTAMPTZ`
- `last_sync_status VARCHAR(32)`（`NULL` / `SUCCESS` / `PARTIAL` / `FAILED`）
- `last_sync_error VARCHAR(500)`（脱敏后的安全摘要）
- `created_by BIGINT NOT NULL REFERENCES app_user(id)`
- `created_at TIMESTAMPTZ NOT NULL`
- `updated_at TIMESTAMPTZ NOT NULL`
- `deleted_at TIMESTAMPTZ`

### 4.2 扩展既有表：`tool_definition`

`V13` 已支持 `type IN ('BUILTIN', 'HTTP', 'MCP')`。`V24` 计划增量扩展：

- 新增列 `mcp_server_id BIGINT NULL REFERENCES mcp_server(id)`；
- 新增约束：`CHECK ((type = 'MCP' AND mcp_server_id IS NOT NULL) OR (type <> 'MCP' AND mcp_server_id IS NULL))`；
- 新增局部唯一索引：`UNIQUE (mcp_server_id, (config->>'remoteToolName')) WHERE type = 'MCP' AND deleted_at IS NULL`（保证同一 Server 下远端工具映射唯一）；
- `tool_definition.config` 对 `type = 'MCP'` 的受控字段约定：

```json
{
  "remoteToolName": "payment_channel_status_query",
  "readonly": true,
  "implementationVersion": "mcp-v1:<short-hash>",
  "remoteSchemaHash": "<sha256-of-canonical-input-schema>",
  "remoteDescriptionHash": "<sha256-of-remote-description>",
  "schemaDrifted": false,
  "pendingRemoteSchemaHash": null,
  "lastSyncedAt": "2026-11-30T10:00:00+08:00"
}
```

- 映射命名规则：`tool_code` 采用受控前缀 `mcp__{server_code}__{remote_tool_name}`（规范化并校验长度上限 128 与唯一性），避免不同 MCP Server 间同名工具冲突，也避免覆盖 `order_query`、`payment_log_query` 等内置工具。

### 4.3 快照与 V0.3 配置版本兼容

- **`AgentTaskExecutionSnapshot.ToolSnapshot`**：
  - 兼容历史 v1/v2 快照反序列化（无新增字段时按 `BUILTIN` 解释）；
  - 新增可选安全元数据字段：`toolType`（`BUILTIN` / `MCP`）、`mcpServerId`（可选字符串）、`mcpServerCode`（可选字符串）；**绝不写入 `endpointUrl`、`authType`、`secretRef`**。
  - 快照版本号在 `V1.0-B` 切片中评估保持 `agent-task-snapshot-v2`（向后兼容可选字段）或升为 `agent-task-snapshot-v3`，需在切片契约中冻结唯一方案。
- **`AgentConfigVersion`（V0.3）**：
  - 继续通过 `agent_tool_binding` 的 `toolIds` 捕获绑定关系；`AgentTaskSnapshotResolver.resolveConfiguration` 同步放开已启用只读 MCP 工具，使包含 MCP 工具的 Agent 可无缝发布配置版本并接入 Evaluation CLI。

---

## 5. 后端 API 规划草案

全部沿用 `/api/v1`、`Authorization: Bearer`、`ApiResponse` envelope 及 BIGINT 字符串 ID 规则。

### 5.1 MCP Server 管理接口（仅 `ADMIN`）

| 方法与路径 | 说明 |
| --- | --- |
| `GET /api/v1/mcp-servers` | 分页/列表查询受控 MCP Server（返回安全脱敏视图：含 `id`、`serverCode`、`name`、`transportType`、`endpointOriginMasked` 或受控展示地址、`authType`、`hasSecretRef`、`timeoutMs`、`status`、`lastSyncedAt`、`lastSyncStatus`、`toolCounts`，绝不返回 secret 值） |
| `POST /api/v1/mcp-servers` | 注册新的 Streamable HTTP MCP Server（执行 URL/SSRF 校验与 `secretRef` 存在性校验） |
| `GET /api/v1/mcp-servers/{serverId}` | 查看单个 MCP Server 详情 |
| `PUT /api/v1/mcp-servers/{serverId}` | 更新可编辑配置（名称、描述、endpoint、鉴权引用、超时、最大工具数；`serverCode` 不可修改） |
| `POST /api/v1/mcp-servers/{serverId}/enable` | 启用 Server |
| `POST /api/v1/mcp-servers/{serverId}/disable` | 禁用 Server（立即触发运行期熔断） |
| `POST /api/v1/mcp-servers/{serverId}/sync` | 同步远端工具（`initialize` + `tools/list`），返回 `{syncedAt, discoveredCount, createdCount, updatedCount, driftedCount, skippedCount, missingCount, items[]}` |
| `GET /api/v1/mcp-servers/{serverId}/tools` | 查询该 Server 映射的全部 `tool_definition`（含 `status`、`readonly`、`schemaDrifted`、`inputSchema` 等审核信息） |

### 5.2 工具审核与发现接口扩展

| 方法与路径 | 权限 | 说明 |
| --- | --- | --- |
| `GET /api/v1/tools` | 已登录用户 | 扩展返回当前可绑定工具列表（既有允许的 `BUILTIN` + 所属 Server `ACTIVE` 且自身 `ACTIVE` 且 `readonly=true` 且无未处理 drift 的 `MCP` 工具），DTO 安全新增 `mcpServerCode`、`mcpServerName`、`readonly`（不泄露 `config` / URL / secret） |
| `POST /api/v1/tools/{toolId}/enable` | `ADMIN` | 审核启用指定 MCP 工具（校验所属 Server `ACTIVE`、`readonly=true`、无未确认 drift、schema 合法） |
| `POST /api/v1/tools/{toolId}/disable` | `ADMIN` | 禁用指定 MCP 工具（紧急熔断；支持对已漂移工具下线） |
| `POST /api/v1/tools/{toolId}/accept-drift` | `ADMIN` | （可选，或合并进显式审核流程）确认采用同步到的新远端 schema 并更新 `implementationVersion`，同时保留历史任务快照不可变 |

### 5.3 既有 Agent 绑定与 Trace / Episode 投影扩展

- `GET/PUT /api/v1/agents/{agentId}/tool-bindings`：校验目标工具为可绑定的 `BUILTIN`（既有白名单）或已审核启用的只读 `MCP` 工具，总数上限沿用 `20`。
- `GET /api/v1/tasks/{taskId}/trace` 与 `GET /api/v1/tasks/{taskId}/episode`：在 tool snapshot 与 toolCall 投影中向后兼容地补充 `toolType`、`mcpServerCode`（历史记录缺省为 `BUILTIN` / `null`），不泄露远端地址或凭据。

### 5.4 新增稳定错误码草案

- `MCP_SERVER_NOT_FOUND` / `MCP_SERVER_DISABLED`
- `MCP_ENDPOINT_NOT_ALLOWED`（协议非法、主机不在 allowlist 或命中 SSRF 拦截）
- `MCP_SECRET_NOT_CONFIGURED`
- `MCP_SYNC_FAILED` / `MCP_PROTOCOL_ERROR`
- `MCP_SERVER_UNREACHABLE`
- `MCP_TOOL_SCHEMA_UNSUPPORTED` / `MCP_TOOL_SCHEMA_DRIFT`
- `MCP_TOOL_EXECUTION_FAILED` / `MCP_RESULT_TOO_LARGE`
- 复用既有 `TOOL_TIMEOUT`、`TOOL_DEFINITION_CHANGED`、`TOOL_ARGUMENT_INVALID`、`COMMON_FORBIDDEN`

---

## 6. 仓库内独立演示 MCP Server 规划

为保证本地开发、自动化验收与面试现场演示 100% 稳定可复现（不依赖不稳定第三方公网 MCP Server），在仓库内新增一个**独立、轻量的演示 MCP Server**（例如根目录 `demo-mcp-server/`，独立启动端口如 `18081`，标准 MCP Streamable HTTP 端点 `/mcp`）：

### 6.1 演示业务工具（与现有支付诊断场景无缝衔接）

现有支付诊断中，Agent 通过 `order_query` + `payment_log_query` + 支付规则知识库可以分析出订单超时，但往往缺失**支付渠道侧实时状态**。演示 MCP Server 提供 2 个只读工具：

1. `payment_channel_status_query`
   - 输入：`channelCode`（如 `ALIPAY` / `WECHAT_PAY` / `CARD_GW`）、可选 `windowMinutes`（1–1440）；
   - 输出：渠道健康状态（`HEALTHY` / `DEGRADED` / `OUTAGE`）、近期超时率、活跃故障公告与预计恢复时间。
2. `merchant_risk_policy_query`（辅助演示多工具场景）
   - 输入：`orderNo` 或 `merchantCode`；
   - 输出：只读风控规则命中摘要与核验建议。

这样在同一个支付失败诊断任务中，Agent 可以自然形成 **`RAG 知识检索 + BUILTIN 工具（订单/日志）+ MCP 外部工具（渠道状态/风控）`** 的混合编排链路。

### 6.2 受控验收故障注入模式（仅非生产测试配置开启）

演示 MCP Server 支持通过受控参数/测试专用配置模拟以下故障，供 `V1.0` 自动化验收使用：

- 慢响应（验证 `min(toolTimeout, serverTimeout, taskDeadline)` 与 V0.2-B 许可隔离）；
- 返回 MCP `isError = true` 业务错误与非法 JSON-RPC 响应；
- 返回超大内容（验证结果大小上限与安全截断）；
- 动态变更 `tools/list` 中工具的 `inputSchema`（验证 Rug Pull / schema drift 检测与运行期 `TOOL_DEFINITION_CHANGED` 拦截）。

---

## 7. 前端最小页面规划（简单但完整）

延续 [agentflow-hub-frontend-design.md](agentflow-hub-frontend-design.md) 风格：简洁的表格、表单、状态标签和抽屉，不做复杂流程编辑器；不泄露敏感字段；大整数 ID 一律字符串处理。

| 路由 / 页面 | 改动类型 | 核心功能 |
| --- | --- | --- |
| 顶部导航栏 | 扩展 | 新增 **MCP 工具**（`/mcp-servers`）导航入口 |
| `/mcp-servers` | 新增页面 | MCP Server 列表（`serverCode`、名称、传输协议固定 `STREAMABLE_HTTP`、状态、最近同步状态与时间、工具数）；`ADMIN` 可点击“注册 Server”打开简洁弹窗表单，支持启用/禁用与“同步工具”按钮（防重复点击、展示同步结果摘要）；非 `ADMIN` 展示明确只读/无权限提示 |
| `/mcp-servers/:serverId` | 新增页面 | Server 基本信息卡片（无明文密钥）、手动触发“同步工具”并查看同步报告、该 Server 映射工具表格（`toolCode`、远端工具名、只读标识、schema 漂移警示、当前 `ACTIVE/DISABLED` 状态、折叠查看 `inputSchema`）；`ADMIN` 可执行“启用 / 禁用”（及漂移后的确认） |
| `/agents/:agentId` | 改造既有页面 | 工具绑定区域不再硬编码仅显示 `order_query` 和 `payment_log_query`：展示后端 `GET /api/v1/tools` 返回的全部可绑定工具，并用明确标签区分 `BUILTIN` 与 `MCP`（附带 `mcpServerCode`）；保留跨保存草稿、失效绑定 ID 保留与既有校验规则 |
| `/tasks/:taskId` & `/tasks/:taskId/trace` | 改造既有页面 | 执行时间线与 Trace 的 Tool Calls Tab、Overview 工具快照中，为每个工具展示类型标签（`BUILTIN` / `MCP`）与来源 `mcpServerCode`；严禁展示 `endpointUrl`、Header 或任何凭据 |

---

## 8. 分片施工路线（严格分 3 片）

后续正式施工前，先在 `V1.0-slice-docs/` 中为各切片建立对应的 `*_PACKAGE_INTERFACE.md` 契约文档（含面试问答节），按以下顺序逐片推进与验收：

### `V1.0-A`：受控 MCP Server 管理、SSRF 防护、Streamable HTTP 同步与演示 Server 骨架

- **范围**：
  - `V24` migration（`mcp_server` + `tool_definition.mcp_server_id`）；
  - `demo-mcp-server` 独立轻量 Streamable HTTP 服务（含 2 个只读工具与测试故障模式）；
  - 后端 `mcp` 注册/更新/启停/同步接口、`ADMIN` 鉴权、URL allowlist + SSRF 防护、`secret_ref` 解析、`tools/list` 同步映射与 schema 子集校验、默认 `DISABLED` 与 drift 检测、工具审核启停接口。
- **不纳入**：暂不放开 `AgentBindingService`、`AgentTaskSnapshotResolver`、`ToolRuntime` MCP 执行与前端页面。
- **验收重点**：真实 disposable PostgreSQL + 真实 Streamable HTTP 回环演示 Server；验证正常同步、默认 `DISABLED`、不合法 schema 跳过、远端改 schema 触发 drift、SSRF 私网/metadata/302 重定向拦截、非 `ADMIN` 拒绝、响应无密钥泄漏。

### `V1.0-B`：Agent 绑定、快照冻结、`ToolRuntime` MCP 执行与全链路审计

- **范围**：
  - 放开 `AgentBindingService` 与 `AgentTaskSnapshotResolver`（含 `resolveConfiguration`），支持已启用只读 MCP 工具；
  - `DefaultToolRuntime` 引入 `ToolExecutorRouter` + `McpToolExecutor`；
  - 接入 V0.2-B `TaskExternalCallDeadline` 并发许可、组合超时截断、取消与迟到结果隔离；
  - MCP `tools/call` 结果标准化、大小截断、脱敏与 untrusted data 注入；
  - `tool_call_log` / `PublicTaskTraceResponse` / `TaskEpisodeResponse` 安全投影扩展与 V0.3 ConfigVersion 兼容。
- **验收重点**：真实 PostgreSQL + 真实 Streamable HTTP 演示 Server（含故障模式）；验证混合 `BUILTIN + MCP` 任务执行、Server/Tool 禁用即时熔断、运行期 schema 篡改触发 `TOOL_DEFINITION_CHANGED`、超时与取消迟到结果不污染终态、超大响应截断、`isError` 稳定错误分类，以及 V0.2-A/B、V0.3-A/B、V48 既有回归不退化。

### `V1.0-C`：前端最小 MCP 页面、浏览器回归与真实模型端到端验收

- **范围**：
  - `/mcp-servers`、`/mcp-servers/:serverId` 管理页；
  - `/agents/:agentId` 工具绑定页与 `/tasks/:taskId`、`/tasks/:taskId/trace` 的 MCP 标识改造；
  - 受控浏览器 E2E 验收（注册 Server → 同步工具 → 审核启用 → Agent 绑定 BUILTIN + MCP → 提交任务 → SSE/刷新恢复 → Trace 核对）；
  - 真实模型 + DashScope + Qdrant + BUILTIN + 真实演示 MCP Server 混合编排端到端验收；
  - V1.0 Release Gate 核对与发布说明。

---

## 9. V1.0 明确不做（Stop-the-line 边界）

以下能力明确不纳入 V1.0，出现需求漂移时必须先停线评审：

- `stdio` 传输协议或任何服务端拉起外部子进程的方式；
- MCP `Resources`、`Prompts`、`Sampling`、`Roots` 或动态全网 Server 自动发现；
- 写操作（`IDEMPOTENT_WRITE` / `NON_IDEMPOTENT_WRITE`）MCP 工具、自动重试与人工审批状态机（`WAITING_APPROVAL`）；
- 通用可配置 `ToolPolicy` / `PolicyGuard` 规则引擎；
- 旧版 V1.0 归档中的通用后端基建（PDF、MinIO、RabbitMQ、多实例部署、用户级限流、Evaluation UI、Redis 限流等）；
- 回改 `V1–V23` 已应用 Flyway migration。

---

## 10. V1.0 Release Gate（完成标准）

只有同时满足以下条件，才能宣称新 V1.0 完成并打 `v1.0` tag：

1. `V24` 迁移与 `V1–V23` 向后兼容验证通过，历史 Task / Trace / Episode / ConfigVersion 读取无回归；
2. 独立演示 MCP Server 通过标准 Streamable HTTP 协议运行，支持真实 `initialize`、`tools/list`、`tools/call`；
3. 安全护栏全部通过自动化验收：仅 `ADMIN` 可管理/审核、SSRF 与非法协议拦截、凭据仅走 `secret_ref` 且零泄漏、新同步工具默认 `DISABLED`、schema drift 检测与运行期 `TOOL_DEFINITION_CHANGED` 生效、禁用 Server/Tool 立即熔断；
4. 运行时可靠性通过自动化验收：MCP 工具受 V0.2-B 并发许可/超时/取消与迟到写入隔离保护，大响应截断与脱敏生效；
5. 前端 `/mcp-servers`、`/mcp-servers/:serverId`、Agent 绑定页和 Trace 页在真实浏览器回归中完整通过；
6. 至少完成一次**真实模型 + DashScope + Qdrant + BUILTIN（`order_query`、`payment_log_query`）+ 真实演示 MCP Server（`payment_channel_status_query`）**的混合编排端到端验收，证明回答引用有效、Trace 与 Episode 完整可回查；
7. 既有核心回归（V0.2-A/B、V0.3-A/B 工程测试、V48 失败恢复矩阵、前端单测与构建）无退化。
