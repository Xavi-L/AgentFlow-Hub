# AgentFlow Hub

Spring Boot + Vue 的 Agent/RAG 演示项目：上传知识文档、配置 Agent 与工具绑定，执行任务，
通过 SSE 观察进度，并回查答案、引用和 Trace。内置订单与支付日志是演示业务数据。

已交付 V48：V43/V45/V46 提供受控前端回归，V47 保留一次真实模型 + DashScope + Qdrant
成功主路径，V48 提供任务失败与浏览器观察恢复的受控矩阵。详细范围和历史证据见
[实施路线图](spec-docs/agentflow-hub-implementation-roadmap.md) 与
[浏览器验收说明](frontend/e2e/README.md)。2026-09-09 已完成
[V0.1 的 13 项 Release Gate 总验收](release-docs/V0.1_RELEASE_GATE.md)，13/13 通过；
结论限于规范的单知识库支付诊断演示。2026-09-10 已推送 annotated tag `v0.1`，
固定于 `1d062df`；范围和已知问题见[发布说明](release-docs/V0.1_RELEASE_NOTES.md)。
随后完成 [V49 知识库绑定上限统一](V0.1-slice-docs/50_KNOWLEDGE_BINDING_LIMIT_PACKAGE_INTERFACE.md)：
写入、任务快照和执行统一为 20，历史超限配置保留完整读取和删减修复；重点测试、浏览器及新真实主路径回归通过。
V49 是该 tag 之后的改动，不包含于 `v0.1`。

## 环境

以下命令从仓库根目录执行，使用 Bash 或 Zsh。

| 依赖 | 用途 |
| --- | --- |
| JDK 21、Maven | 后端编译与运行；用 `mvn -v` 确认实际使用 Java 21 |
| Node.js 22.12+、npm | 前端构建与浏览器验收 |
| PostgreSQL | 业务库和 Flyway；现有验收使用 PostgreSQL 18 |
| Redis | 已配置的基础设施及 Actuator 健康检查；当前任务执行不使用 Redis 队列 |
| Qdrant | `remote` 模式的真实向量存储；可用现有 Compose 启动 |
| OpenAI-compatible Chat、DashScope embedding | 实际模型决策、最终生成和文档向量化 |
| Python 3、curl、Chrome/Chromium | 独立浏览器验收脚本 |

macOS 可执行 `export JAVA_HOME=$(/usr/libexec/java_home -v 21)`；其他环境设置对应 JDK 路径。
受控验收会启动专用 PostgreSQL 并替换模型/向量 Gateway，不需要模型密钥或 Qdrant。

## 本地配置与依赖

保留已有本地配置；首次使用时复制模板：

```bash
test -f .env.local || cp .env.example .env.local
```

编辑 `.env.local`，填写数据库密码以及用 `openssl rand -base64 32` 生成的私有
`JWT_SECRET_BASE64`。真实演示还需填写 Chat endpoint/model/key 和 `DASHSCOPE_API_KEY`。
模板没有可用密钥，Chat 默认地址要求自行启动本地模型服务。

Spring Boot 不会自动读取 `.env.local`；在启动后端的同一终端导出：

```bash
set -a
. ./.env.local
set +a
```

模板采用 shell 赋值语法，包含空格或 shell 特殊字符的值需加单引号。
配置项对应已提交的 `backend/src/main/resources/application-dev.yml`；默认 profile 为 `dev`。
优先通过环境变量配置本机值，不必修改仓库中的 YAML。

启动本机 PostgreSQL 后，用有创建角色/数据库权限的账号准备一个专用空库。
下面假设管理员为 `postgres`，应用账号/数据库与模板默认值一致；已有专用库可跳过创建：

```bash
createuser -h "$POSTGRES_HOST" -p "$POSTGRES_PORT" -U postgres --pwprompt "$POSTGRES_USER"
createdb -h "$POSTGRES_HOST" -p "$POSTGRES_PORT" -U postgres --owner="$POSTGRES_USER" "$POSTGRES_DB"
```

`--pwprompt` 输入的应用角色密码应与 `.env.local` 一致。后端启动时由 Flyway 按顺序执行
`backend/src/main/resources/db/migration/`，无需手工建业务表。

真实向量化使用现有 Compose 启动 Qdrant：

```bash
docker compose up -d qdrant
```

该 Compose **仅包含 Qdrant**，监听本机 `6333/6334` 并使用命名卷；PostgreSQL、Redis 和模型服务
需要分别准备。embedding 模型、维度和 Qdrant collection 必须匹配，模板为
`text-embedding-v4 / 1024`；更换模型/维度应使用匹配的新 collection。

## V0.2-A 受控启动与首次冷切换

每个创建、领取或执行任务的 JVM 都必须配置 `AGENTFLOW_TASK_RECOVERY_LOCK_PATH`，使用同一数据库执行域共用的稳定本地绝对路径（例如 `/var/lib/agentflow/task.lock`，开发机可选自己有权限的持久目录）。不要删除/替换持锁文件，不放到每次重启新建的目录，不使用 NFS/SMB 或不同容器锁挂载。文件锁只支持同一宿主机的受控执行域，不是跨主机 fencing。

`AGENTFLOW_TASK_RECOVERY_MODE=DISABLED` 是默认值，仍须取得进程锁。发现遗留 QUEUED/RUNNING 时保持任务门禁关闭且不写恢复状态；明确确认部署前提后设为 `CONTROLLED_SINGLE_HOST`，新 JVM 才将遗留任务原子收尾为失败或取消。不会续跑、重新投递或重发模型/工具请求。

首次从不参与锁协议的旧版本升级，先确认该数据库所有执行 JVM，停止并等待它们真正退出。单个已明确识别的旧 JVM 可使用以下入口，输出保留到执行域的持久运维记录目录；有多个旧进程时必须先逐一停妥，不能只检查其中一个：

```bash
python3 scripts/task-cold-cutover.py \
  --old-pid 12345 \
  --lock-path /absolute/persistent/agentflow/task.lock \
  --record /absolute/persistent/agentflow/cold-cutover.json \
  -- "$JAVA_HOME/bin/java" -Dspring.devtools.restart.enabled=false \
  -jar backend/target/agentflow-hub-backend-0.0.1-SNAPSHOT.jar
```

将示例 PID 和路径替换为该执行域的实际值。入口发送 SIGTERM、确认 JVM 退出、记录切换时间再 exec 新 JVM；超时或旧 PID 不是 Java 进程会拒绝替换。新版本持锁直到 JVM 真正退出，关闭 Spring context 或数据库断线不会释放。升级使用完整 JVM 重启，禁用 DevTools context 热重启。

任务门禁位于创建、取消及内部领取/调度入口，关闭时写接口返回 `503/TASK_EXECUTION_NOT_READY`，无新 task/幂等键/dispatch 副作用。GET/Trace/SSE 仍按 owner 授权读取；`/actuator/health/liveness` 不能代表可接收任务，health 的 `taskExecution` 会报告 DOWN。锁/迁移失败拒绝启动，收尾/读取失败保留只读诊断，日志给出阶段和适用 task ID；修复环境或证据异常后以同一锁路径重启即可处理剩余候选，已提交终态保持不变。

Task/Trace 的 recovery 表示本地中断收尾，RUNNING 的调用结果和记录完整性未确认。已记录 tokens 可能不完整，收尾时间也不等于崩溃时间或实际执行时长。独立受控验收入口见 `scripts/v02a-restart-acceptance.sh`；结果和明确未执行项见 V0.2 切片文档，不等于整个 V0.2 已发布。

V0.2-B 使用 `AGENTFLOW_TASK_MAX_CONCURRENT_EXTERNAL_CALLS=4` 限制实际尚未退出的本地 LLM、任务检索和工具工作；调用超时或取消不会提前归还许可。依赖永久不响应时，可能需要按上述协议受控重启，不能把 Future 取消理解成供应商已停止。

终态保存只对暂时数据库错误尝试最多 3 次，退避 100ms/500ms，回读处理未知 COMMIT，保留首次 outcome、usage 和完成观察时间；不会重跑 Engine 或重发调用。耗尽或非暂时错误会以 `TASK_SETTLEMENT_PERSIST_FAILED` 记录 task/次数/阶段并关闭任务准入，写接口返回 503，任务执行健康状态降级。运维应先修复数据库并检查原 task 持久事实，必要时受控重启由 A 收尾；不要把未确认结果手工标成功或重新投递原任务。默认数据库连接获取 5s、连接 5s、socket 15s、语句 10s、锁等待 5s；部署覆盖时仍须保留有限超时。

B 的独立受控验收运行 `bash scripts/v02b-interruption-acceptance.sh`，用新目录/隔离 PostgreSQL，含 B09 实际 JVM kill/restart；细粒度许可竞态另由 Java 测试覆盖，详见 [验收入口说明](scripts/v02b-interruption-acceptance.md) 与 [切片证据](V0.2-slice-docs/01_TASK_RECOVERY_AND_INTERRUPTION_PACKAGE_INTERFACE.md#10-b-实际施工与验收记录2026-09-12)。受控 B01–B10 通过不替代 V47 真实服务回归，也不表示整个 V0.2 完成。

## 构建与启动

后端（已在当前终端导出配置）：

```bash
mvn -f backend/pom.xml -DskipTests package
java -jar backend/target/agentflow-hub-backend-0.0.1-SNAPSHOT.jar
```

另一终端检查 `curl --fail http://127.0.0.1:8080/api/v1/health`，预期 `data.status` 为 `UP`。
这是应用存活检查；不表示模型、向量服务或全部业务已经验收。

前端在另一终端启动：

```bash
npm --prefix frontend ci
npm --prefix frontend run dev
```

访问 `http://127.0.0.1:5173`。Vite 将 `/api` 代理到 `http://127.0.0.1:8080`。
后端端口改变时，用 `AGENTFLOW_API_TARGET=http://127.0.0.1:新端口 npm --prefix frontend run dev`。
上传文件默认保存在 `~/.agentflow-hub/documents`，可通过 `AGENTFLOW_DOCUMENT_STORAGE_ROOT` 修改。

首次使用通过已有注册接口创建本地账号，再在页面登录（示例密码请自行替换）：

```bash
curl --fail-with-body http://127.0.0.1:8080/api/v1/auth/register \
  -H 'Content-Type: application/json' \
  --data '{"username":"demo_user","password":"Change-this-local-password","displayName":"Demo"}'
```

## 演示顺序

1. 登录后进入知识库页，创建知识库，上传 TXT/MD；显式执行解析、向量化，等到服务端返回
   `retrievalReadiness=READY`。上传成功或 `COMPLETED` 本身不足以证明可检索。
2. 在 Agent 页创建 Agent，填写与已配置 Chat 服务匹配的 `openai-compatible` 模型、提示词和预算。
   展开“高级执行设置”可调整决策/最终输出上限、决策格式、思考策略和单次模型超时；留空继承部署默认。
   页面展示平台限制与最终回答预留，格式和思考选项取决于部署的模型能力白名单，详见[高级设置契约](V0.1-slice-docs/51_AGENT_ADVANCED_SETTINGS_PACKAGE_INTERFACE.md)。
   配置、知识库绑定、工具绑定分别保存，选择 READY 知识库和 `order_query`、`payment_log_query`，启用 Agent。
3. 从 Agent 详情进入运行页，提交“帮我分析 order_1024 支付失败的原因，并给出处理建议。”。
   按需要准备支付诊断文档，并要求模型结合两个工具结果和文档回答；工具查询的是库内演示数据。
4. 查看任务进度、终态、答案与引用，打开 Trace 核对 RAG/工具/独立最终生成；刷新页面核对同一任务。
   断网/SSE 重连恢复的是观察，不会自动重新执行任务。创建结果未知时按页面提示核对原请求。

需要复现已经验收的固定文档、模型参数和完整工具链时，使用下方 V47 入口及其说明；任意模型
或自选文档的运行结果不自动继承 V47 的验收结论。

## 验证入口

```bash
npm --prefix frontend test
npm --prefix frontend run build
bash scripts/v46-browser-acceptance.sh
bash scripts/v48-failure-recovery-acceptance.sh --case F01_JSON
```

V46 入口当前包含 V43/V45/V46、绑定上限与高级设置的 23 个受控浏览器回归；最后一条是 V48 单例诊断，
完整 22 例矩阵使用 `bash scripts/v48-failure-recovery-acceptance.sh`。
这些入口使用真实浏览器、JWT、PostgreSQL 与执行链路，模型/embedding/vector 及指定故障受控。
它们默认创建新的临时库和证据目录，完成后清理进程、保留证据，不使用开发业务库。

验收需要 PostgreSQL 的 `initdb/pg_ctl/createdb/psql`；`PG_BIN` 默认 `/Library/PostgreSQL/18/bin`，
其他安装位置请覆盖。macOS 默认使用已安装 Chrome，其他环境可在 `frontend` 执行
`npx playwright install chromium`。端口、证据文件及受控边界见[验收说明](frontend/e2e/README.md)。

真实 provider 验收先做只读预检，再按说明配置并运行：

```bash
bash scripts/v47-real-provider-acceptance.sh --preflight-only
bash scripts/v47-real-provider-acceptance.sh
```

完整 V47 会调用真实模型和 embedding，可能计费；具体变量、专用 Qdrant collection 和前置条件见
[V47 契约](V0.1-slice-docs/48_REAL_PROVIDER_E2E_PACKAGE_INTERFACE.md)。缺少条件应记录 BLOCKED，
运行失败保留 FAILED，不用受控结果替代。修改生产执行路径后须用新任务补跑真实主路径。

## V1.0 受控 MCP 工具接入与演示

V1.0 在 V0.1–V0.3 基线上补齐了**受控只读 Streamable HTTP MCP 工具接入**（`V24` 迁移、权限/SSRF/`secretRef`/默认 `DISABLED`/schema drift 治理、`ToolRuntime` 统一路由与 V0.2-B 隔离、前端 `/mcp-servers` 与 `/mcp-servers/:serverId` 管理页及 Agent/Task/Trace 的 `BUILTIN` / `MCP` 来源展示）。明确不纳入 `stdio`、写工具、自动重试、人工审批与 `ToolPolicy`。

本地体验内置演示 MCP Server（仅用于本地回环演示，切勿开启测试故障控制暴露到公网）：

```bash
# 1. 启动独立回环演示 MCP Server（故障控制默认关闭）
python3 demo-mcp-server/server.py --host 127.0.0.1 --port 18160 --bearer-token "replace-with-local-random-token"

# 2. 启动后端时显式开放最窄本地白名单并注入凭据引用（明文凭据绝不落库）
export AGENTFLOW_MCP_REQUIRE_HTTPS=false
export AGENTFLOW_MCP_ALLOW_LOOPBACK_FOR_LOCAL=true
export AGENTFLOW_MCP_ALLOWED_HOSTS=127.0.0.1
export AGENTFLOW_MCP_SECRET_DEMO_PAY_TOKEN="replace-with-local-random-token"
```

使用 `ADMIN` 账号登录前端后：
1. 进入顶部 **MCP 工具**（`/mcp-servers`），注册 `serverCode=demo_pay`、`endpointUrl=http://127.0.0.1:18160/mcp`、`authType=BEARER_TOKEN`、`secretRef=AGENTFLOW_MCP_SECRET_DEMO_PAY_TOKEN`；
2. 进入详情页触发**同步工具**，查看发现的 2 个只读工具（默认均为 `DISABLED`），核对 `inputSchema` 后仅启用 `mcp__demo_pay__payment_channel_status_query`；
3. 在 Agent 页绑定 READY 知识库 + `order_query` + `payment_log_query` + `mcp__demo_pay__payment_channel_status_query`，提交 `order_1024` 诊断任务并在 Task 时间线与 Trace 页核对 `BUILTIN` / `MCP` 来源。

V1.0 独立验收入口：

```bash
bash scripts/v10a-mcp-acceptance.sh                 # V1.0-A：PG18 + 回环演示 Server 管理/同步/SSRF/drift
bash scripts/v10b-mcp-execution-acceptance.sh       # V1.0-B：PG18 + 回环执行/熔断/防篡改/截断脱敏/V0.2-B 隔离
bash scripts/v10c-browser-acceptance.sh             # V1.0-C：受控浏览器全流程 E2E（4 例 + 截图）
python3 scripts/evaluation-with-ide-env.py --target v10c --preflight-only
python3 scripts/evaluation-with-ide-env.py --target v10c   # 真实模型 + DashScope + Qdrant + BUILTIN + 回环演示 MCP
```

完整 7/7 门禁核对见 [V1.0 Release Gate](release-docs/V1.0_RELEASE_GATE.md) 与 [V1.0 发布说明](release-docs/V1.0_RELEASE_NOTES.md)。

## V1.1 Native Tool Calling 与轻量多轮对话

V1.1 在 V1.0 基线上补齐了两项核心 Agent 能力：

1. **Native Tool Calling 决策适配（V1.1-A，`V25` 迁移）**：
   - 在 `AgentEngine` 决策层新增 `NativeToolCallDecisionAdapter` 与 `LlmGateway.chatWithTools`，通过部署能力白名单 `AGENTFLOW_AGENT_NATIVE_TOOL_CALLING_MODELS` 按模型开放 `STRICT_JSON` / `NATIVE_TOOL_CALL` 双模式（默认继承 `STRICT_JSON`）。
   - 始终强制禁用 Spring AI 自动工具执行（`internalToolExecutionEnabled(false)`）与单步并行工具调用（`parallel_tool_calls=false`，收到多调用直接判 `AGENT_INVALID_DECISION`），无工具文本结束仍走独立 `LLM_FINAL_GENERATION` 与引用校验。
2. **轻量多轮 `conversation` 上下文（V1.1-B，`V26` 迁移）**：
   - 新增 `agent_conversation` 与 `agent_task.conversation_id/turn_index`，通过局部唯一索引 `uk_agent_task_conversation_active` 保证同会话串行执行（并发提交返回 `409 CONVERSATION_TASK_IN_PROGRESS`），归档会话拒绝新提交（`409 CONVERSATION_ARCHIVED`）。
   - 创建新轮任务时在事务内冻结确定性有界滑动窗口（`AGENTFLOW_TASK_MAX_CONVERSATION_HISTORY_TURNS` / `AGENTFLOW_TASK_MAX_CONVERSATION_HISTORY_TOKENS`），仅纳入 `COMPLETED` 历史轮次并自动脱敏，不引入 LLM 摘要或 Query Rewrite；前端 `/tasks` 与 `/agents/:agentId/run` 提供左侧会话栏、纵向多轮对话与刷新恢复，Trace Overview 展示决策协议与冻结会话上下文摘要。

V1.1 独立验收入口：

```bash
bash scripts/v11a-native-tool-calling-acceptance.sh      # V1.1-A：PG18 + 回环 HTTP/MCP 双模式验收
python3 scripts/evaluation-with-ide-env.py --target v11a # V1.1-A：真实模型 NATIVE_TOOL_CALL 混合编排 E2E
python3 scripts/evaluation-with-ide-env.py --target v11a-eval-ab # V1.1-A：V0.3 Evaluation CLI 12 例 A/B 对比
bash scripts/v11b-conversation-acceptance.sh             # V1.1-B：PG18 串行并发/窗口裁剪/隔离/两轮追问验收
bash scripts/v11b-browser-acceptance.sh                  # V1.1-B：受控浏览器两轮澄清追问/刷新恢复/Trace/归档 E2E
```

完整 4/4 门禁核对见 [V1.1 Release Gate](release-docs/V1.1_RELEASE_GATE.md) 与 [V1.1 发布说明](release-docs/V1.1_RELEASE_NOTES.md)。

## V1.2 写工具治理、最小 ToolPolicy 与人工审批（HITL）

V1.2 在 V1.1 基线上引入了**受控写工具治理与持久化人工审批（Human-in-the-Loop）闭环**：

1. **工具副作用分级与最小 `ToolPolicy`（V1.2-A，`V27` 迁移）**：
   - 扩展 `tool_definition.side_effect_class`（`READ_ONLY` / `IDEMPOTENT_WRITE` / `NON_IDEMPOTENT_WRITE`）并新增审计表 `policy_check_log`（仅保存规范化参数 SHA-256 指纹与安全原因，零敏感明文落盘）。
   - `ToolPolicyEvaluator`（`tool-policy-v1`）严格置于 `ToolRuntime` 硬校验之后、执行器分发之前：非幂等写操作与敏感凭据/越界金额参数直接 `BLOCK`（`403 TOOL_POLICY_BLOCKED`）；需要人工确认的写操作返回 `REQUIRE_APPROVAL`。
2. **`WAITING_APPROVAL` 持久化状态机与幂等写工具（V1.2-B，`V28` 迁移）**：
   - 种子化内置幂等演示写工具 `payment_issue_ticket_create` 并新增 `demo_support_ticket`（`idempotency_key = task:{taskId}:step:{stepId}` 唯一约束）与 `approval_request` 表（部分唯一索引 `uk_approval_request_task_pending` + `resume_consumed_at` 单次消费约束）。
   - 命中 `REQUIRE_APPROVAL` 时持久化 `ApprovalResumeCheckpoint`（分离任务剩余执行时间 `remainingExecutionMs` 与独立审批等待窗口 `expires_at`），挂起任务为 `WAITING_APPROVAL` 并立即释放执行线程；`CONTROLLED_SINGLE_HOST` 重启恢复完整保留 `WAITING_APPROVAL`；通过统一锁序（`agent_task -> approval_request`）保障 `approve / reject / cancel / expire` 四向竞态单赢家；写工具超时/中断映射 `OUTCOME_UNKNOWN` 且禁止自动重试。
3. **前端审批工作流与审计展示（V1.2-C）**：
   - 运行页（`/tasks/:taskId`）与多轮会话实时承接 `APPROVAL_REQUIRED` / `APPROVAL_RESOLVED` SSE 事件渲染审批卡片（脱敏参数、倒计时、防双击批准/拒绝、刷新恢复）；新增 `/approvals` 人工审批中心与顶部导航实时徽标；Agent 工具配置页区分 `只读` 与 `需人工确认（写操作）`；Trace 页展示 `策略审计` 与 `人工审批` 完整记录并保持 `COMPLETE` Episode。

V1.2 独立验收入口：

```bash
bash scripts/v12a-tool-policy-acceptance.sh             # V1.2-A：PG18 副作用分级/ToolPolicy/硬校验优先/策略审计验收
bash scripts/v12b-approval-acceptance.sh                # V1.2-B：PG18 四向竞态/幂等写工具/过期扫描 + 真实 JVM kill -9 重启保留验收
bash scripts/v12c-browser-acceptance.sh                 # V1.2-C：受控浏览器 5 场景矩阵（批准/刷新/拒绝/取消/过期/JVM 重启）
python3 scripts/evaluation-with-ide-env.py --target v12c --preflight-only
python3 scripts/evaluation-with-ide-env.py --target v12c # V1.2-C：真实 glm-5.2 + DashScope + Qdrant + 真实浏览器 HITL 端到端验收
```

完整 5/5 门禁核对见 [V1.2 Release Gate](release-docs/V1.2_RELEASE_GATE.md) 与 [V1.2 发布说明](release-docs/V1.2_RELEASE_NOTES.md)。

## V1.3 Hybrid Search / Rerank、流式最终生成与决策自愈

V1.3 在既有 PostgreSQL + Qdrant + Spring Boot + Vue 3 架构上零新增运维中间件完成了三项核心工程打磨：

1. **零新中间件 Hybrid Search 与可选 Rerank（V1.3-A，`V29` 迁移）**：
   - 基于 PostgreSQL 原生 `pg_trgm` + `to_tsvector('simple', content)` GIN 索引执行快照词法检索，与 Qdrant 向量检索共享同一冻结 `(document_id, vector_generation)` 和 owner 护栏，经确定性 RRF（`k=60`，有界 Top-M `<= 20`）融合；
   - 新增窄接口 `RerankGateway` / `HttpRerankGateway`（`AGENTFLOW_RAG_RERANK_*`，默认关闭），支持 `VECTOR_ONLY` / `HYBRID_RRF` / `HYBRID_RRF_RERANK` 三模式，并通过 V0.3 Evaluation CLI 完成三臂 `COMPARABLE` 基线对比验证。
2. **Provider Token Streaming 最终生成（V1.3-B，`V30` 迁移）**：
   - 仅对 `LLM_FINAL_GENERATION` 开启真实 SSE 流式生成（`LLM_DECISION` 保持同步），携带 `stream_options.include_usage=true` 并记录首字延迟 `firstTokenLatencyMs`（TTFT）；
   - 通过 `StreamChunkAggregator`（`>= 150ms` 或 `>= 256B` 双阈值、Unicode 码点安全切分 `<= 16 KiB`）以独立短事务落盘 `ANSWER_CHUNK`（严禁逐 token 写库），兼顾首字体验、断网重连零丢失零重复与终态 citation 白名单权威收敛。
3. **显式 Decision Repair（V1.3-C，`V31` 迁移）**：
   - 严格保持 `AgentDecisionParser` 零妥协，同步演进 `V19` `agent_step` / `llm_call_log` 生成列 `expected_step_type` 与复合外键 `fk_llm_call_log_step_task_type`；
   - 新增默认关闭的 `decisionRepairEnabled`（仅用于 `STRICT_JSON`），在满足预算与期限守卫时每轮最多触发 `1` 次独立 `LLM_DECISION_REPAIR` 步骤并全量记入 Token 与 Trace/Episode 审计。

V1.3 独立验收入口：

```bash
bash scripts/v13a-hybrid-rag-acceptance.sh             # V1.3-A：PG18 双路快照检索/RRF/Rerank 隔离验收（43/43）
bash scripts/v13a-eval-hybrid-acceptance.sh            # V1.3-A：官方 V0.3 Evaluation CLI 三臂基线对比（VECTOR_ONLY vs HYBRID_RRF vs HYBRID_RRF_RERANK）
bash scripts/v13b-streaming-acceptance.sh              # V1.3-B：PG18 + HTTP SSE 线协议 + 真实 Chromium 5 场景流式 E2E
bash scripts/v13c-decision-repair-acceptance.sh        # V1.3-C：PG18 V31 复合外键/单次修复/预算护栏 + Evaluation CLI 验收
```

完整 4/4 门禁核对见 [V1.3 Release Gate](release-docs/V1.3_RELEASE_GATE.md) 与 [V1.3 发布说明](release-docs/V1.3_RELEASE_NOTES.md)。

## 仓库与交付

`backend/` 为服务端，`frontend/` 为页面，`scripts/` 为独立验收入口，`V0.1-slice-docs/` 保存
V0.1 阶段及后续维护切片的契约和验收记录；目录归属不表示其中所有改动都已包含于 `v0.1` tag。
`spec-docs/` 为项目设计与路线图；V0.2、V0.3 的版本范围见[项目规格](spec-docs/agentflow-hub-project-spec.md#7-v02v03-与-v10-边界)。
后续切片目录为 `V0.2-slice-docs/`、`V0.3-slice-docs/`；首份施工契约已建立，实际实现和验收状态分别记录。
更多页面行为及静态服务的路由/SSE 代理要求见
[前端说明](frontend/README.md)。

根 `.gitignore` 排除 `target/`、`out/`、IDE/系统文件、前端依赖/构建/报告和本地 `.env` 文件。
历史生成物已停止 Git 跟踪，本地文件保留；构建后产生这些文件不应污染 `git status`。
交付收尾及总验收不增加版本切片。13 项门槛的证据、首次失败与修正后的复验见
[总验收报告](release-docs/V0.1_RELEASE_GATE.md)；验收材料保存于 `1d062df`，annotated tag `v0.1`
已推送并固定到该提交。后续 V49 的独立证据见[验收摘要](release-docs/evidence/v49-2026-09-10.json)。
