# V1.0-C 施工契约：前端最小 MCP 页面、浏览器回归与真实模型混合编排验收

> 文档日期：2026-12-02。
> 审查基线：V1.0-B 基线 commit `f812b83`；已应用 Flyway migration `V1–V24` 保持不可变，V1.0-C 不新增 SQL migration，不改动生产核心执行路径语义。
> 状态：**施工与全量验收已完成（C01–C09 全部通过）**；实测证据、失败修复记录与边界见 §6.1，V1.0 总验收见 [V1.0 Release Gate](../release-docs/V1.0_RELEASE_GATE.md)。
> 契约来源：[V1.0 MCP 规划](../spec-docs/agentflow-hub-v1-mcp-plan.md)、[V1.0-A 契约](./01_MCP_SERVER_MANAGEMENT_AND_SYNC_PACKAGE_INTERFACE.md) 与 [V1.0-B 契约](./02_MCP_EXECUTION_AND_AUDIT_PACKAGE_INTERFACE.md)。

## 1. 目标与切片边界

V1.0-C 的目标是补齐 V1.0 受控 MCP 工具接入的最后一块闭环：提供“简单但完整”的前端 MCP 管理与审核界面、改造既有 Agent 工具绑定页与 Task/Trace 展示以明确区分 `BUILTIN` 与 `MCP` 工具来源，并通过受控浏览器端到端回归与真实大模型 + DashScope + Qdrant + BUILTIN + 演示 MCP Server 混合编排验收，最终完成 V1.0 Release Gate 核对与发布说明。

### 1.1 纳入 V1.0-C

- 前端路由与顶部导航扩展：新增 `/mcp-servers`、`/mcp-servers/:serverId` 与导航入口 **MCP 工具**。
- 前端 MCP API 客户端与前端单元测试（`frontend/src/lib/mcp-api.ts`、`mcp-api.test.ts`、`trace-tools.ts`、`trace-tools.test.ts`、`agent-api.ts` / `agent-api.test.ts`）。
- 新增页面 `/mcp-servers`（`McpServersPage.vue`）：`ADMIN` 注册、列表查询、状态/关键字筛选、分页、启用/禁用、同步工具与结果摘要；非 `ADMIN` 明确无权限提示。
- 新增页面 `/mcp-servers/:serverId`（`McpServerDetailPage.vue`）：Server 信息卡片（无明文密钥）、编辑配置（保留既有 `secretRef` 而不回显）、手动同步报告、映射工具表格（只读标识、drift/missing 警示、`inputSchema` 与 `pendingRemoteSchema` 折叠查看、启用/禁用/采纳漂移审核操作）。
- 改造 `/agents/:agentId`（`AgentPage.vue`）：工具绑定区消费 `GET /api/v1/tools` 返回的全部可绑定工具（既有白名单 `BUILTIN` + 已审核启用的只读 `MCP`），清晰标识 `BUILTIN` / `MCP` 及 `mcpServerCode`；保留跨刷新草稿、失效绑定 ID 显式保留与 20 项上限。
- 改造 `/tasks/:taskId`、`EventTimeline.vue` 与 `/tasks/:taskId/trace`（`TracePage.vue`）：执行时间线、Overview 冻结工具快照、Tool Calls Tab 明确展示 `BUILTIN` / `MCP` 类型与来源 `mcpServerCode`；历史快照缺省 `toolType` 时按 `BUILTIN` 解释；严禁展示 `endpointUrl`、Header 或任何凭据。
- 受控浏览器 E2E 验收套件（`V10CMcpBrowserFixture`、`frontend/e2e/mcp-workflow.spec.ts`、`scripts/v10c-browser-acceptance.sh`）：覆盖普通用户权限隔离、管理员注册/同步/审核/编辑、Agent 混合绑定、任务提交与 SSE/刷新恢复、Trace 核对与零泄漏、schema drift 降级与 `accept-drift` 审核闭环。
- 真实模型 + DashScope + Qdrant + BUILTIN（`order_query`、`payment_log_query`）+ 真实回环 `demo-mcp-server`（`payment_channel_status_query`）混合编排端到端验收脚本与证据（`scripts/v10c-real-provider-acceptance.sh`、`scripts/v10c-real-provider-run.py`、`scripts/fixtures/v10c-hybrid-payment-diagnosis.md`）。
- 全量回归核验、V1.0 Release Gate（`release-docs/V1.0_RELEASE_GATE.md`）与发布说明（`release-docs/V1.0_RELEASE_NOTES.md`）。

### 1.2 明确不纳入 V1.0-C（Stop-the-line 边界）

- 不实现 `stdio` / 子进程传输、MCP `Resources` / `Prompts` / `Sampling` / `Roots` 或全网自动发现。
- 不实现写操作 MCP 工具、自动重试（固定 `retryCount = 0`）、人工审批状态机（`WAITING_APPROVAL`）或通用 `ToolPolicy` / `PolicyGuard` 规则引擎。
- 不构建复杂图形化流程编排器、Evaluation UI 或旧版归档基建（PDF/MinIO/RabbitMQ/Redis 限流等）。
- 不新增或回改 Flyway `V1–V24` migration。
- 不将本地回环 `demo-mcp-server` 表述为公网生产 MCP Server，也不将受控浏览器验收替代真实模型混合编排验收。

## 2. 前端路由、API 与安全契约

### 2.1 路由与权限边界

| 路由 | 组件 | 权限表现 |
| --- | --- | --- |
| 顶部导航 | `App.vue` | 已登录用户均可见 **MCP 工具**（`/mcp-servers`）入口。 |
| `/mcp-servers` | `McpServersPage.vue` | 仅 `session.user?.role === 'ADMIN'` 渲染管理操作与列表；非 `ADMIN` 或收到 `403 AUTH_ACCESS_DENIED` 展示明确只读/无权限说明与返回 Agent 入口，不暴露任何管理写操作。 |
| `/mcp-servers/:serverId` | `McpServerDetailPage.vue` | 校验 `serverId` 为正整数字符串（`resourceId`）；非 `ADMIN` 展示无权限提示；`ADMIN` 可查看详情、编辑配置、同步工具及审核映射工具。 |
| `/agents/:agentId` | `AgentPage.vue` | 所有已登录用户均可绑定后端 `GET /api/v1/tools` 返回的合法 `BUILTIN` 与 `MCP` 工具，上限 20。 |
| `/tasks/:taskId` & `/tasks/:taskId/trace` | `TaskPage.vue` / `TracePage.vue` | 仅基于公开 Task / Trace / `executionSnapshot.tools` 投影渲染 `toolType` 与 `mcpServerCode`，绝不额外请求管理接口或展示 `endpointUrl`/Header/凭据。 |

### 2.2 前端 MCP API 与表单校验契约（`frontend/src/lib/mcp-api.ts`）

- 所有大整数 ID（`id`、`mcpServerId`、`toolId`）通过 `lossless-json` 与 `resourceId()` 以十进制字符串处理，绝不转 JS `number`。
- 兼容 Spring Boot Jackson 默认 `NON_NULL` 省略规则：响应中缺失的可选字段（如 `description`、`authHeaderName`、`lastSyncedAt`、`lastSyncStatus`、`lastSyncError`、`pendingRemoteSchemaHash`、`pendingRemoteSchema`、`pendingRemoteDescription`、`reason`）按 `null`（或空字符串）归一化，不误判为 `INVALID_RESPONSE`。
- 注册与编辑校验对齐后端 `McpServerService`：
  - `serverCode` 匹配 `^[a-z][a-z0-9_-]{1,63}$` 且不含 `__`，编辑时只读不可改；
  - `transportType` 固定 `STREAMABLE_HTTP`；
  - `endpointUrl` 仅允许 `http://` 或 `https://`，禁止 userinfo、query、fragment；
  - `authType` 仅 `NONE` / `BEARER_TOKEN` / `API_KEY_HEADER`；非 `NONE` 时 `secretRef` 必须以 `agentflow.mcp.secrets.` 或 `AGENTFLOW_MCP_SECRET_` 开头；
  - **编辑态鉴权保留规则**：因 `McpServerView` 仅返回 `hasSecretRef` 而不回显 `secretRef`，编辑已有 Server 时若用户未变更 `authType` 且留空 `secretRef`（且 `API_KEY_HEADER` 未改 header 名），请求体省略 `authType`/`authHeaderName`/`secretRef`，由后端 `resolveUpdateAuth` 保留原有凭据引用。
- 写操作（注册、更新、启用、禁用、同步、工具审核）均在请求进行中锁定按钮防止重复点击，并随页面卸载或退出登录通过 `requestScope` 中止未完成请求。

### 2.3 Agent 工具绑定与 Task/Trace 投影契约

- `agent-api.ts`：
  - `ToolDefinition` 新增可选字段 `mcpServerCode`、`mcpServerName`、`readonly`（兼容 `NON_NULL` 省略）。
  - `isSelectableTool` 接受：
    1. `BUILTIN`：`toolCode` 属于精确白名单 `['order_query', 'payment_log_query']` 且 `status === 'ACTIVE'`（继续排除 `report_generate`）；
    2. `MCP`：`status === 'ACTIVE'`、`readonly === true` 且 `mcpServerCode` 为非空字符串。
  - `validateToolSelection` 校验已选 ID 全部属于 `isSelectableTool` 且数量 ≤ 20；不可绑定或下线的历史绑定 ID 在 UI 中保持显式可见并提供单独移除按钮，保留既有 `agentDrafts` 与 `agentMutation` 读回核对机制。
  - 复选框 `:aria-label="tool.toolCode"` 保持不变，确保既有 V46/V47 浏览器 E2E 零退化。
- `trace-tools.ts` / `EventTimeline.vue` / `TaskPage.vue` / `TracePage.vue`：
  - `TraceToolCall` 新增可选 `toolType?: string` 与 `mcpServerCode?: string | null`。
  - `extractSnapshotTools(executionSnapshot)` 仅提取安全白名单字段（`toolId`、`toolCode`、`name`、`toolType`、`mcpServerId`、`mcpServerCode`、`implementationVersion`），缺省 `toolType` 回退 `"BUILTIN"`，绝不提取或渲染 `endpointUrl`/`authType`/`authHeaderName`/`secretRef`。
  - `EventTimeline` 在 `TOOL_STARTED` / `TOOL_FINISHED` 项上结合 `snapshotTools` 展示 `BUILTIN` / `MCP` 与来源 `mcpServerCode`；`TracePage` 在 Overview 工具快照卡片与 Tool Calls Tab 同步展示该来源标识。

## 3. 受控浏览器 E2E 验收契约

- 入口脚本：`scripts/v10c-browser-acceptance.sh`
- 运行边界：全新临时 PostgreSQL 18（`V1–V24`）+ 真实回环 `demo-mcp-server`（带随机 Bearer Token 与 `--enable-fault-controls`）+ 仅测试源码中的 `V10CMcpBrowserFixture`（仅控制 LLM 与向量层，HTTP/JWT/MCP 注册同步审核/Agent 绑定/Task 执行/`ToolRuntime`/`McpToolExecutor`/SSE/Trace 全部走生产实现）+ Vite + Playwright（`frontend/e2e/mcp-workflow.config.ts`）。
- 必须覆盖：
  1. 非 `ADMIN` 用户访问 `/mcp-servers` 与 `/mcp-servers/:serverId` 的权限隔离与只读提示；
  2. `ADMIN` 通过 UI 注册受控 MCP Server（`BEARER_TOKEN` + `secretRef`）、零明文密钥回显、进入详情页同步工具、验证默认 `DISABLED`、审核启用目标工具并编辑配置保留 `secretRef`；
  3. Agent 页面可见 `BUILTIN + MCP` 标识且隐藏未启用 MCP 工具与 `report_generate`，完成混合绑定并提交任务；
  4. 任务运行页实时 SSE 时间线展示 `BUILTIN` 与 `MCP` 工具调用标识、运行中刷新恢复与完成收敛；
  5. Trace 页面核对 Overview 冻结工具快照、Tool Calls Tab、Events Tab，且页面 DOM 与公开 API 响应零 `endpointUrl` / 零明文 token 泄漏；
  6. 注入远端 `schemaDrift` → UI 同步发现自动降级与漂移警示 → UI 执行 `accept-drift` 与重新启用 → 禁用 Server 状态切换。

## 4. 真实模型混合编排端到端验收契约

- 入口脚本：`scripts/v10c-real-provider-acceptance.sh`（支持经 `scripts/evaluation-with-ide-env.py --target v10c` 从 IDE 内存加载凭据，零凭据落盘/打印）。
- 运行边界：**仅编译生产代码**（`-Dmaven.test.skip=true`，不含任何 test fixture classpath），连接：
  - 全新临时 PostgreSQL 18（`V1–V24`）；
  - 真实大模型（OpenAI-compatible Chat，如 GLM-5.2）；
  - 真实 DashScope `text-embedding-v4`（1024 维）与真实本机 Qdrant（全新隔离 `v47_v10c_*` collection）；
  - 真实回环 `demo-mcp-server`（关闭故障控制，带随机 Bearer Token 与最窄本地白名单）；
  - 生产 `AgentFlowApplication`。
- 单次单任务（`retries = 0`，预算受控）完成：上传支付诊断手册并真实向量化至 `READY` → 注册/同步/启用演示 MCP Server 的 `payment_channel_status_query` → 创建 Agent 绑定知识库 + `order_query` + `payment_log_query` + `mcp__demo_pay__payment_channel_status_query` → 提交支付失败诊断任务 → 独立核查：
  - `COMPLETED / ANSWERED`；
  - 真实 RAG 命中与合法 `[S1]` 引用；
  - 2 个 `BUILTIN` 工具（`order_query`、`payment_log_query`）+ 1 个 `MCP` 工具（`payment_channel_status_query`）全部成功执行且 `retryCount = 0`；
  - 独立 `FINAL_GENERATION` 与可回查的 `Trace` / `Episode`（`completeness.status = COMPLETE`）；
  - 全量回答、Trace、Episode、事件与 PostgreSQL 审计表（`tool_call_log`、`llm_call_log`、`agent_task_event`）中零 `endpointUrl`、零 Bearer Token 泄漏。
- 证据边界说明：该真实模型脚本专注生产 API 与数据库审计链路（不拉起 Vite/Playwright）；真实浏览器页面渲染与截图核对由受控浏览器 E2E（`scripts/v10c-browser-acceptance.sh`）独立覆盖，两类证据分层记录、互不替代。

## 5. V1.0-C 验收矩阵（C01–C09）

| ID | 验收点 | 证据层级 | 当前状态 |
| --- | --- | --- | --- |
| C01 | 前端 MCP API 客户端、表单校验（含编辑态保留 `secretRef`）、`NON_NULL` 归一化、`agent-api` MCP 绑定与 `trace-tools` 投影单测全绿且生产构建通过。 | 单元测试 + TypeScript/Vite 构建 | 已通过：`npm --prefix frontend test` **12 文件 / 147/147**；`npm --prefix frontend run build` 通过（1.90s）。 |
| C02 | 非 `ADMIN` 用户访问 `/mcp-servers` 与 `/mcp-servers/:serverId` 仅见受控权限提示，无法执行注册/同步/审核；Agent 页仅见已审核启用的只读 MCP 工具。 | 受控浏览器 E2E（真实 PG18 + 回环 `demo-mcp-server`） | 已通过：`scripts/v10c-browser-acceptance.sh`（`6txhaV`）4/4 通过，截图已目视核对。 |
| C03 | `ADMIN` 经浏览器完成注册 MCP Server（`BEARER_TOKEN` + `secretRef`）、同步工具（默认 `DISABLED`）、查看 `inputSchema`、审核启用、编辑配置保留 `secretRef` 且页面/API 无密钥泄漏。 | 受控浏览器 E2E | 已通过：`scripts/v10c-browser-acceptance.sh`（`6txhaV`）4/4 通过，截图已目视核对。 |
| C04 | `/agents/:agentId` 展示 `BUILTIN` 与 `MCP` 标签及 `mcpServerCode`，完成混合绑定、保留草稿与失效绑定处理，提交混合编排任务。 | 受控浏览器 E2E | 已通过：`scripts/v10c-browser-acceptance.sh`（`6txhaV`）4/4 通过，并结合 `agent-api.test.ts`（43 例）。 |
| C05 | `/tasks/:taskId` SSE 实时时间线、运行中刷新恢复与 `/tasks/:taskId/trace`（Overview 快照、Tool Calls、Events）完整展示 `BUILTIN`/`MCP` 来源且零 `endpointUrl`/凭据泄漏。 | 受控浏览器 E2E | 已通过：`scripts/v10c-browser-acceptance.sh`（`6txhaV`）4/4 通过，并结合 `trace-tools.test.ts`（11 例）。 |
| C06 | 远端 `schemaDrift` 注入后，UI 同步触发自动降级与漂移提示，`accept-drift` 采纳后保持 `DISABLED` 并可重新审核启用；Server 禁启用即时生效。 | 受控浏览器 E2E | 已通过：`scripts/v10c-browser-acceptance.sh` 首轮用例断言修正后复验（`6txhaV`）4/4 通过。 |
| C07 | 真实模型 + DashScope + Qdrant + BUILTIN（`order_query`、`payment_log_query`）+ 真实演示 MCP Server（`payment_channel_status_query`）混合编排端到端成功，引用有效、Trace 与 Episode（`COMPLETE`）可回查、零泄漏。 | 真实外部服务 E2E（真实 GLM-5.2 / DashScope / 本机 Qdrant + 临时 PG18 + 回环 `demo-mcp-server`） | 已通过：`evaluation-with-ide-env.py --target v10c`（`FNL5mE`）**10/10 PASSED**，task `2128098595535802370`。 |
| C08 | 既有核心回归零退化：后端全量单测、V1.0-A/B 真实 PG18、V0.1–V0.3 真实 PG18（10 类）、V0.2-A/B 重启与中断、V43/V45/V46 既有浏览器回归、V48 失败恢复矩阵与 Python 评测单测。 | 单元 + 真实 PG18 + JVM 重启 + 受控浏览器矩阵 | 已通过：后端 984/984（100 opt-in 跳过）、V1.0-A 7/7、V1.0-B 9/9、PG18 10 类 100/100、V0.2-A 17/17、V0.2-B 10/10、V46 23/23、V48 22/22、`demo-mcp-server` 23/23、Python 55/55。 |
| C09 | V1.0 Release Gate（7/7）核对文档与 `V1.0_RELEASE_NOTES.md` 落盘，且 Git 跟踪清单无构建生成物/凭据泄漏。 | 发布门禁核对 | 已通过：`release-docs/V1.0_RELEASE_GATE.md`（7/7 PASS）、`release-docs/V1.0_RELEASE_NOTES.md`、`README.md` 已更新；Git 跟踪生成物 0 匹配。 |

### 6.1 已执行验收结果与失败修复记录

以下均为 2026-12-02 实际执行并独立复核的证据，保留首轮失败与修复复验记录，不以受控结果替代真实外部服务结果：

#### 1) 前端单测与生产构建（C01）
- `npm --prefix frontend test`：**12 文件 / 147/147 通过**（含新增 `mcp-api.test.ts` 33 例、`trace-tools.test.ts` 11 例、扩展 `agent-api.test.ts` 43 例与既有 9 个测试文件 60 例）。
- `npm --prefix frontend run build`（`vue-tsc --noEmit && vite build`）：**通过**（1.90s）。
- 代码与视觉审查闭环修复：
  - `McpServerDetailPage.vue`：修正 Server 停用/启用按钮危险样式反置，以及工具标题 `toolCode` 与 `name` 之间的分隔空格（改为 `· {{ tool.name }}`）；
  - `TracePage.vue`：移除 `tool.implementationVersion` 冗余 `v` 前缀（避免展示 `vbuiltin-v1`）。

#### 2) 受控浏览器 MCP 全流程 E2E（C02–C06）
- 入口：`bash scripts/v10c-browser-acceptance.sh`（全新临时 PostgreSQL 18 `V1–V24` + 真实回环 `demo-mcp-server` 开启 `--enable-fault-controls` + 仅测试源码 `V10CMcpBrowserFixture` + Vite + Playwright `frontend/e2e/mcp-workflow.config.ts`）。
- 首轮运行（`/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v10c-browser.0GjK7J`）：**3/4 通过，1 失败**；失败原因为 C06 用例在 `PAYMENT_TOOL` 处于 `ACTIVE` 状态时错误断言 `enable-tool-btn`（此时渲染的是 `disable-tool-btn`）。修正用例断言为核对 `MERCHANT_TOOL` 禁用态按钮并在停用 `PAYMENT_TOOL` 后核对其 `enable-tool-btn` 禁用态。
- 最终复验（`/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v10c-browser.6txhaV`）：**4/4 通过（6.8s，`status=PASSED`，`exitCode=0`，`stage=complete`）**；4 张页面截图（非管理员无权限页、管理员详情与工具表、运行中/完成任务与 Trace 页、漂移降级与恢复页）全部目视核对无布局错位或字段泄漏。

#### 3) 真实模型 + DashScope + Qdrant + BUILTIN + 回环演示 MCP Server 混合编排 E2E（C07）
- 入口：`python3 scripts/evaluation-with-ide-env.py --target v10c`（生产代码 classpath `-Dmaven.test.skip=true`，不含任何 test fixture；真实智谱 `glm-5.2` + DashScope `text-embedding-v4` 1024 维 + 本机 Qdrant + 临时 PostgreSQL 18 + 关闭故障控制的回环 `demo-mcp-server`；`automaticRetries=0`）。
- 只读预检（`--preflight-only`，证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v10c-real.frK65C`）：**PREFLIGHT_READY**（零付费模型/向量调用）。
- 完整运行与失败修复全记录：
  - **尝试 0**（`Bft5C3`，零付费调用）：`promote_to_admin` 阶段因 `psql -c` 不解析 `-v` 变量失败；修复 `scripts/v10c-real-provider-run.py` 改由 `-f -` 标准输入执行 SQL。
  - **真跑 1**（`/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v10c-real.aZIOiq`，task `2128095853656322050`）：**9/10 通过**；任务 `COMPLETED/ANSWERED`、3 工具（`order_query`、`payment_log_query`、`mcp__demo_pay__payment_channel_status_query`）均成功、有效 `[S1]` 引用、`COMPLETE` Episode、零泄漏（9,059 `EXACT` tokens）。唯一失败项 `toolsDiscoveryBoundary` 系脚本误断言 `report_generate` 绑定返回 HTTP 400（后端实际契约为 HTTP **409 `AGENT_BINDING_INVALID`**）。修正脚本校验为 `409 + AGENT_BINDING_INVALID`。
  - **真跑 2 与真跑 3**（`RBGjoe` task `2128096369354432513`；`2qfF9T` task `2128096643552862210`）：`toolsDiscoveryBoundary` 均通过（`409 AGENT_BINDING_INVALID`），第 1 轮 `order_query` 成功，但第 2 轮 `glm-5.2` 均触发后端严格单决策解析器的 `AGENT_INVALID_DECISION`（`output_tokens=94`，符合模型在未强调单轮单动作约束时输出多对象/违约决策的特征）。不放宽后端 `AgentDecisionParser`，仅在 `scripts/v10c-real-provider-run.py` 的 Agent `systemPrompt` 中参照 V0.3-B 追加 `scripts/fixtures/v47-decision-history-instructions.txt` 与显式分轮单工具约束，并补充脱敏 `llmCalls` 摘要字段。
  - **最终真跑 4（通过 10/10）**：`/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v10c-real.FNL5mE`（`exitCode=0`，`stage=complete`，`status=PASSED`）：
    - 资源 ID：Server `2128098584878075905`、KB `2128098585163288578`、Document `2128098585238786050`（`READY`，`vectorGeneration=0`）、Agent `2128098595103789058`、Task `2128098595535802370`、Qdrant collection `v47_v10c_eb5fbc645cdf440c917677666bf47bf8`。
    - 治理门禁：`faultControlsDisabled=true`（`/_test/faults` 返回 404）；同步发现 2 工具且初始均为 `DISABLED`，仅审核启用 `payment_channel_status_query`，`merchant_risk_policy_query` 维持 `DISABLED` 且不出镜 `/api/v1/tools`；单独绑定 `report_generate` 被 HTTP 409 `AGENT_BINDING_INVALID` 拒绝。
    - 执行与检索：`COMPLETED / ANSWERED`；真实 `glm-5.2` 共 4 次 `DECISION` + 1 次独立 `FINAL_GENERATION`（全部 `SUCCESS`、`finishReason=stop`），实际消耗 **9,589 input + 1,140 output = 10,729 total tokens（`EXACT`）**，总耗时 **24,254 ms**；DashScope + Qdrant 命中当前代际 0（`validHitCount=1`、`staleHitCount=0`、`score=0.68458956`），引用 `[S1]` 映射本次文档与 chunk `2128098585293312001`。
    - 混合三工具（全部 `SUCCESS`、`retryCount=0`）：`order_query`（`BUILTIN`，10ms）、`payment_log_query`（`BUILTIN`，9ms）、`mcp__demo_pay__payment_channel_status_query`（`MCP` / `demo_pay`，13ms）。
    - Episode 与零泄漏：`completeness.status=COMPLETE`、`eventSequenceComplete=true`（`steps=9`、`events=25`、`llmCalls=5`、`toolCalls=3`、`ragRetrievals=1`、`ragHits=1`）；Task/Trace/Episode 公开响应及 PostgreSQL `tool_call_log`、`llm_call_log`、`agent_task_event` 均确认零 `endpointUrl`、零端口地址与零 Bearer Token 泄漏。
    - 答案语义核对：通过——清晰分节区分 `order_query`/`payment_log_query`/`payment_channel_status_query` 工具事实、手册 `[S1]` 建议与无法确认信息（明确指出订单日志 `2026-05-01` 与渠道检查 `2026-11-30` 的时间差以及是否已扣款无法确认）。

#### 4) 既有全量回归核验（C08）
- 默认后端单测（`JAVA_HOME=... mvn -f backend/pom.xml -DargLine=-javaagent:...mockito-core-5.17.0.jar test`）：**1,084 项运行（984 通过、100 项 opt-in PG 跳过、0 失败、0 错误）**，耗时 11.29s。
- `demo-mcp-server` Python 回环单测（`python3 -m unittest discover -s demo-mcp-server -p 'test_*.py' -v`）：**23/23 通过**（11.613s）。
- `scripts/` Python 工程/评测/运维单测（`NO_PROXY=127.0.0.1,localhost no_proxy=127.0.0.1,localhost python3 -m unittest discover -s scripts -p 'test_*.py' -v`）：**55/55 通过**（12.009s；含 Evaluation A 19、B 17、IDE env 2、cold cutover 4、V0.2-A 证据 2、V0.3-B 材料 8、V47 预检 3）。
- V1.0-A 真实临时 PG18 + 回环回归（`bash scripts/v10a-mcp-acceptance.sh`，证据 `agentflow-v10a-mcp.WZeE7F`）：**7/7 通过**（含 `demo-mcp-server` 23/23）。
- V1.0-B 真实临时 PG18 + 回环回归（`bash scripts/v10b-mcp-execution-acceptance.sh`，证据 `agentflow-v10b-mcp.XhqXrA`）：**9/9 通过**（含 `demo-mcp-server` 23/23）。
- V0.1–V0.3 全量 10 类真实临时 PG18 回归（`bash scripts/v03a-postgres-acceptance.sh`，证据 `agentflow-v03a-postgres.jNjkh8`）：**10/10 类、100/100 通过**。
- V0.2-A 受控重启恢复回归（`NO_PROXY=127.0.0.1,localhost ... bash scripts/v02a-restart-acceptance.sh`，证据 `agentflow-v02a-z9x1y98y`）：**17/17 通过（`A01–A17`）**。
- V0.2-B 中断与终态持久化回归（`NO_PROXY=127.0.0.1,localhost ... bash scripts/v02b-interruption-acceptance.sh`，证据 `agentflow-v02a-mwnfu2pj`）：**10/10 通过（`B01–B10`）**。
- V43/V45/V46 既有受控浏览器回归（`bash scripts/v46-browser-acceptance.sh`，证据 `agentflow-v46-browser.FHWCic`）：**23/23 通过**（56.9s）。
- V48 失败恢复浏览器全矩阵（`bash scripts/v48-failure-recovery-acceptance.sh`，证据 `agentflow-v48-browser.3aJPnL`）：**22/22 通过**（34.2s，`storage-evidence: PASS`，`fullMatrixPassed=true`）。

#### 5) 不可从本切片证据推出的结论
- 真实模型混合编排（`FNL5mE`）是单次受控演示样本 + 本地回环 `demo-mcp-server`，**不能**推出任意公网第三方 MCP Server 稳定性、跨模型统计成功率或生产高并发容量。
- `FNL5mE` 通过生产 REST API 与 PostgreSQL 审计表验证，未在该次运行中同步打开前端浏览器截图；前端真实浏览器渲染由 `6txhaV`（受控浏览器 E2E）单独证明。
- 本切片交付提交由 annotated tag `v1.0` 固定（`git rev-parse 'v1.0^{commit}'`）；本地既有未提交开发文件（`backend/http/user-auth.http`、`backend/src/main/resources/application-dev.yml`）与无关本地文档保持原状，不纳入交付提交。

## 7. 明确不做

- 不引入 `stdio` 传输、MCP `Resources`/`Prompts`/`Sampling`/`Roots` 或全网自动发现。
- 不实现写操作 MCP 工具、自动重试（固定 `retryCount=0`）、`WAITING_APPROVAL` 人工审批或通用 `ToolPolicy`/`PolicyGuard`。
- 不新增或回改 Flyway `V1–V24` migration。
- 不修改本地保留的未提交开发文件（`backend/http/user-auth.http`、`backend/src/main/resources/application-dev.yml`），不提交凭据或构建产物。

## 8. 面试问题与回答

**问题1：前端如何防止非 `ADMIN` 用户越权操作 MCP 管理页，同时保证安全边界不依赖前端隐藏按钮？**

回答：权限边界采用前后端双层防护。前端根据登录态 `session.user?.role === 'ADMIN'` 决定是否渲染 `/mcp-servers` 与 `/mcp-servers/:serverId` 的管理界面，非 `ADMIN` 用户或遇到服务端 `403 AUTH_ACCESS_DENIED` 时展示只读无权限提示，避免无意义写操作与误导性表单；真正的安全边界仍由后端 Spring Security 与 `McpAdminGuard.requireAdmin` 双重强校验保障，即使绕过前端直接调用 `/api/v1/mcp-servers/**` 或 `/api/v1/tools/{toolId}/enable|disable|accept-drift` 也会稳定返回 `403`。该行为在 V1.0-A/B 后端测试与本切片受控浏览器 E2E 中均有验证，但仅覆盖当前单角色模型（`ADMIN`/`USER`），细粒度多租户 RBAC 属于后续规划。

**问题2：编辑已配置 `BEARER_TOKEN` 或 `API_KEY_HEADER` 的 MCP Server 时，后端不回显 `secretRef`，前端如何安全更新其他字段而不丢失原凭据引用？**

回答：后端 `McpServerView` 出于凭据零泄漏原则只暴露 `hasSecretRef` 布尔值，不回显 `secretRef` 原始键名或值。后端 `McpServerService.resolveUpdateAuth` 的契约是：当 `PUT` 请求中 `authType`、`authHeaderName` 与 `secretRef` 均为 `null`（省略）时，沿用数据库现有鉴权配置。因此前端编辑表单在用户未切换 `authType` 且未填写新 `secretRef`（且未改动 `authHeaderName`）时，显式省略鉴权字段；仅当用户主动更改鉴权类型或输入新的 `secretRef` 时才发送并校验前缀（`agentflow.mcp.secrets.*` / `AGENTFLOW_MCP_SECRET_*`）。该契约由 `mcp-api.test.ts` 与受控浏览器编辑场景验证。

**问题3：为什么 `/tasks/:taskId` 的执行时间线和 `/tasks/:taskId/trace` 展示 MCP 来源时只读取 `executionSnapshot` 与 Trace 投影，而不反查 MCP 管理接口？**

回答：原因有二：其一是权限与零泄漏边界，普通 `USER` 根本无权访问 `ADMIN` 专属的 `/api/v1/mcp-servers` 接口，且任务与 Trace 视图绝不能暴露 `endpointUrl`、鉴权 Header 或 `secretRef`；其二是历史审计不可变性，任务执行后远端 MCP Server 可能被改名、禁用或下线，Trace 与时间线只消费创建时冻结在 `executionSnapshot.tools[]` 与 `steps[].toolCalls[]` 中的安全元数据（`toolType`、`mcpServerCode`），并在历史 v1/v2 快照缺省该字段时安全回退为 `BUILTIN`，既防止历史记录被漂移改写，又保证兼容旧任务。

**问题4：V1.0-C 为什么同时保留受控浏览器 E2E 和真实模型 + DashScope + Qdrant + 演示 MCP Server 混合编排两套验收？两者分别证明什么？**

回答：两者证明层次完全不同、不可互相替代。受控浏览器 E2E（`scripts/v10c-browser-acceptance.sh`）使用真实浏览器、真实 JWT、临时 PostgreSQL 18、真实回环 `demo-mcp-server` 与生产执行链路，仅固定 LLM 与向量边界，因此可以确定性地覆盖权限隔离、同步/审核、SSE 断线刷新恢复、`schemaDrift` 注入与 `accept-drift` 闭环等全 UI 状态；真实模型混合编排验收（`scripts/v10c-real-provider-acceptance.sh`）则去掉所有 test fixture，使用生产构建直连真实大模型、DashScope embedding、Qdrant 与回环演示 MCP Server，证明真实模型能理解混合工具集（`BUILTIN + MCP`）并结合真实 RAG 产出有效引用与完整 `COMPLETE` Episode。需要明确的是，后者仍采用本地回环演示 MCP Server 与单次受控演示样本，不能等价于公网第三方 MCP Server 稳定性或大规模线上统计准确率。
