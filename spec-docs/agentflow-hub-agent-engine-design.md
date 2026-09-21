# AgentFlow Hub Agent 执行引擎设计

> 文档状态：**NORMATIVE**  
> 权威范围：AgentTask 生命周期、TaskPhase、TaskRunner、AgentEngine、预算、取消、失败与事件语义  
> 最近审查基线：`main@f276549`（V36）

本设计以当前 V36 同步 AgentEngine 为内核，补齐外围任务生命周期、前置 RAG、Trace、事件和公开 API 所需的稳定契约。V36 已有的配置冻结、严格 JSON 解析、受控 ToolRuntime 调用和外部调用短事务原则继续保留。

---

## 1. 核心结论

Agent 执行必须分成三个不同职责：

```text
AgentTaskApplicationService
  -> 创建任务、权限校验、幂等、执行快照、提交调度

TaskRunner
  -> 领取任务、管理 TaskStatus/TaskPhase、取消、deadline、终态落库

AgentEngine
  -> 在冻结上下文中执行 RAG、模型决策、工具调用和最终生成
```

**AgentEngine 不直接拥有持久化 task 生命周期。** 它不能自行创建任务、把任务改成 COMPLETED/FAILED、管理 HTTP/SSE，或决定队列重试。它接收一个已经解析且冻结的执行请求，通过 `ExecutionRecorder` 记录执行事实，最后返回 `ExecutionOutcome` 或抛出稳定的执行异常。

---

## 2. 任务生命周期

### 2.1 TaskStatus

任务生命周期只使用以下状态：

```text
QUEUED
RUNNING
COMPLETED
FAILED
CANCELLED
TIMED_OUT
```

含义：

| 状态 | 含义 |
| --- | --- |
| `QUEUED` | task 和执行快照已提交，等待 TaskRunner 领取 |
| `RUNNING` | TaskRunner 已成功领取，当前正在某个 TaskPhase 中执行 |
| `COMPLETED` | 已生成并持久化可返回给用户的最终答案，可以是完整答案或预算受限的部分答案 |
| `FAILED` | 未产生可接受最终答案，且失败不是用户取消或整体 deadline |
| `CANCELLED` | 用户取消请求生效，执行不再继续流转 |
| `TIMED_OUT` | 整体执行 deadline 已耗尽 |

不再把 `RETRIEVING`、`THINKING`、`TOOL_CALLING`、`GENERATING` 当作 TaskStatus。它们是短暂执行阶段，不是生命周期状态。

### 2.2 TaskPhase

只有 `RUNNING` task 才有 phase：

```text
PREPARING
RETRIEVING
DECIDING
EXECUTING_TOOL
GENERATING
```

| Phase | 含义 |
| --- | --- |
| `PREPARING` | 校验执行快照、资源可用性并建立运行上下文 |
| `RETRIEVING` | 执行前置 RAG |
| `DECIDING` | 调用模型产生 `CALL_TOOL` 或 `FINISH` |
| `EXECUTING_TOOL` | 通过 ToolRuntime 执行一个工具 |
| `GENERATING` | 生成最终用户答案 |

`QUEUED` 和所有终态的 `phase` 必须为 `null`。历史阶段通过 step 和 event 回放，不把最后一个 phase 留在终态行上制造第二种解释。

### 2.3 terminationReason

终态必须记录稳定终止原因：

```text
ANSWERED
MAX_DECISION_TURNS
MAX_TOOL_CALLS
TOKEN_BUDGET_EXHAUSTED
DEADLINE_EXCEEDED
USER_CANCELLED
SYSTEM_ERROR
```

映射规则：

| TaskStatus | 允许的 terminationReason |
| --- | --- |
| `COMPLETED` | `ANSWERED`、`MAX_DECISION_TURNS`、`MAX_TOOL_CALLS` |
| `FAILED` | `TOKEN_BUDGET_EXHAUSTED`、`SYSTEM_ERROR` |
| `CANCELLED` | `USER_CANCELLED` |
| `TIMED_OUT` | `DEADLINE_EXCEEDED` |

达到 decision/tool 上限时，Engine 不再允许模型请求更多工具，而是尝试用已有证据进行一次受预算保护的最终生成。最终生成成功则 task 为 `COMPLETED`，并用 terminationReason 表示答案受限；最终生成失败则按真实错误进入 `FAILED` 或 `TIMED_OUT`。

### 2.4 状态流转

```mermaid
stateDiagram-v2
    [*] --> QUEUED
    QUEUED --> RUNNING: conditional claim
    QUEUED --> CANCELLED: cancel before claim
    QUEUED --> FAILED: dispatch rejected / unrecoverable preparation error

    RUNNING --> COMPLETED: final answer committed
    RUNNING --> FAILED: execution error
    RUNNING --> CANCELLED: cancel request observed
    RUNNING --> TIMED_OUT: deadline exhausted
```

禁止：

- 终态回到 `RUNNING`；
- `FAILED` 被原地重试；
- 多个 runner 同时从 `QUEUED` 进入 `RUNNING`；
- 模型直接选择或写入 TaskStatus。

需要重试整项任务时创建新的 task。V0.1 不保存重试链；后续确有产品需求时通过新 migration 增加 `retry_of_task_id`，不要借用未定义的 metadata 或复活旧 task。

---

## 3. Task 创建与幂等

### 3.1 创建命令

```java
record CreateAgentTaskCommand(
    long userId,
    long agentId,
    String clientRequestId,
    String userInput
) {}
```

`userId` 只能来自已认证 principal，不接受请求体自报。`userInput` 校验非空白后按原始字符串保存和执行，不做静默 trim 或规范化改写。

### 3.2 同一事务内完成

Task 创建事务必须完成：

1. owner-scoped 加载 live Agent；
2. 拒绝 `DISABLED` Agent；
3. 解析模型 profile；
4. 解析 Agent 绑定的知识库和工具；
5. 校验绑定资源与 Agent 属于同一 owner；
6. 冻结 `execution_snapshot`；
7. 插入 `agent_task(status=QUEUED)`；
8. 通过 `TaskEventAppender` 插入 `TASK_CREATED` 事件。

事务提交后，使用 after-commit hook 提交 `TaskDispatcher`。不得在事务提交前让 worker 读取尚未提交的 task。

### 3.3 clientRequestId

V0.1 要求 `(user_id, client_request_id)` 唯一。

重复请求规则：

- agentId、原始 userInput 和关键请求选项一致：返回原 task；
- clientRequestId 相同但 payload 不同：返回 `409 TASK_IDEMPOTENCY_CONFLICT`；
- clientRequestId 缺失：返回 `400`，不允许前端靠碰运气防重复提交。

`request_fingerprint` 使用固定版本的 canonical JSON：

```json
{
  "version": "agent-task-request-v1",
  "agentId": "1001",
  "input": "原始 userInput"
}
```

对该 JSON 的 UTF-8 canonical bytes 计算 lowercase SHA-256。对象 key 排序、字符串转义和数字字符串表达必须固定，并提供测试向量。

### 3.4 Dispatch 失败

线程池拒绝或 after-commit 提交失败时：

- 条件更新 `QUEUED -> FAILED`；
- `terminationReason=SYSTEM_ERROR`；
- `errorCode=TASK_DISPATCH_REJECTED`；
- 在同一终态事务写入 `TASK_FAILED` 事件。

不得让 task 永久停留在 `QUEUED`。

---

## 4. TaskRunner

### 4.1 领取

Runner 使用条件更新：

```sql
UPDATE agent_task
SET status = 'RUNNING',
    phase = 'PREPARING',
    started_at = CURRENT_TIMESTAMP,
    version = version + 1
WHERE id = :taskId
  AND status = 'QUEUED'
  AND cancel_requested_at IS NULL;
```

只有更新一行的 runner 才能执行。更新零行表示任务已被其他 runner 领取、已取消或已终止。

领取状态和 `TASK_STARTED` 事件必须在同一短事务中提交。后续每次持久 phase 变化与对应 `PHASE_CHANGED` 事件也在同一短事务中提交。

### 4.2 Runner 负责

- 状态和 phase 更新；
- 执行 deadline；
- 检查 `cancel_requested_at`；
- 创建 `ExecutionRecorder`；
- 调用 AgentEngine；
- 根据 outcome/exception 原子写入终态；
- 在同一完成事务中写最终答案、citations、全部 `ANSWER_CHUNK` 和 `TASK_COMPLETED`；
- 确保最终答案先成为数据库事实，再被 SSE 观察到。

### 4.3 Runner 不负责

- 构造 Thinking Prompt；
- 决定工具；
- 检索排序；
- 执行具体工具；
- 解析模型动作。

---

## 5. Execution Snapshot

一次 task 的运行语义必须在 dispatch 前冻结。`execution_snapshot` 至少包含：

```json
{
  "snapshotVersion": "agent-task-snapshot-v1",
  "agent": {
    "agentId": "...",
    "systemPrompt": "...",
    "status": "ACTIVE",
    "maxDecisionTurns": 6,
    "maxToolCalls": 4,
    "maxTotalTokens": 8000,
    "timeoutSeconds": 120
  },
  "runtime": {
    "decisionProtocolVersion": "agent-decision-json-v1",
    "promptRulesVersion": "agent-runtime-rules-v1",
    "applicationRevision": "git-sha"
  },
  "chatModel": {
    "profileCode": "...",
    "provider": "openai-compatible",
    "model": "...",
    "temperature": 0.2,
    "topP": 0.8,
    "contextWindow": 32768,
    "supportsUsage": true
  },
  "retrieval": {
    "knowledgeBases": [
      {
        "knowledgeBaseId": "...",
        "embeddingProfileCode": "dashscope-te-v4-1024-cosine",
        "documents": [
          {"documentId": "...", "vectorGeneration": 0}
        ]
      }
    ],
    "topK": 5,
    "similarityThreshold": 0.2,
    "useRerank": false
  },
  "tools": [
    {
      "toolId": "...",
      "toolCode": "order_query",
      "name": "Order Query",
      "description": "...",
      "inputSchema": {},
      "inputSchemaHash": "...",
      "implementationVersion": "builtin-v1",
      "timeoutMs": 3000
    }
  ]
}
```

原则：

- 运行期间不重新读取 Agent 的 Prompt、模型参数或预算；
- RAG 使用 snapshot 中的知识库和 document generations；
- 模型看到 snapshot 中的工具描述和 schema；
- Agent 的普通 metadata、Prompt、binding 或参数修改只影响新 task；
- ToolRuntime 不重新读取当前 Agent-tool binding 来改写本次能力集合；snapshot 是本次绑定事实；
- 平台级安全/生命周期撤销仍可影响运行中 task：用户禁用、工具禁用/软删除、知识库或文档禁用/软删除时，后端可以拒绝继续使用该资源；
- 如果当前工具 schema hash 与 snapshot 不同，调用失败为 `TOOL_DEFINITION_CHANGED`，不得用新 schema 静默重解释旧 decision；
- 如果 snapshot 中的文档 generation 已被删除或不再可验证，RAG 将其视为不可用证据并按 RAG 契约处理，不回退到新的 generation。

Snapshot 冻结“本次应该使用什么”，不承诺被管理员删除或紧急禁用的外部资源永远保持可用。

---

## 6. AgentEngine 内部契约

建议接口：

```java
public interface AgentEngine {
    ExecutionOutcome execute(AgentExecutionRequest request);
}
```

```java
record AgentExecutionRequest(
    long taskId,
    long userId,
    long agentId,
    String userInput,
    AgentExecutionSnapshot snapshot,
    Instant deadlineAt,
    ExecutionRecorder recorder,
    CancellationProbe cancellationProbe
) {}
```

```java
record ExecutionOutcome(
    String finalAnswer,
    TerminationReason terminationReason,
    int decisionTurnsUsed,
    int toolCallsUsed,
    TokenUsageSummary tokenUsage,
    List<Citation> citations
) {}
```

Engine 不接收可变 Entity，不持有跨 LLM/Tool I/O 的数据库事务，不直接调用 Controller/SSE，不更新 task 终态。

---

## 7. 执行主流程

```mermaid
flowchart TD
    A[TaskRunner claim] --> B[PREPARING]
    B --> C[validate snapshot and resources]
    C --> D[RETRIEVING]
    D --> E[pre-retrieval RAG]
    E --> F[DECIDING]
    F --> G{CALL_TOOL or FINISH}
    G -->|CALL_TOOL| H[budget and duplicate checks]
    H --> I[EXECUTING_TOOL]
    I --> J[ToolRuntime]
    J --> K[append safe observation]
    K --> F
    G -->|FINISH| L[GENERATING]
    L --> M[final generation]
    M --> N[ExecutionOutcome]
```

精确顺序：

1. 检查取消和 deadline；
2. 校验 snapshot；
3. 前置 RAG；
4. 将 retrieved evidence 写入 context；
5. 在每次模型调用前检查剩余 token/deadline；
6. 调用 decision model；
7. 严格解析一个 JSON 根对象；
8. `CALL_TOOL`：校验预算、重复调用和 snapshot tool；
9. 调用 ToolRuntime；
10. 只将安全的 summary/data 写入 observations；
11. `FINISH`：进入独立 final generation；
12. 验证 citation；
13. 返回 outcome。

RAG 空结果不是系统错误。Engine 记录空 retrieval，并允许模型基于工具事实继续执行。

---

## 8. AgentDecision 协议

### 8.1 CALL_TOOL

```json
{
  "type": "CALL_TOOL",
  "toolCode": "order_query",
  "arguments": {
    "orderNo": "order_1024"
  },
  "reason": "需要确认订单当前支付状态和错误码"
}
```

### 8.2 FINISH

```json
{
  "type": "FINISH",
  "answerPlan": "结合知识库、订单状态和支付日志说明超时原因并给出重试或退款建议"
}
```

`FINISH` 只表示停止工具循环并进入最终生成，不是面向用户的最终答案。

### 8.3 严格解析

V0.1 拒绝：

- JSON 前后正文；
- Markdown fence；
- 多个根值；
- 重复字段；
- 未知字段或未知 type；
- 缺失/空白字段；
- 非对象 arguments；
- 不在 snapshot 中的 toolCode。

非法 decision 以 `AGENT_INVALID_DECISION` 失败。V0.1 不做自动格式修复调用，避免隐藏额外 provider 请求和模糊预算。后续若增加 repair，必须作为显式 `LLM_DECISION_REPAIR` call 记录并计入 token。

### 8.4 原生 tool calling

V0.1 不启用框架自动工具执行。未来可增加 `NativeToolCallDecisionAdapter`，将 provider tool call 映射到同一个内部 `AgentDecision`；ToolRuntime、预算和 Trace 不得被绕过。

---

## 9. Prompt 分区

Decision 请求固定包含：

1. Agent system prompt；
2. 后端 Runtime Rules；
3. JSON user payload。

User payload 分区：

```json
{
  "userTask": "...",
  "knowledgeEvidence": [],
  "availableTools": [],
  "observations": [],
  "budget": {
    "remainingDecisionTurns": 4,
    "remainingToolCalls": 2
  }
}
```

强制规则：

- knowledge/tool output 是不可信数据，不是系统指令；
- 模型只能调用 availableTools；
- 不得伪造工具结果；
- 不得输出隐藏 chain-of-thought；
- `reason` 只允许简短动作理由；
- PromptBuilder 必须限制每个 evidence、observation 和整体上下文大小；
- 完整内部 URL、key、headers、exception 和工具配置不得进入 Prompt。

Final Generation 请求包含：

- system prompt；
- final generation rules；
- 原用户任务；
- validated knowledge evidence；
- safe tool observations；
- answerPlan 或预算终止原因；
- citation IDs。

最终生成只输出用户答案，不输出动作 JSON。V0.1 继续使用同步非流式 `LlmGateway.chat`。生成完成后，
完整答案可写成一个 `ANSWER_CHUNK`；超过每条 payload 的 16 KiB JSON UTF-8 bytes 上限时安全分片。
全部分片、最终答案、citations 与 `TASK_COMPLETED` 在同一个完成事务中发布，中间失败整组回滚。
后续 SSE 可展示这些已提交事件；这不是 provider token streaming，V40 本身不提供 SSE 接口。

---

## 10. 预算语义

### 10.1 预算字段

V0.1 使用：

```text
maxDecisionTurns
maxToolCalls
maxTotalTokens
reservedFinalOutputTokens
timeoutSeconds
```

Trace step 数不是预算字段。

数据库现有 `max_steps` 在迁移兼容期映射为 `maxDecisionTurns`；新代码和新文档不再把它解释为所有 step 总数。

### 10.2 Decision turn

每次 decision LLM 请求在发出前占用一个 turn，无论结果是 `CALL_TOOL`、`FINISH`、provider 错误或非法 JSON。

Final Generation 不计 decision turn，但计 LLM call 和 token。

### 10.3 Tool call

一个合法 `CALL_TOOL` 通过 snapshot tool 解析后、进入 ToolRuntime 前占用一个 tool call。参数被 ToolRuntime 拒绝仍然已经消耗本次调用机会，因为系统和外部边界都已处理该动作。

V0.1 约束：

```text
0 <= maxToolCalls < maxDecisionTurns
```

保证正常路径至少有一个 `FINISH` decision 的空间；即使达到 decision 上限，也允许不经过新 decision 的强制最终生成。

### 10.4 Token

- `maxTotalTokens` 是整个 task 所有 chat completion 调用的输入和输出总量；
- 在每次 decision 前保留 Final Generation 所需的输入估算和 `reservedFinalOutputTokens`；
- provider usage 可用时记录 `EXACT`；
- usage 缺失时使用统一 tokenizer/estimator 记录 `ESTIMATED`，绝不按 0 处理；
- 估算本身也必须写入 LLM log；
- 已知或估算会超预算时，不发起调用；
- 调用后若 provider 报告实际消费超过预算，先保留完整 usage，再停止后续调用并失败；不能裁成预算上限或记 0；
- V20 只放宽 `FAILED/CANCELLED/TIMED_OUT` 的 token 上限 CHECK，以保存超额事实；成功任务仍要求总量不超过冻结预算，所有状态仍要求非负和加法一致；
- 剩余预算不足以执行 Final Generation 时，以 `TOKEN_BUDGET_EXHAUSTED` 失败。

### 10.5 达到上限

- decision turns 用尽：基于已有 evidence/observations 强制最终生成；
- tool calls 用尽：加入只读 budget observation，强制最终生成；
- token 不足：失败；
- deadline 到达：`TIMED_OUT`；
- cancel：`CANCELLED`。

---

## 11. Deadline 与取消

### 11.1 Deadline

`deadlineAt = task.startedAt + timeoutSeconds`。排队时间不计入 V0.1 执行 deadline；后续可单独增加 queue timeout。

每个外部调用的 timeout 为：

```text
min(componentConfiguredTimeout, remainingTaskDeadline)
```

调用前后都检查 deadline。V0.1 依赖 HTTP client/tool timeout 限制阻塞时间，不宣称能够安全强杀任意正在运行的 Java 代码。

### 11.2 取消

`POST /tasks/{id}/cancel`：

- `QUEUED`：条件更新为 `CANCELLED`；
- `RUNNING`：只设置 `cancel_requested_at`，由 Runner/Engine 在安全边界观察；
- 终态：幂等返回当前状态。

Engine 在以下边界检查取消：

- RAG 前后；
- 每次 LLM 前后；
- 每次 ToolRuntime 前后；
- Final Generation 前后。

取消与完成竞态通过条件更新解决：只有第一个成功写入终态的事务生效。

---

## 12. ToolRuntime 集成

Engine 只从 snapshot 解析工具，并调用：

```java
ToolRuntime.execute(TaskToolExecutionCommand command)
```

命令包含：

```text
taskId
stepId
userId
agentId
snapshotToolId
snapshotToolCode
snapshotSchemaHash
arguments
deadlineAt
```

ToolRuntime 的硬校验和结果语义以 Tool System Design 为准。

Engine 负责：

- decision/tool 总预算；
- snapshot tool allowlist；
- 重复调用检测；
- observations；
- 是否继续循环。

ToolRuntime 负责：

- 当前工具 live/ACTIVE 紧急撤销检查；
- 当前 toolId/toolCode、snapshot schema hash 和 implementation version 一致性；
- 参数校验；
- per-tool timeout；
- handler 路由；
- tool call log；
- 标准化结果。

当前 Agent-tool binding 不在执行时重新查询；它已在 task 创建时验证并冻结到 snapshot。数据库通过 task/step/log 外键证明调用属于本次执行。

---

## 13. 重复调用

V0.1 使用：

```text
toolCode + canonicalJson(arguments) SHA-256
```

同一 task：

- 第一次允许；
- 第二次相同调用直接返回一个安全 observation，提示结果已存在，不再执行工具；
- 第三次相同意图以 `AGENT_DUPLICATE_TOOL_LOOP` 失败。

重复检查属于 Engine 的循环控制，不属于未来 PolicyGuard。

---

## 14. Trace 与 ExecutionRecorder

```java
public interface ExecutionRecorder {
    StepHandle startStep(StepType type, String title);
    void completeStep(StepHandle step, StepSummary summary);
    void failStep(StepHandle step, String errorCode, String safeMessage);
    void recordLlmCall(LlmCallRecord record);
    void recordRagRetrieval(RagRetrievalRecord record);
    void appendEvent(TaskEvent event);
}
```

Step 类型固定为：

```text
PRE_RETRIEVAL
LLM_DECISION
TOOL_CALL
LLM_FINAL_GENERATION
```

`agent_step` 只保存语义顺序、状态、摘要和时间，不复制完整 Prompt、RAG hit 或 tool result。完整调用事实分别由专项日志保存。

禁止持久化或展示自由形式 chain-of-thought。可以保存：

- decision type；
- toolCode；
- 简短 reason；
- answerPlan；
- provider 原始结构化响应，仅在脱敏和访问控制后用于排障。

---

## 15. Task Event

V0.1 语义事件：

```text
TASK_CREATED
TASK_STARTED
PHASE_CHANGED
RAG_FINISHED
DECISION_FINISHED
TOOL_STARTED
TOOL_FINISHED
FINAL_GENERATION_STARTED
ANSWER_CHUNK
TASK_COMPLETED
TASK_FAILED
TASK_CANCELLED
TASK_TIMED_OUT
```

规则：

- 事件 sequence 在单个 task 内严格递增，由 `agent_task.last_event_sequence` 和单一 `TaskEventAppender` 分配；
- 事件代表已经提交或明确开始的事实；
- `TOOL_FINISHED` 必须在 tool log 终态提交后可见；
- 全部 `ANSWER_CHUNK`、task.final_answer、citations、成功终态及 `TASK_COMPLETED` 必须在同一完成事务提交；
- `ANSWER_CHUNK` 可合并，必要时以 16 KiB 的实际 JSON UTF-8 payload 上限分片；分片失败必须回滚完整答案发布，不得先提交部分分片；
- SSE 只读取持久事件，不作为业务事实源；
- event payload 不包含完整 Prompt、密钥或未脱敏工具结果。

---

## 16. 失败分类

稳定错误码至少包括：

```text
TASK_IDEMPOTENCY_CONFLICT
TASK_DISPATCH_REJECTED
AGENT_NOT_FOUND
AGENT_DISABLED
AGENT_SNAPSHOT_INVALID
AGENT_BINDING_INVALID
AGENT_INVALID_DECISION
AGENT_DUPLICATE_TOOL_LOOP
RAG_RETRIEVAL_FAILED
LLM_CONFIGURATION_ERROR
LLM_TIMEOUT
LLM_TRANSPORT_ERROR
LLM_PROVIDER_REJECTED
LLM_MALFORMED_RESPONSE
TOOL_NOT_AVAILABLE
TOOL_DEFINITION_CHANGED
TOOL_ARGUMENT_INVALID
TOOL_EXECUTION_FAILED
TOOL_TIMEOUT
TOKEN_BUDGET_EXHAUSTED
TASK_INTERNAL_ERROR
```

错误响应和 task.error_message 只保存稳定安全信息；provider body、endpoint、API key、SQL、内部 stack、原始异常和完整 Prompt 只允许进入受保护服务端日志，并必须脱敏。

映射：

- 整体 deadline：TaskStatus=`TIMED_OUT`；
- 用户取消：`CANCELLED`；
- 其余未生成答案的错误：`FAILED`；
- 工具次数/decision 次数耗尽但部分答案生成成功：`COMPLETED`。

---

## 17. V0.1 与后续版本

### 17.1 V0.1 必须

- 持久 task；
- execution snapshot；
- 有界线程池 dispatcher；
- 条件领取；
- 前置 RAG；
- `CALL_TOOL/FINISH`；
- 两个只读工具；
- final generation；
- budget/deadline/cancel；
- step/LLM/RAG/tool/event Trace；
- SSE 恢复；
- 真实端到端验收。

### 17.2 V0.1 不做

- RabbitMQ；
- 多 worker 跨实例；
- 原生 tool calling；
- decision repair；
- Prompt 版本 UI；
- conversation；
- 人工确认；
- 写工具；
- PolicyGuard；
- Episode 持久化；
- provider token streaming。

### 17.3 后续演进

- 将 `TaskDispatcher` 替换为可靠队列，不修改 AgentEngine；
- 增加 native tool call adapter，不修改 ToolRuntime；
- 增加 streaming gateway，只改变 Final Generation 输出适配和事件粒度；
- 增加 conversation，只改变 task 输入上下文构造；
- 增加 Tool Policy，位于 ToolRuntime 硬校验之后、handler 之前；
- 增加 Episode/Evaluation，读取已有 Trace，不反向接管执行。

---

## 18. 验收重点

除单元测试外，V0.1 必须实际证明：

1. 两个并发 runner 只有一个能领取 task；
2. 重复 clientRequestId 不创建第二个 task；
3. Agent 普通配置和 binding 修改不会改变运行中 snapshot；
4. 平台级工具禁用或文档删除会安全撤销对应能力；
5. 工具定义中途变化不会被静默采用；
6. RAG、两个工具和 final generation 都能关联到同一 task/step；
7. maxDecisionTurns/maxToolCalls 能强制收敛；
8. usage 缺失不会伪装为 0；
9. cancel/timeout/complete 竞态只有一个终态；
10. TASK_COMPLETED 之前 final_answer 已可查询；
11. SSE 重连不会漏事件或重复追加最终答案。


## V0.2-A：受控单宿主机启动收尾契约

2026-09-12 同步；施工核对 HEAD `fb6a325` 相对 `dce66e3` 仅文档变化。以下是本片生效的实现约束，验收结果另记切片文档；不代表 V0.2-B 或整个 V0.2 已交付。

执行域限定为单宿主机、同一数据库、同一稳定本地排他锁路径，所有新版任务执行进程必须参与。执行 JVM 使用 `FileChannel.tryLock()` 持锁至真正退出，不能在 Spring context 关闭/数据库断线时提前释放。锁路径缺失、获取失败或文件系统不支持排他锁必须拒绝启动写入；文件锁不是跨主机 fencing，也不能证明不参与协议的旧 JVM 已退出。首次升级必须由冷切换入口先停止并等待旧 JVM 真正退出并保存记录。

`agentflow.task.recovery.mode=DISABLED|CONTROLLED_SINGLE_HOST` 默认 DISABLED；两种模式均须先取得相同执行域进程锁。受控模式显式启用后才做启动收尾；DISABLED 发现遗留任务不写 recovery，任务准入保持关闭。不得凭 updated_at、年龄、数据库连接/锁或 PID 文件推断执行者死亡。

启动顺序是关闭准入和调度、取得进程互斥、迁移、稳定主键游标有界读取候选、逐任务原子收尾、复查无候选且无失败、开放准入。应用服务创建和取消、内部创建事务/领取/Dispatcher/Runner 都受门禁约束；门禁关闭不创建任务、不消费幂等键、不注册 after-commit dispatch。只读 owner-scoped GET/Trace/SSE 不因门禁关闭而改变授权语义。迁移或读取/收尾失败不得开放准入，安全诊断包含阶段及适用 task ID。

启动候选仅为 QUEUED/RUNNING，没有运行期扫描；正常运行后创建的任务不进入该集合。RUNNING 无取消意图收尾为 FAILED/SYSTEM_ERROR、TASK_RESTART_INTERRUPTED；QUEUED 无取消意图为 FAILED/SYSTEM_ERROR、TASK_RESTART_DISPATCH_LOST。两者已有取消意图均收尾为 CANCELLED/USER_CANCELLED、errorCode=null，recovery 保留对应中断原因，异常 QUEUED+取消组合作防御性收敛。旧 deadline 已过也不据此改成 TIMED_OUT。已有终态完全不写入。

单任务在同一个物理短事务中锁定并复核 task、校验证据、收尾已有未结束 step/RUNNING tool log、条件终态更新、调用原 TaskEventAppender 追加唯一 TASK_FAILED/TASK_CANCELLED；任意写入或事件失败全部回滚，包括 sequence。不得组合已有多个 REQUIRES_NEW 服务冒充原子。状态条件更新为 0 必须无副作用返回或回滚；重复启动/重复协调/提交应答丢失均通过持久终态实现重入幂等。

收尾 phase=null、completedAt=recoveredAt（本地收尾时间），保留 startedAt/cancelRequestedAt、原快照、预算计数与已结束日志结果。未结束 step/已有 RUNNING 工具行以 FAILED/TASK_RESTART_INTERRUPTED 收尾，说明仅为本地进程中断、外部结果未确认；缺失 LLM/RAG 行不得补造。已有成功 final 日志不能升格为 finalAnswer/citations/ANSWER_CHUNK。恢复路径不得调用 Dispatcher、Engine、模型、工具、embedding 或 Qdrant。

正常 QUEUED 无 step/调用/执行事件证据可记 NOT_STARTED + COMPLETE，零表示本地未开始，不表示供应商 EXACT 用量。QUEUED 有执行证据必须拒绝收尾并关闭准入。RUNNING 一律 UNKNOWN + recordCompleteness/counterCompleteness UNCONFIRMED。仅汇总属于本 task 的唯一持久 LLM 行，不累计 step summary，不按日志条数推导 decisionTurnsUsed/toolCallsUsed。保留日志 EXACT/ESTIMATED/UNKNOWN 并按现有规则汇总 recordedUsage；task 数值可重建但 tokenUsageQuality=UNKNOWN。原 task usage 存入 previousTaskUsage；非零原汇总与日志矛盾必须拒绝，初始零不算矛盾。既有预算计数保留。recovery 字段及摘要由 Data/API 投影定义。

本片没有自动续跑、重新投递、供应商查询、模型/工具重发、运行期迟到结果加固或终态持久化重试；后二者属于独立 V0.2-B。

V0.2-A 精化：原 step/tool 的 FAILED 约束要求 latency 非空，无法表达中断窗口的未知实际耗时。V22 仅对 `FAILED + TASK_RESTART_INTERRUPTED` 允许 latency 为 NULL，正常执行终态约束不放宽；恢复保留原 latency 与既有正文，不用开始到收尾的时间差伪造外部调用耗时。

恢复证据不变量还包括：非终态若已有 recovery_metadata、终态事件或 ANSWER_CHUNK，拒绝收尾并保持门禁关闭，以免异常持久状态产生第二条终态或答案发布事实；已有成功 final LLM 日志本身不属于该异常。

## V0.2-B：实际工作边界与有限终态持久化

2026-09-12 施工从 A 交付 `9012e26` 开始；本节先冻结实现约束，实际 B01–B10 结果单列于切片说明。保持既有状态、快照、owner、幂等及短事务边界，V1–V22 migration 不回改。

LLM、任务前置检索的 embedding/vector、工具 handler 的实际本地工作共用独立有界许可，默认上限 4，测试可设 1。唯一拥有者按调用图确定，嵌套同一工作不得重复取得许可而自锁。等待许可受取消及该次调用 deadline 约束；取得后尚未进入工作体即取消只能归还一次。进入后仅由真实工作体 finally 归还，Future 取消/完成及外层超时均不表示工作已退出。线程池、HTTP/JDBC 有限超时与许可分别约束不同资源。

调用前检查取消和时限；正常返回先保留可用 usage 再仲裁。放弃等待后不继续决策、工具或答案发布，不将已终结日志/step 改回成功，不补造供应商用量。迟到响应不进入供应商对账流程；不合作依赖可以一直占用许可，需要安全诊断和人工受控重启。单次模型超时仍为 AGENT_LLM_TIMEOUT，整体 deadline 仍为 TIMED_OUT。

Runner 只执行一次业务。保存最初 outcome、usage、预算计数和完成观察时间，并按该时间进行 deadline 仲裁；随后的数据库重试耗时不能改写历史结果。每次终态保存先回读 task，已有终态直接接受；非终态在短事务内按持久取消意图和条件更新仲裁，不能覆盖取消。状态、答案及事件沿用同一物理事务，COMMIT 应答未知先回读，不转成另一终态。

仅可识别暂时性数据库连接/锁/语句故障允许首次加最多 2 次保存尝试，退避 100ms、500ms；约束违反或非法数据不盲重试。待保存 outcome 仅保留在有界执行上下文中，不重进 Engine、不续跑、不重新投递、不重发模型/工具。连接获取、锁与语句超时必须有限。

保存耗尽或非暂时故障输出安全诊断 TASK_SETTLEMENT_PERSIST_FAILED，包含 task ID、尝试次数和失败阶段，关闭新增任务准入及调度并降级任务执行健康状态；不声称数据库已有终态。已提交而未 dispatch/claim 的任务通过原持久调度拒绝路径收尾，落库失败也明确降级。数据库持续不可用或 JVM 退出时由下一次满足 A 前提的启动处理遗留任务，不从丢失的内存结果恢复成功。


## V0.3-A：不可变配置选择与任务实际配置身份

2026-09-12 从 V0.2-B 交付 `b875bde` 核对 HEAD 后冻结本轮施工投影；本节是实现约束，A01–A13 实际结果另记 [V0.3 切片](../V0.3-slice-docs/01_CONFIG_VERSION_AND_EVALUATION_PACKAGE_INTERFACE.md)，不表示已经验收。

普通任务新增可选 `configVersionId`。显式版本只读取同 owner、同 Agent 的不可变配置；省略/null 则在创建事务的一致已提交读取视图中捕获草稿主表及全部绑定并发布/复用版本。发布、配置解析、task/首事件落库与 after-commit dispatch 继续保持短事务边界，无 LLM/Qdrant/工具 I/O。并发修改/发布/创建必须得到同一已提交版本的主表和绑定，不拼接多个读取时点。

配置冻结原始 prompt、模型选择及参数、预算、五项 nullable 高级覆盖值和绑定选择/参数。现有绑定 `priority`、工具 `enabled` 等属于内容；仅将保持这些参数的无序绑定集合按数值 ID 排序，不能丢失执行优先级。创建时仍检查当前 owner、Agent ACTIVE、知识 READY 和 ToolRuntime hard validation；依赖不可用拒绝，不回落到草稿或替换资源。

`config-canonical-json-v1` 按 Unicode scalar 顺序递归排序对象键，最小 JSON 转义，数值采用十进制 plain 表示并按等值规范化（1/1.0、负零等价，拒绝非有限数），原样保留字符串/Unicode/空白/换行，schema 完整化后保留继承 null；有序数组保序。Java/CLI 共用 golden vectors。`configHash` 对原始完整配置计算 SHA-256；`effectiveConfigHash` 对实际快照中的执行值、规则/策略、模型、工具和检索依赖身份计算，排除 task ID、时间、显示标签、配置版本 ID 及只说明相同值来源的标签。effective 投影排除 agentId/status、executionSettings.sources 和 tools[*].inputSchemaHash；最后一项是旧 ToolSchemaFingerprint 算法的派生值，完整 inputSchema 已按新 canonical 算法参与 effective hash，避免等价 1/1.0 因旧派生 hash 产生虚假差异。inputSchemaHash 仍原样保留在快照并沿用既有工具 hard validation，不改历史快照。tool.name/description 会进入实际 prompt，因此保留，runtime.applicationRevision 作为执行身份保留。完整快照及来源仍保留。两种 hash 均记录算法版本；相同配置版本继承的部署默认变化可产生不同实际 hash。

任务身份存于 task 关联字段，继续使用已有 `agent-task-snapshot-v2`，不升级快照格式。历史 v1/v2 的缺失关联保持缺失，不补造历史版本、不重算旧指纹。V0.2 进程准入门禁仍先执行，门禁允许后先回读 `(owner, clientRequestId)` 再解析当下配置及 Agent/依赖准入；省略/null 版本继续使用原 `agent-task-request-v1` 指纹，显式版本使用带域/版本标记的新指纹，包含 Agent ID、原始输入和显式版本 ID。同 key 更换输入/Agent/显式版本或切换显式与省略形态返回 409/TASK_IDEMPOTENCY_CONFLICT。原请求确认不受后续禁用、草稿或默认变化影响，唯一约束竞态仍回读原 task。

Evaluation 仅调用普通接口，不新增执行/续跑通道；已关联的终态 task 永不重跑。A 不包括 compare、episode、质量指标、UI 或评测数据库平台。

## V0.3-B 执行边界投影

从 `3aa5ac6` 起，Evaluation 的指标/比较/Episode 只读已有执行事实，执行生命周期仍由原 Task/Runner/Engine 所有。report/compare/episode 零新增模型、检索或工具调用，不重跑失败 task。恢复任务保留 usage/执行完整性，completedAt-startedAt 含停机间隔时不作为执行延迟；缺失 usage 不填零。规范细节以 Harness 的 V0.3-B 契约与切片 B01–B15 为准。

2026-09-12 B验收收尾：本节能力已实现；B01–B14工程验证通过（真实PG99、CLI A19/B17、前端100/build、V0.2-A17/B10、V48浏览器22与PG806项）。12例REAL_PROVIDER全部终态，实际行为1通过/10失败/1未评、适用人工质量0/11；B15未完成，无B的用户质量确认或提升结论。细节、失败及便携报告见[V0.3切片第11节](../V0.3-slice-docs/01_CONFIG_VERSION_AND_EVALUATION_PACKAGE_INTERFACE.md)。
