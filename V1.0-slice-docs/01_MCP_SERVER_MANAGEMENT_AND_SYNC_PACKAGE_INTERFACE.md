# V1.0-A 施工契约：受控 MCP Server 管理、同步与演示服务

> 文档日期：2026-11-30。
> 审查基线：`v0.3-baseline`（`ee4d789`）；已应用 migration `V1–V23` 保持不可变。
> 状态：**V1.0-A 实现与受控验收已完成（单元 + 真实临时 PostgreSQL 18 + 真实回环 `demo-mcp-server` 均已通过）**；不包含 V1.0-B（Agent 绑定/快照/`ToolRuntime` MCP `tools/call` 执行/`GET /api/v1/tools` MCP 发现）或 V1.0-C（前端页面/浏览器 E2E/真实模型 + DashScope + Qdrant 混合编排）。本文冻结 V1.0-A 的接口、数据、安全与验收口径，并在 §6.1 归档实际执行证据；V1.0-B/V1.0-C 仍未实现、未验收。
> 契约来源：[V1.0 MCP 规划](../spec-docs/agentflow-hub-v1-mcp-plan.md) 与已落盘的 [V24 migration](../backend/src/main/resources/db/migration/V24__create_mcp_server_and_tool_link.sql)。
> 分片顺序：先完成 V1.0-A 的注册、同步、审核与安全护栏；Agent 绑定与执行留给 V1.0-B，前端与真实模型 E2E 留给 V1.0-C。

## 1. 目标与切片边界

V1.0-A 的目标是让 `ADMIN` 能够在一个受控、可审计、可防漂移的边界内注册外部 MCP Server，把远端只读工具同步为平台 `tool_definition(type='MCP')`，并在审核后显式启用。该切片证明“外部协议工具可以安全进入平台工具注册表”，但不证明模型已经可以绑定或执行它们。

### 1.1 纳入 V1.0-A

- `V24` migration：新增 `mcp_server`，并为 `tool_definition` 增加 `mcp_server_id`、一致性约束、远端工具局部唯一索引与查询索引。
- `ADMIN` 专属的 MCP Server 注册、列表、详情、更新、启用、禁用、同步、查询映射工具接口。
- 仅 `STREAMABLE_HTTP` 的同步客户端：真实执行 `initialize` + `tools/list`，不执行 `tools/call`。
- URL/SSRF 防护、部署级 allowlist、DNS 解析后 IP 复检、回环白名单、禁止重定向。
- `secret_ref` 受控解析：只接受平台约定前缀，不持久化、不返回、不记录明文凭据。
- 远端 `inputSchema` 的受控 JSON Schema 子集校验、只读注解校验、默认 `DISABLED`、drift 检测、缺失工具标记。
- MCP 工具审核接口：`enable`、`disable`、`accept-drift`。
- 仓库内独立轻量 `demo-mcp-server`，含两个只读工具与默认关闭的测试故障控制。
- 单元测试、真实临时 PostgreSQL 18 验收、真实回环演示 Server 验收。

### 1.2 明确不纳入 V1.0-A，留待后续切片

- **V1.0-B**：`AgentBindingService` 放开 MCP 工具绑定、`AgentTaskSnapshotResolver` 放开 MCP 工具快照解析、`ToolRuntime`/`McpToolExecutor` 的 MCP `tools/call` 执行、V0.2-B 外部调用许可/超时/取消、`tool_call_log`/Trace/Episode 的 MCP 投影、`GET /api/v1/tools` 的 MCP 发现扩展。
- **V1.0-C**：前端 `/mcp-servers` 管理页、Agent 绑定页与 Trace 页改造、浏览器 E2E、真实模型 + DashScope + Qdrant + BUILTIN + 演示 MCP Server 混合编排验收、V1.0 Release Gate。
- **Stop-the-line 能力**：`stdio` 或任何服务端拉起子进程的传输；MCP `Resources`/`Prompts`/`Sampling`/`Roots`；写操作工具、自动重试、人工审批状态机；通用 `ToolPolicy` 规则引擎；回改 `V1–V23` migration。

### 1.3 本切片的准入事实

V1.0-A 可以持久化 MCP 工具，但不会让普通用户看到、绑定或执行它们。`GET /api/v1/tools` 在本切片维持既有行为：只返回 `status='ACTIVE'` 的 `BUILTIN` 工具；MCP 工具发现扩展属于 V1.0-B。

## 2. `V24` 数据模型契约

`V24` 只新增 `mcp_server`、扩展 `tool_definition` 并建立约束/索引；不 seed 任何 MCP Server 或 MCP 工具，所有 Server 均由 `ADMIN` 在运行期注册。

### 2.1 `mcp_server`

| 列 | 类型/默认 | 约束与语义 |
| --- | --- | --- |
| `id` | `BIGINT PRIMARY KEY` | 对外以字符串返回。 |
| `server_code` | `VARCHAR(64) NOT NULL` | 全局唯一；必须匹配 `^[a-z][a-z0-9_-]{1,63}$` 且不含连续双下划线 `__`；注册后不可原地改名。 |
| `name` | `VARCHAR(128) NOT NULL` | `btrim(name)` 后不得为空。 |
| `description` | `TEXT NOT NULL DEFAULT ''` | 可为空字符串。 |
| `transport_type` | `VARCHAR(32) NOT NULL` | 仅允许 `STREAMABLE_HTTP`。 |
| `endpoint_url` | `VARCHAR(512) NOT NULL` | `btrim` 后不得为空；还必须满足 §3 的 URL/SSRF 契约。 |
| `auth_type` | `VARCHAR(32) NOT NULL DEFAULT 'NONE'` | 仅 `NONE` / `BEARER_TOKEN` / `API_KEY_HEADER`。 |
| `auth_header_name` | `VARCHAR(64)` | 仅 `API_KEY_HEADER` 时非空且 `btrim` 后非空；其余必须为 `NULL`。 |
| `secret_ref` | `VARCHAR(128)` | `NONE` 时必须为 `NULL`；其余鉴权方式必须非空且 `btrim` 后非空。只存引用名，不存明文。 |
| `timeout_ms` | `INTEGER NOT NULL DEFAULT 5000` | `BETWEEN 500 AND 30000`。 |
| `max_tools` | `INTEGER NOT NULL DEFAULT 32` | `BETWEEN 1 AND 100`。 |
| `status` | `VARCHAR(32) NOT NULL DEFAULT 'ACTIVE'` | 仅 `ACTIVE` / `DISABLED`；这是 Server 准入状态，不替代工具级审核。 |
| `last_synced_at` | `TIMESTAMPTZ` | 最近一次同步时间；未同步为 `NULL`。 |
| `last_sync_status` | `VARCHAR(32)` | `NULL` / `SUCCESS` / `PARTIAL` / `FAILED`。 |
| `last_sync_error` | `VARCHAR(500)` | 脱敏后的安全摘要，不得包含 URL 凭据、Header 值或密钥。 |
| `created_by` | `BIGINT NOT NULL` | 外键 `REFERENCES app_user(id)`。 |
| `created_at` | `TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP` | 创建时间。 |
| `updated_at` | `TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP` | 更新时间。 |
| `deleted_at` | `TIMESTAMPTZ` | 软删除；非空表示不可见且不可再同步/启用。 |

约束与索引必须与 `V24` 完全一致：

- `uk_mcp_server_server_code UNIQUE (server_code)`；
- `fk_mcp_server_created_by FOREIGN KEY (created_by) REFERENCES app_user(id)`；
- `ck_mcp_server_server_code_format`、`ck_mcp_server_name_not_blank`、`ck_mcp_server_transport_type`、`ck_mcp_server_endpoint_url_not_blank`、`ck_mcp_server_auth_type`、`ck_mcp_server_auth_consistency`、`ck_mcp_server_timeout_ms`、`ck_mcp_server_max_tools`、`ck_mcp_server_status`、`ck_mcp_server_last_sync_status`；
- `idx_mcp_server_status_created ON mcp_server (status, created_at DESC, id DESC) WHERE deleted_at IS NULL`。

鉴权一致性由数据库强制：

```text
(auth_type = 'NONE'          AND auth_header_name IS NULL AND secret_ref IS NULL)
OR
(auth_type = 'BEARER_TOKEN'  AND auth_header_name IS NULL AND secret_ref 非空)
OR
(auth_type = 'API_KEY_HEADER' AND auth_header_name 非空 AND secret_ref 非空)
```

### 2.2 `tool_definition` 扩展

`V24` 对既有 `tool_definition` 只做以下增量：

- 新增 `mcp_server_id BIGINT NULL`，外键 `REFERENCES mcp_server(id)`。
- `ck_tool_definition_mcp_server_consistency`：`type='MCP'` 必须有 `mcp_server_id`；非 `MCP` 必须没有 `mcp_server_id`。
- `ck_tool_definition_mcp_remote_tool_name`：`type='MCP'` 时 `config ? 'remoteToolName'`，且其 JSON 类型为字符串、`btrim` 后非空。
- `uk_tool_definition_mcp_remote_tool UNIQUE (mcp_server_id, (config->>'remoteToolName')) WHERE type='MCP' AND deleted_at IS NULL`：同一 Server 下远端工具名唯一。
- `idx_tool_definition_mcp_server ON tool_definition (mcp_server_id, created_at ASC, id ASC) WHERE mcp_server_id IS NOT NULL AND deleted_at IS NULL`。

### 2.3 `tool_definition.config` 的 MCP 字段契约

`type='MCP'` 时，`config` 至少包含以下字段；数据库只强制 `remoteToolName` 的存在与类型，其余字段由同步/审核服务维护：

| 字段 | 类型 | 语义 |
| --- | --- | --- |
| `remoteToolName` | string，非空 | 远端 `tools/list` 返回的原始工具名；与 `mcp_server_id` 组成局部唯一键。 |
| `readonly` | boolean | 必须为 `true` 才允许启用；来源为远端注解审核结果。 |
| `implementationVersion` | string | 形如 `mcp-v1:<short-hash>`；`accept-drift` 后更新，历史任务快照不回写。 |
| `remoteSchemaHash` | string | 规范化 `inputSchema` 的 SHA-256。 |
| `remoteDescriptionHash` | string | 远端 `description` 的 SHA-256。 |
| `schemaDrifted` | boolean | 再次同步发现 schema/description 变化时为 `true`；不得静默覆盖已启用契约。 |
| `pendingRemoteSchemaHash` | string/null | drift 后暂存的新 schema hash，等待 `accept-drift`。 |
| `lastSyncedAt` | string | 最近一次观察到该工具的时间，使用可解析的 ISO-8601 时间。 |
| `remoteMissing` | boolean | 远端本次 `tools/list` 缺失时为 `true`；工具不硬删除，保持可审计。 |

平台 `tool_code` 使用受控前缀 `mcp__{server_code}__{remote_tool_name}`，规范化后校验长度上限 128 与全局唯一，避免覆盖 `order_query`、`payment_log_query` 等内置工具。

## 3. 安全与治理不变量

以下均为 V1.0-A 的冻结契约；实现必须逐条满足，真实 PostgreSQL/回环验收必须覆盖。

1. **`ADMIN` RBAC 双校验**
   - 所有 `/api/v1/mcp-servers/**` 管理接口和 `/api/v1/tools/{toolId}/enable|disable|accept-drift` 仅允许 `ADMIN`。
   - 第一层由 Spring Security 建立身份并拦截未认证请求；第二层由 Controller/Service 显式校验当前用户角色，不能只依赖路径匹配。
   - 未认证返回 `401 / AUTH_UNAUTHENTICATED`；已认证但非 `ADMIN` 返回 `403 / AUTH_ACCESS_DENIED`。两层拒绝都使用统一 `ApiResponse` envelope，不泄露资源是否存在。
   - `GET /api/v1/tools` 仍对已登录用户开放，但 V1.0-A 只返回 `ACTIVE` 的 `BUILTIN` 工具。

2. **仅 `STREAMABLE_HTTP`，禁止 `stdio`**
   - API、DTO、Service 与数据库约束都只接受 `STREAMABLE_HTTP`。
   - 不实现、不兜底、不通过“命令 + 参数”启动任何外部进程；`stdio`、子进程、shell 解释器均属于停线项。

3. **SSRF、Allowlist、DNS 复检与地址族边界**
   - 只允许 `http` / `https`；生产部署可要求 `https`。禁止 URL 中出现 userinfo、query、fragment。
   - 主机必须命中部署级 allowlist（如 `agentflow.mcp.allowed-hosts`）；回环地址只有在显式开启最窄本地白名单（如 `agentflow.mcp.allow-loopback-for-local`，并限定 host/port）时才允许。
   - 发起 `initialize` / `tools/list` 前必须解析 URL 并对全部解析结果（A/AAAA）做 IP 校验，连接前再次复检 DNS，防止 DNS rebinding。
   - 拒绝私网 `10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、链路本地与云 metadata `169.254.0.0/16`、未指定地址、多播地址，以及 IPv4-mapped IPv6 等可绕过形式。
   - 不自动跟随 3xx 重定向；任何 3xx 都按同步失败处理，防止 302 绕过 SSRF 校验。

4. **`secret_ref` 受控解析与零明文泄漏**
   - `secret_ref` 只允许解析平台配置前缀 `agentflow.mcp.secrets.*` 或环境变量前缀 `AGENTFLOW_MCP_SECRET_*`；不得读取任意环境变量、任意文件或任意配置键。
   - 解析后的密钥只在内存中用于出站请求；不得写入数据库、日志、Trace、SSE、Episode、错误消息或 API 响应。
   - API 只返回 `hasSecretRef` 等布尔/引用存在性信息，不回显 `secret_ref` 解析值；缺失或非法引用返回稳定错误码，不输出底层配置内容。
   - `endpoint_url`、鉴权 Header 名与任何凭据不得进入模型 Prompt 或公开投影。

5. **受控 JSON Schema 子集与只读注解**
   - 同步时只接受与 `ToolArgumentValidator` 对齐的子集：顶层 `type=object`；`properties`、`required`、`additionalProperties`；`string` 的 `minLength`/`maxLength`/`enum`；`integer` 的 `minimum`/`maximum`；同质字符串数组及 `minItems`/`maxItems`；顶层仅 `required` 的 `anyOf`；`description` 仅作为说明元数据。
   - 明确拒绝 `number`、`$ref`、`contains`、`uniqueItems`、嵌套 `anyOf` 及其他未列入白名单的关键字。不合规工具必须跳过并记录安全原因，不得创建为可启用工具。
   - 远端工具必须满足 `annotations.readOnlyHint == true && annotations.destructiveHint != true`；否则跳过，不能仅凭名称或描述推断只读。

6. **默认 `DISABLED`、Rug Pull/drift 自动降级**
   - 新同步发现的 MCP 工具默认 `status='DISABLED'`，必须由 `ADMIN` 审核后显式 `enable`。
   - 已存在工具再次同步时，若 `remoteDescriptionHash` 或 `remoteSchemaHash` 变化：设置 `schemaDrifted=true`、保存 `pendingRemoteSchemaHash`，并自动降级为 `DISABLED`；禁止静默覆盖已启用工具的 `input_schema`/契约。
   - 只有 `accept-drift` 可以采纳新 schema 并更新 `implementationVersion`；采纳后仍保持 `DISABLED`，需再次显式 `enable`。`accept-drift` 只处理 pending schema，不会清除 `remoteMissing=true`。
   - 已持久化的 `ACTIVE` 工具再次同步时，若远端把它改为非只读、schema 不再属于受控子集，或 description 为空/超长，`McpToolSyncService` 不能沿用“仅 hash 漂移”路径保留其可启用性，而是立即降级为 `DISABLED`、置 `schemaDrifted=true`、清空 `pendingRemoteSchema`/`pendingRemoteSchemaHash`，同步 item 记为 `SKIPPED`；该状态不能通过 `accept-drift` 采纳，也不能在远端恢复为合法只读工具前重新 `enable`。
   - 远端本次缺失的已映射工具不硬删除，标记 `remoteMissing=true` 并降级为 `DISABLED`；`missingCount` 在同步结果中可见。`accept-drift` 不改变 `remoteMissing`，缺失工具需在远端重新出现后由正常同步恢复。
   - 禁用 Server 或工具是紧急熔断事实；V1.0-A 持久化该状态，V1.0-B 由 `ToolRuntime` 在运行期兑现即时拒绝。

7. **外部 I/O 不持有数据库事务与 256 KiB 硬上限**
   - `initialize`/`tools/list` 等外部网络 I/O 必须在数据库事务之外执行；同步采用“短读快照 -> 外部 I/O -> 短写事务”的顺序，避免长事务与连接占用。
   - 单次 MCP 响应体硬上限为 256 KiB（262144 bytes，与 `TracePayloadProperties.largeMaxBytes` 对齐）；超限直接失败，不解析半截内容、不写入部分工具。
   - V1.0-A 的 MCP 工具固定 `retryCount=0`；本切片不实现自动重试。

## 4. REST API 精确契约与错误码表

### 4.1 通用约定

- 路径前缀 `/api/v1`；认证使用 `Authorization: Bearer <token>`。
- 所有响应使用既有 `ApiResponse<T>` envelope：`{code,message,data,traceId,timestamp}`；BIGINT ID 以字符串返回。
- 除 `GET /api/v1/tools` 外，本节接口均要求 `ADMIN`。
- 请求/响应不得包含明文密钥；`secretRef` 只作为写入输入，不回显解析值。

### 4.2 8 个 `/api/v1/mcp-servers` 接口

| 方法与路径 | 请求 | 成功响应 `data` |
| --- | --- | --- |
| `GET /api/v1/mcp-servers` | `page`（默认 1）、`pageSize`（默认 20，最大 100）、可选 `status`、`keyword` | `PageResult<McpServerView>` |
| `POST /api/v1/mcp-servers` | `CreateMcpServerRequest` | `McpServerView` |
| `GET /api/v1/mcp-servers/{serverId}` | 路径 `serverId` | `McpServerView` |
| `PUT /api/v1/mcp-servers/{serverId}` | `UpdateMcpServerRequest` | `McpServerView` |
| `POST /api/v1/mcp-servers/{serverId}/enable` | 空 body | `McpServerView`（幂等） |
| `POST /api/v1/mcp-servers/{serverId}/disable` | 空 body | `McpServerView`（幂等） |
| `POST /api/v1/mcp-servers/{serverId}/sync` | 空 body | `McpSyncResult` |
| `GET /api/v1/mcp-servers/{serverId}/tools` | 路径 `serverId` | `List<McpToolView>` |

`McpServerView` 安全字段：`id`、`serverCode`、`name`、`description`、`transportType`（固定 `STREAMABLE_HTTP`）、`endpointUrl`（仅 `ADMIN` 可见；不含 userinfo/query/fragment）、`authType`、`authHeaderName`（仅 `API_KEY_HEADER` 返回）、`hasSecretRef`、`timeoutMs`、`maxTools`、`status`、`lastSyncedAt`、`lastSyncStatus`、`lastSyncError`（脱敏）、`createdAt`、`updatedAt`、`toolCounts{total,active,disabled,drifted,missing}`。绝不返回 `secret_ref` 解析值。

`CreateMcpServerRequest`：`serverCode`、`name`、`description`、`transportType`、`endpointUrl`、`authType`、`authHeaderName`、`secretRef`、`timeoutMs`、`maxTools`。`UpdateMcpServerRequest` 同字段但 `serverCode` 不可修改；修改 `serverCode` 返回 `MCP_SERVER_CODE_IMMUTABLE`。

`McpSyncResult`：`syncedAt`、`discoveredCount`、`createdCount`、`updatedCount`、`driftedCount`、`skippedCount`、`missingCount`、`items[]`。每个 item 至少包含 `remoteToolName`、`toolCode`、`action`（`CREATED`/`UPDATED`/`DRIFTED`/`SKIPPED`/`MISSING`/`UNCHANGED`）、`status`、`readonly`、`schemaDrifted`、`reason`（安全摘要，可为 `null`）。

同步状态：无跳过、无 drift、无缺失为 `SUCCESS`；存在跳过/drift/缺失但同步整体完成为 `PARTIAL`；协议、网络、鉴权、响应超限等整体失败为 `FAILED`。`DISABLED` Server 仍允许 `ADMIN` 执行同步以审核工具；同步不会执行 `tools/call`。

已持久化的 `ACTIVE` 工具若在再次同步时被远端改为非只读、schema 不符合受控子集，或 description 为空/超长，同步会立即把它降级为 `DISABLED`，置 `schemaDrifted=true` 并清空 `pendingRemoteSchema`/`pendingRemoteSchemaHash`；此时 `accept-drift` 因无 pending schema 返回 `MCP_TOOL_NOT_DRIFTED`，工具也不能重新 `enable`，直到远端恢复为合法只读工具并由后续同步消除 drift。

`McpToolView`：`id`、`toolCode`、`name`、`description`、`type`（固定 `MCP`）、`remoteToolName`、`status`、`readonly`、`schemaDrifted`、`remoteMissing`、`implementationVersion`、`inputSchema`、`lastSyncedAt`、`createdAt`、`updatedAt`。

### 4.3 3 个 `/api/v1/tools/{toolId}/...` 审核接口

| 方法与路径 | 请求 | 成功响应 `data` | 关键校验 |
| --- | --- | --- | --- |
| `POST /api/v1/tools/{toolId}/enable` | 空 body | `McpToolView` | 工具必须存在且为 `MCP`；所属 Server `ACTIVE` 且未删除；`readonly=true`；无未处理 drift；schema 合法。 |
| `POST /api/v1/tools/{toolId}/disable` | 空 body | `McpToolView` | 工具必须存在且为 `MCP`；幂等。 |
| `POST /api/v1/tools/{toolId}/accept-drift` | 空 body | `McpToolView` | 必须存在未处理 drift；采纳 pending schema/hash，更新 `implementationVersion`，清除 drift；工具保持 `DISABLED`。不改变 `remoteMissing`；被远端改为非只读/非法 schema/空描述而降级且无 pending schema 的工具返回 `MCP_TOOL_NOT_DRIFTED`，无法借此恢复。 |

`GET /api/v1/tools` 在 V1.0-A 维持既有行为：只返回 `status='ACTIVE'` 的 `BUILTIN` 工具，不返回 `MCP` 工具，也不新增 MCP 发现字段；扩展留待 V1.0-B。

### 4.4 错误码与 HTTP 状态码

| 错误码 | HTTP | 触发场景 |
| --- | --- | --- |
| `AUTH_UNAUTHENTICATED` | 401 | 缺失、无效或过期 Bearer token。 |
| `AUTH_ACCESS_DENIED` | 403 | 已认证但非 `ADMIN`；Security 层与 Service 层双校验统一返回。 |
| `COMMON_PARAM_INVALID` | 400 | 分页、路径参数、枚举或字段格式非法。 |
| `COMMON_REQUEST_BODY_INVALID` | 400 | 请求体缺失或无法解析。 |
| `COMMON_NOT_FOUND` | 404 | 路由或资源不存在且不适用更具体错误码。 |
| `MCP_SERVER_NOT_FOUND` | 404 | `serverId` 不存在或已软删除。 |
| `MCP_SERVER_DISABLED` | 409 | 在 Server `DISABLED` 时尝试启用其工具等需要 Server `ACTIVE` 的操作。 |
| `MCP_SERVER_CODE_ALREADY_EXISTS` | 409 | 注册时 `serverCode` 冲突。 |
| `MCP_SERVER_CODE_IMMUTABLE` | 400 | `PUT` 尝试修改 `serverCode`。 |
| `MCP_ENDPOINT_NOT_ALLOWED` | 400 | 协议非法、userinfo/query/fragment、主机不在 allowlist、命中 SSRF/私网/metadata/回环规则或发生 3xx。 |
| `MCP_SECRET_REF_INVALID` | 400 | `secret_ref` 不匹配 `agentflow.mcp.secrets.*` / `AGENTFLOW_MCP_SECRET_*` 前缀。 |
| `MCP_SECRET_NOT_CONFIGURED` | 400 | 引用合法但部署中不存在对应密钥配置。 |
| `MCP_SYNC_IN_PROGRESS` | 409 | 同一 Server 已有同步在执行。 |
| `MCP_SYNC_FAILED` | 502 | 同步整体失败且不属于更具体协议/网络分类。 |
| `MCP_PROTOCOL_ERROR` | 502 | `initialize`/`tools/list` 响应不是合法 JSON-RPC/MCP，或版本/结构不符合契约。 |
| `MCP_SERVER_UNREACHABLE` | 502 | 连接失败、DNS 失败、超时或上游不可达。 |
| `MCP_TOOL_SCHEMA_UNSUPPORTED` | 422 | 工具 schema 不在受控子集内，或在审核启用时仍不合法。 |
| `MCP_TOOL_SCHEMA_DRIFT` | 409 | 工具存在未处理 drift，禁止启用；需先 `accept-drift`。 |
| `MCP_TOOL_NOT_MCP` | 409 | 对非 `MCP` 工具调用 MCP 审核接口。 |
| `MCP_TOOL_NOT_ENABLEABLE` | 409 | 工具非只读、所属 Server 不满足准入或其他审核条件不成立。 |
| `MCP_TOOL_NOT_DRIFTED` | 409 | 对没有未处理 drift 的工具调用 `accept-drift`。 |
| `MCP_RESULT_TOO_LARGE` | 502 | 同步响应体超过 256 KiB；V1.0-A 不解析半截内容。 |
| `TOOL_NOT_FOUND` | 404 | 复用既有错误码：`toolId` 不存在。 |
| `TOOL_ARGUMENT_INVALID` | 400 | 复用既有错误码；V1.0-B 的 MCP 参数校验预留。 |
| `TOOL_DEFINITION_CHANGED` | 409 | 复用既有错误码；V1.0-B 运行期快照 hash 不一致预留。 |
| `MCP_TOOL_EXECUTION_FAILED` | 502 | V1.0-B 预留；V1.0-A 不执行 `tools/call`。 |

所有错误响应不得包含 `endpoint_url` 中的凭据、Header 值、`secret_ref` 解析值、上游原始响应体或堆栈。

## 5. `demo-mcp-server` 独立演示服务契约

`demo-mcp-server` 是仓库内独立、仅依赖 Python 3 标准库的轻量 MCP Streamable HTTP 服务，用于本地开发和受控验收；它不是生产服务，也不属于后端构建产物。

- 默认绑定 `127.0.0.1:18081`；MCP 端点 `POST /mcp`；健康检查 `GET /health`；协议版本 `2025-03-26`。
- 只提供只读工具：
  - `payment_channel_status_query`：输入 `channelCode`（`ALIPAY`/`WECHAT_PAY`/`CARD_GW`）与可选 `windowMinutes`（1–1440），输出渠道健康状态、超时率、故障摘要与预计恢复时间。
  - `merchant_risk_policy_query`：输入 `orderNo` 或 `merchantCode`，输出只读风险等级、规则命中与核验建议。
- 支持可选 Bearer Token 和/或 API Key Header；两者都配置时任一匹配即可。比较使用 `hmac.compare_digest`，避免普通字符串比较的时序差异。
- 支持 `initialize`、`tools/list`、`tools/call` 与通知返回 `202`；请求 `Accept: text/event-stream` 时返回单条 SSE `event: message`。
- 测试故障控制默认关闭；关闭时 `/_test/faults` 与 `/_test/reset` 返回 `404`。只有显式 `--enable-fault-controls` 或 `DEMO_MCP_ENABLE_FAULT_CONTROLS=true` 才开放。

故障控制契约：

| 故障键 | 值类型 | 行为 |
| --- | --- | --- |
| `schemaDrift` | boolean | 修改支付工具描述与 `inputSchema`，用于 drift 验收。 |
| `includeUnsupportedTool` | boolean | 追加不支持 schema 的工具与写工具，用于跳过验收。 |
| `omitTools` | boolean 或 string[] | `true` 省略全部工具；列表只省略列出的工具名。 |
| `isErrorTool` | boolean 或 string[] | `true` 让全部 `tools/call` 返回 `isError=true`；列表只让列出的工具返回错误。 |
| `invalidJsonRpc` | boolean | 返回非 JSON-RPC 内容且 HTTP 200。 |
| `oversizedBytes` | integer | 将响应体填充到指定字节数以上，用于 256 KiB 上限验收。 |
| `delayMs` | integer | 分步 sleep 延迟响应，用于超时/取消边界验收。 |
| `redirectTo` | string | 返回 HTTP 302 与指定 `Location`，用于禁止重定向验收。 |
| `sseResponse` | boolean | 强制 SSE 响应。 |

## 6. 验收矩阵（A01–A09）与证据口径

证据必须分层记录，不能把单元测试、真实临时 PostgreSQL、回环演示 Server 与尚未执行的后续切片混为一谈。

| ID | 验收点 | 证据层级 | 当前状态 |
| --- | --- | --- | --- |
| A01 | `V24` 表、列、CHECK、外键、局部唯一索引与查询索引与契约一致；不 seed、不改 `V1–V23`、不动无关表。 | 单元测试（migration SQL 契约） | 已通过：`V24McpMigrationContractTest` 等纳入 999 项后端单测全绿。 |
| A02 | 真实临时 PostgreSQL 18 从空库应用 `V1–V24`；验证 `server_code` 格式、鉴权一致性、超时/工具数边界、`tool_definition` 一致性与局部唯一索引。 | 真实临时 PG18 | 已通过：`V10AMcpServerPostgresIntegrationTest` 7/7。 |
| A03 | 演示 Server 真实回环：`/health`、`initialize`、`tools/list`、`tools/call`、Bearer/API Key、SSE、故障控制默认关闭；`omitTools`/`isErrorTool` 同时支持布尔与工具名列表。 | 单元测试 + 回环演示 Server | 已通过：`demo-mcp-server` 22/22 真实回环。 |
| A04 | `ADMIN` 可注册、列表、详情、更新、启用、禁用；非 `ADMIN` 在 Security 与 Service 两层均被 `403 AUTH_ACCESS_DENIED` 拒绝；未认证为 `401`。 | 单元/集成测试 + 真实 PG | 已通过：后端单测 + `V10AMcpServerPostgresIntegrationTest` 7/7。 |
| A05 | SSRF/Allowlist：私网、链路本地/metadata、未允许回环、IPv4-mapped IPv6、userinfo/query/fragment、3xx 重定向均被拒绝；允许的回环白名单可正常同步；DNS 复检生效。 | 单元测试 + 真实回环 | 已通过：SSRF/allowlist 单测 + 真实回环演示 Server 22/22。 |
| A06 | `secret_ref` 仅从 `agentflow.mcp.secrets.*` / `AGENTFLOW_MCP_SECRET_*` 解析；缺失/非法前缀稳定报错；数据库、API、日志、错误与同步结果无明文密钥。 | 单元/集成测试 + 真实 PG | 已通过：`McpSecretResolver` 单测 + 真实 PG18/回环验收。 |
| A07 | 同步真实演示 Server：两个只读工具被映射，默认 `DISABLED`，`config` 哈希/版本字段完整，局部唯一索引生效，同步计数与 `SUCCESS` 状态一致。 | 真实 PG18 + 回环演示 Server | 已通过：`V10AMcpServerPostgresIntegrationTest` 7/7。 |
| A08 | Schema 治理：不支持 schema 与写工具被跳过；远端改 schema 触发 drift 并自动降级，不静默覆盖；缺失工具标 `remoteMissing=true` 不硬删；`accept-drift` 后仍需显式 `enable`。 | 真实 PG18 + 回环演示 Server | 已通过：7/7；含 Rug Pull 降级修复。 |
| A09 | `GET /api/v1/tools` 仍只返回 `ACTIVE` 的 `BUILTIN`；三个工具审核接口仅 `ADMIN`；同步外部 I/O 不持有 DB 事务；超过 256 KiB 的响应失败且不落部分数据。 | 单元/集成测试 + 真实 PG18 | 已通过：后端单测 + `V10AMcpServerPostgresIntegrationTest` 7/7。 |

证据口径：

- **单元测试**只能证明 SQL 契约、校验逻辑、错误映射和演示 Server 行为，不代表真实数据库约束或真实 HTTP 回环已经通过。
- **真实临时 PostgreSQL 18**必须使用 disposable 实例，记录 migration 版本、约束失败用例和清理结果。
- **回环演示 Server**必须走真实 Streamable HTTP 与真实 DNS/URL 校验路径，不能用 mock client 代替 SSRF/重定向验收。
- **未纳入本切片的验收**：V1.0-B 的 Agent 绑定、快照、`ToolRuntime` 执行、超时/取消、Trace/Episode MCP 投影；V1.0-C 的前端、浏览器 E2E、真实模型 + DashScope + Qdrant 端到端；均不得在 V1.0-A 中宣称通过。

### 6.1 已执行验收结果与失败修复记录

以下仅为实际执行并复核过的结果，未执行项不得据此推断。

- `bash scripts/v10a-mcp-acceptance.sh`：
  - 首轮（`/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v10a-mcp.fj5Eed`）：`demo-mcp-server` 22/22 通过；`V10AMcpServerPostgresIntegrationTest` 7/7 因脚本未传 `-Dagentflow.task.recovery.lock-path` 触发 V0.2-A `TaskExecutionProcessLock` 启动拒绝。补齐参数后复验。
  - 复验通过（`/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v10a-mcp.5thrpc`）：`demo-mcp-server` **22/22 通过**（11.119s）；`V10AMcpServerPostgresIntegrationTest` **7/7 通过**（0 failures / 0 errors / 0 skipped），覆盖 A02、A04–A09。
- 默认后端全量单测（`JAVA_HOME=/Users/xavier/Library/Java/JavaVirtualMachines/ms-21.0.11/Contents/Home mvn -f backend/pom.xml -DargLine=-javaagent:/Users/xavier/.m2/repository/org/mockito/mockito-core/5.17.0/mockito-core-5.17.0.jar test`）：**999 项**（909 通过、90 项 opt-in 真实 PG 用例跳过、0 failures / 0 errors）。其中全部 V1.0-A 后端单测（含 `V24McpMigrationContractTest`、SSRF/allowlist、`McpSecretResolver`、`StreamableHttpMcpClient`、`McpToolSchemaValidator`、Mapper、Service、Controller 及 `ToolArgumentValidator` enum）在零真实 socket 条件下全绿。
- 既有 V0.1–V0.3 真实 PostgreSQL 18 回归（`bash scripts/v03a-postgres-acceptance.sh`）：
  - 首轮（`/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v03a-postgres.KVv91d`）：9/10 类（89/89）通过，仅 `AgentExecutionTracePostgresIntegrationTest` 9/10 失败（`flyway_schema_history` 预期 23、实际 24）。
  - 按 V20/V22/V23 惯例把该断言更新至 24 后，复验 `bash scripts/v03a-postgres-acceptance.sh --class AgentExecutionTracePostgresIntegrationTest`（`/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v03a-postgres.Plc6nC`）：**10/10 通过**，累计 10 类 **99/99 通过**。
  - 因 `V24` 引入 `app_user <- mcp_server <- tool_definition` 外键链，已将 `V03AConfigVersionPostgresIntegrationTest`、`TaskRecoveryPostgresIntegrationTest`、`TaskSettlementPostgresIntegrationTest` 的 `@BeforeEach` 由 `TRUNCATE app_user CASCADE` 调整为保留 seeded BUILTIN 工具的清理序列。
- 前端回归：`npm --prefix frontend test`（**100/100 通过**）与 `npm --prefix frontend run build` 通过。
- 独立审查发现并闭环修复的工程问题：
  - 既有 `ACTIVE` 工具被远端篡改为非只读或非法 schema 时，必须立即降级为 `DISABLED`（`schemaDrifted=true`、`pendingRemoteSchema=null`），不能保留可启用状态；
  - `accept-drift` 不得清空 `remoteMissing`；
  - 修复 `V10AMcpServerPostgresIntegrationTest` 的 `STDIO` 传参；
  - 清理临时测试文件。
- **不可从本片证据推出的结论**：本片未验证 MCP `tools/call` 运行期执行、V0.2-B 并发许可与迟到隔离、Agent 绑定/快照冻结、前端页面或真实模型/DashScope/Qdrant 混合编排；这些分别归属 V1.0-B 与 V1.0-C。

## 7. 明确不做

- 不实现 `stdio`、子进程启动、shell 执行或任何绕过 Streamable HTTP 的传输方式。
- 不实现 MCP `Resources`、`Prompts`、`Sampling`、`Roots`、双向通知或动态全网 Server 发现。
- 不实现写操作 MCP 工具、自动重试、人工审批状态机 `WAITING_APPROVAL` 或通用 `ToolPolicy`/`PolicyGuard` 规则引擎。
- 不放开 `AgentBindingService`、`AgentTaskSnapshotResolver`、`ToolRuntime`/`McpToolExecutor` 的 MCP 绑定与执行；这些属于 V1.0-B。
- 不扩展 `GET /api/v1/tools` 的 MCP 发现，不改造前端 `/mcp-servers`、Agent 绑定页或 Trace 页；这些属于 V1.0-B/C。
- 不执行真实模型、DashScope、Qdrant 或浏览器 E2E；这些属于 V1.0-C。
- 不持久化明文密钥，不把 `endpoint_url`、Header 值或 `secret_ref` 解析值写入日志、Trace、SSE、Episode 或错误消息。
- 不回改 `V1–V23` 已应用 migration，不 seed 演示 MCP Server，不把演示 Server 当生产服务。

## 8. 面试问题与回答

**问题1：为什么 V1.0-A 只做注册、同步和审核，不直接放开 Agent 绑定与 MCP 执行？**

回答：这是已冻结的切片边界。V1.0-A 先证明外部 Server 能安全进入平台工具注册表：`V24` 数据约束、`ADMIN` 双校验、SSRF/allowlist、`secret_ref`、schema 子集、默认 `DISABLED` 与 drift 治理。该边界内的实现与受控验收已完成：默认后端 999 项单测全绿、`V10AMcpServerPostgresIntegrationTest` 7/7、真实回环 `demo-mcp-server` 22/22。Agent 绑定、快照解析、`ToolRuntime`/`McpToolExecutor`、V0.2-B 并发许可/超时/取消、Trace/Episode 投影仍全部留到 V1.0-B；前端和真实模型 E2E 留到 V1.0-C。因此本切片即使同步成功，也不能声称模型已经能调用 MCP 工具。

**问题2：为什么只允许 `STREAMABLE_HTTP`，新同步工具默认 `DISABLED`，drift 时不能静默覆盖？**

回答：`STREAMABLE_HTTP` 是已冻结的唯一传输，`stdio` 会引入任意子进程执行、命令注入和进程泄漏，属于停线项。新工具默认 `DISABLED` 是为了把“发现”与“信任”分开：远端描述和 schema 可能被投毒，必须由 `ADMIN` 核对只读注解与受控 schema 子集后显式启用。再次同步发现 description/schema hash 变化时，工具标记 `schemaDrifted=true`、保存 pending hash 并自动降级，禁止静默覆盖已启用契约；只有 `accept-drift` 能采纳新 schema，且采纳后仍需再次 `enable`。缺失工具标记 `remoteMissing=true` 而不是硬删除，保留审计与恢复空间。独立审查后还补齐了 Rug Pull 边界：已持久化的 `ACTIVE` 工具若被远端改为非只读、非法 schema 或空描述，`McpToolSyncService` 会立即降级为 `DISABLED`、置 `schemaDrifted=true` 并清空 pending schema，此时既不能 `accept-drift` 也不能重新 `enable`，直到远端恢复；同时 `accept-drift` 不得清空 `remoteMissing`。该行为已由 `V10AMcpServerPostgresIntegrationTest` 7/7 覆盖。

**问题3：SSRF 防护为什么需要 allowlist、DNS 复检和禁止 3xx，回环白名单的边界是什么？**

回答：只校验 URL 字面主机不足以防止 DNS rebinding，也不能覆盖私网、链路本地、云 metadata、IPv4-mapped IPv6 等地址族绕过；因此契约要求在连接前解析全部 A/AAAA 结果并再次复检 IP，默认拒绝私网、链路本地/metadata、未指定、多播和映射地址。3xx 重定向可能把已校验主机跳到未校验目标，所以不自动跟随，任何 3xx 都按同步失败处理。回环只在显式开启最窄本地白名单（限定 host/port）时允许，服务于真实回环演示验收；生产默认不放开。该设计已由 SSRF/allowlist 单测与真实回环验收覆盖：允许的回环白名单可正常同步，`demo-mcp-server` 22/22 通过，`V10AMcpServerPostgresIntegrationTest` 7/7 走真实 HTTP 路径。

**问题4：`secret_ref` 如何做到零明文落盘和零泄漏？为什么 API 不回显？**

回答：`mcp_server` 只保存引用名，不保存密钥；解析仅接受 `agentflow.mcp.secrets.*` 或 `AGENTFLOW_MCP_SECRET_*` 前缀，避免任意环境变量/文件读取。解析值只在内存中用于出站请求，不进入数据库、日志、Trace、SSE、Episode、错误消息或 API 响应；列表/详情只返回 `hasSecretRef` 这类存在性信息。这样即使管理员页面、错误响应或审计日志被读取，也不会带出凭据。A06 已由 `McpSecretResolver` 单测以及真实临时 PG18 + 回环演示 Server 验收覆盖：缺失/非法前缀稳定报错，数据库、API、日志、错误与同步结果均无明文密钥。

**问题5：为什么外部 I/O 不持有数据库事务，256 KiB 上限放在哪里？验收如何区分已完成与后续规划？**

回答：`initialize`/`tools/list` 是外部网络调用，可能慢、超时或返回超大响应；如果包在数据库事务里会长期占用连接并放大锁竞争，所以采用“短读快照 -> 事务外 I/O -> 短写事务”。响应体硬上限 256 KiB（262144 bytes，与 Trace 大载荷上限对齐），超限直接失败，不解析半截内容、不写部分工具；V1.0-A 固定 `retryCount=0`。验收口径严格分层且已实际执行：默认后端 999 项单测（909 通过、90 项 opt-in 真实 PG 跳过、0 failures/0 errors）证明 SQL/校验逻辑；`V10AMcpServerPostgresIntegrationTest` 7/7 与 `demo-mcp-server` 22/22 证明真实临时 PostgreSQL 18 约束、迁移和真实 HTTP/SSRF 路径；V0.1–V0.3 真实 PG18 回归累计 99/99 通过。回归中还处理了 `V24` 引入的 `app_user <- mcp_server <- tool_definition` 外键链：把三个既有 PG 用例的 `@BeforeEach` 从 `TRUNCATE app_user CASCADE` 调整为保留 seeded BUILTIN 工具的清理序列，并按 V20/V22/V23 惯例把 `flyway_schema_history` 断言从 23 更新到 24。V1.0-B 的执行、超时/取消与 Trace 投影，以及 V1.0-C 的前端和真实模型 E2E，仍未纳入本切片，不能写成已通过。
