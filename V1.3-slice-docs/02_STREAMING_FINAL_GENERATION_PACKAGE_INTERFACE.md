# V1.3-B 施工契约：Provider Token Streaming 最终生成与批聚合落盘

> 文档日期：2026-12-24。
> 审查基线：V1.3-A commit `81ec6fa`；本切片仅对 `LLM_FINAL_GENERATION` 引入真实 Provider SSE Token Streaming、双阈值批聚合短事务持久化、`firstTokenLatencyMs`（TTFT）观测、前端实时草稿与终态权威收敛及真实浏览器 5 场景 E2E 验证。
> 状态：**V1.3-B 实现与验收已完成（后端/HTTP SSE/PG18 40/40 + 前端 156/156 与构建 + 真实 Chromium 浏览器 5/5 全通过）**。
> 契约来源：[V1.3 规划：Hybrid Search / Rerank、流式最终生成与决策自愈](../spec-docs/agentflow-hub-v1.3-rag-streaming-and-repair-plan.md)。

## 1. 目标与切片边界

- 1.1 纳入 V1.3-B：
  - **增量 Flyway 迁移 `V30`**（[V30__add_final_streaming_and_ttft.sql](../backend/src/main/resources/db/migration/V30__add_final_streaming_and_ttft.sql)，`V1–V29` 零改动）：
    - 为 `agent_app` 新增可空列 `final_streaming_enabled BOOLEAN`（`NULL` 继承部署默认 `false`）；
    - 为 `llm_call_log` 新增可空诊断列 `first_token_latency_ms BIGINT`（`CHECK (first_token_latency_ms IS NULL OR first_token_latency_ms >= 0)`）与 `streaming_applied BOOLEAN`。
  - **Provider SSE 流式契约与取消隔离**：
    - 扩展 [LlmGateway.java](../backend/src/main/java/com/agentflow/infra/llm/LlmGateway.java)（`streamChat(LlmChatRequest, Consumer<String>)`）、[LlmChatResult.java](../backend/src/main/java/com/agentflow/infra/llm/LlmChatResult.java)（`firstTokenLatencyMs`）与 [LlmFailureType.java](../backend/src/main/java/com/agentflow/infra/llm/LlmFailureType.java)（`STREAM_INTERRUPTED`）；
    - 扩展 [SpringAiConfig.java](../backend/src/main/java/com/agentflow/config/SpringAiConfig.java)（WebClient 配置 `JdkClientHttpConnector` 与 `TimeoutAwareChatModel.stream(Prompt, int)`）与 [SpringAiOpenAiCompatibleLlmGateway.java](../backend/src/main/java/com/agentflow/infra/llm/SpringAiOpenAiCompatibleLlmGateway.java)：
      - 流式请求显式携带 `streamUsage(true)`（OpenAI 协议 `stream_options: { include_usage: true }`）；
      - 通过有界事件队列 + `Disposable` 订阅在调用线程按序消费 delta，测算真实首字延迟 `firstTokenLatencyMs`（TTFT）；
      - 消费端抛出中断/取消/超限异常时立即 `dispose()` 切断上游连接；若上游 SSE 未出现任何有效 `finishReason` 即断流或报传输异常，统一 fail-closed 为 `LlmFailureType.STREAM_INTERRUPTED`（任务错误码 `LLM_STREAM_INTERRUPTED`）；若末帧未返回 usage，严格沿用既有保守估算器记为 `ESTIMATED`，绝不记 0。
  - **双阈值批聚合器与独立短事务持久化（严禁逐 token 写库）**：
    - 新增 [StreamChunkAggregator.java](../backend/src/main/java/com/agentflow/agent/engine/StreamChunkAggregator.java)：内存有界（192 KiB 总输出上限），每次收到 delta 前执行取消/deadline 边界校验；仅在 `距上次落盘 >= 150ms 且缓冲非空` 或 `缓冲 UTF-8 >= 256 bytes` 时触发落盘，且每次落盘严格按 Unicode 码点边界拆分，确保单条序列化 `ANSWER_CHUNK` JSON payload 严格 `<= 16 KiB`；
    - 扩展 [AgentTaskLifecycleTransactionService.java](../backend/src/main/java/com/agentflow/agent/task/service/AgentTaskLifecycleTransactionService.java)（`appendStreamedAnswerChunk`）：每次批聚合刷出在独立 `REQUIRES_NEW` 短事务内锁任务行、核验 `RUNNING && cancel_requested_at IS NULL` 后通过 `TaskEventAppender` 顺序写入 `ANSWER_CHUNK`，绝不在流式 HTTP 期间持有数据库连接；
    - 扩展 [TaskSnapshotAgentExecutor.java](../backend/src/main/java/com/agentflow/agent/engine/TaskSnapshotAgentExecutor.java)（`callStreamingFinalLlm`）与 [TaskExecutionOutcome.java](../backend/src/main/java/com/agentflow/agent/task/execution/TaskExecutionOutcome.java)（`completedStreamed`）：流结束后刷出尾片、执行既有 Citation 白名单校验；校验通过后在终态事务原子写入 `final_answer` + `citations` + `TASK_COMPLETED`（跳过重复拆分 `ANSWER_CHUNK`）；若校验失败（`AGENT_INVALID_CITATION`）、中途取消（`TASK_CANCELLED`）或断流（`LLM_STREAM_INTERRUPTED`），终态事务不发布 `final_answer`。
  - **配置、快照与前端实时流式收敛**：
    - 扩展 `TaskExecutionProperties`、`AgentApp`、`AgentAppMapper`、`Create/UpdateAgentAppRequest` + 反序列化器、`AgentAppResponse`、`AgentAppService`、`AgentExecutionOptionsResponse`（`defaults.finalStreamingEnabled`、`capabilities.streamingSupported`）、`AgentExecutionSettingsPolicy`、`ResolvedAgentExecutionSettings`、`AgentConfiguration.Overrides` 与 `PublicTaskTraceProjector`；
    - 前端 [AgentConfigurationForm.vue](../frontend/src/components/AgentConfigurationForm.vue) 新增“流式最终生成”配置；[TaskPage.vue](../frontend/src/pages/TaskPage.vue) 与 [AnswerPanel.vue](../frontend/src/components/AnswerPanel.vue) 在 `GENERATING` 阶段展示真实流式增量草稿与“生成中”轻提示；[runtime.ts](../frontend/src/stores/runtime.ts) 在收到非 `COMPLETED` 终态事件或重建非 `COMPLETED` 终态 Trace 时立即清除未认证草稿；[TracePage.vue](../frontend/src/pages/TracePage.vue) LLM Tab 展示 `流式` 标签与 `TTFT X ms`。
- 1.2 明确不纳入 V1.3-B：
  - `LLM_DECISION` 阶段的流式思考或思维链展示（决策调用严格保持同步完整返回）；
  - 逐 token 写入 PostgreSQL `agent_task_event`；
  - 前端假打字机动画或绕过终态 `GET /tasks/{taskId}` 权威收敛。

## 2. 验收结果与证据分层

- 2.1 后端单元测试 + 回环 HTTP SSE 线协议测试 + 真实临时 PostgreSQL 18 集成测试：
  - `bash scripts/v13b-streaming-acceptance.sh` `[1/2]`（证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v13b-streaming.uqYkCe`）：**40/40 通过**（`StreamChunkAggregatorTest` 3、`SpringAiOpenAiCompatibleLlmGatewayHttpTest` 18、`V13BStreamingPostgresIntegrationTest` 2、`AgentAppMapperTest` 8、`AgentConfigurationTest` 9）：
    - 线协议测试实测 `streamChat` 向回环 OpenAI 兼容服务端发送 `stream: true` + `stream_options.include_usage: true`，正确逐片回调 delta、记录 `firstTokenLatencyMs` 与末帧 exact usage，且在未返回 `finish_reason` 的中途截断 SSE 场景下准确抛出 `LlmFailureType.STREAM_INTERRUPTED`；
    - `StreamChunkAggregatorTest` 实测 10 个连续小 token 不会逐 token 刷盘，跨 150ms 或 >= 256B 时批聚合刷出，45 KB 多字节 Emoji 文本按 Unicode 码点安全切分且每条 JSON payload 严格 `<= 16 KiB`；
    - `V13BStreamingPostgresIntegrationTest` 实测真实 PG18 应用 `V1–V30`，验证多段流式 `ANSWER_CHUNK` 拼接与权威 `final_answer` 字节一致、`first_token_latency_ms >= 0`、`streaming_applied = true`、`COMPLETE` Episode；并验证中途 `STREAM_INTERRUPTED` 落盘 `FAILED / LLM_STREAM_INTERRUPTED` 且 `final_answer IS NULL`。
- 2.2 真实 Chromium 浏览器 5 场景 E2E 验收：
  - `bash scripts/v13b-streaming-acceptance.sh` `[2/2]`（`frontend/e2e/streaming-workflow.spec.ts`，证据 `agentflow-v13b-streaming.uqYkCe`）：**5/5 通过（14.5s）**：
    1. **渐进增量渲染与权威收敛**：浏览器在终态前实时观测到 `PROGRESSIVE_ALPHA` 出现且尚未出现 `PROGRESSIVE_GAMMA`，终态后收敛为带 `[S1]` 引用的权威答案，PG18 核验 `ANSWER_CHUNK >= 3` 且单事件 payload `<= 16 KiB`，Trace 页 LLM Tab 展示 `流式` 与 `TTFT X ms`，Episode 为 `COMPLETE`；
    2. **流中途断网 + 瞬断重连零丢失零重复**：收到首段分片后触发真实浏览器 `offline -> online` 并伴随一次 SSE 请求中止，客户端基于 `lastProcessedSequence` 游标无缝续接，最终文本与 `GET /tasks/{taskId}` 完全一致且 `STREAM_CHUNK_0/1/2` 各自精确出现 `1` 次；
    3. **流中途 `page.reload()` 恢复**：流式进行中刷新页面，回放已持久化分片并继续接流收敛；
    4. **Citation 校验失败丢弃草稿**：先看到流式草稿 `BAD_CITE_PART_1`，末段出现非法 `[S99]` 后任务进入 `FAILED / AGENT_INVALID_CITATION`，前端立即清空未认证草稿（刷新后仍为空），PG18 `final_answer IS NULL`；
    5. **流中途取消丢弃草稿**：看到 `CANCEL_PART_1` 后点击“取消任务”，任务进入 `CANCELLED`，前端清空未认证草稿，PG18 `final_answer IS NULL`。
- 2.3 前端单元测试与生产构建：
  - `npm --prefix frontend test && npm --prefix frontend run build`：**14 文件 156/156 通过**，`vue-tsc --noEmit && vite build` 零错误通过。
- 2.4 边界说明：
  - V1.3-B 浏览器与 PG18 验收采用受控流式 fixture（真实 PG18 + 真实生产前后端 HTTP/SSE/聚合器/状态机 + 真实 Chromium），HTTP SSE 线协议由 loopback Wire 测试覆盖，不替代外部云模型商在线吞吐压测。

## 3. 面试问题与回答

- **问题 1：为什么只对 `LLM_FINAL_GENERATION` 开启流式，而禁止 `LLM_DECISION` 流式化？**
  - **回答**：`LLM_DECISION` 输出的是供系统执行的内部动作协议（严格 JSON 或 Native Tool Call），在完整响应到达并通过 `AgentDecisionParser` / Schema 校验之前，既不能执行工具也不能向用户展示中间内容；对决策阶段流式化不会降低用户可见首字延迟，反而增加协议碎片处理和思维链泄露风险。`LLM_FINAL_GENERATION` 才是面向用户的长文本输出，只对它开启流式即可显著改善首字响应体验（TTFT），同时把流式复杂度严格隔离在单一阶段。
- **问题 2：为什么采用时间/字节双阈值批聚合（`>= 150ms` 或 `>= 256B`）+ 独立短事务写库，而不是逐 token 落盘或用内存直推不落盘？**
  - **回答**：逐 token 写库会把一次 1,000 token 的回答放大成 1,000 次 PostgreSQL 事务和 `agent_task_event` 行写放大，拖垮数据库连接池；而纯内存推送不落盘又会破坏项目既有核心不变式——“SSE 断网重连和页面刷新只需按 `lastProcessedSequence` 游标回放持久事件，绝不丢段也不重发任务”。双阈值批聚合把几十个连续小 token 合并为一次有界（`<= 16 KiB` 且按 Unicode 码点安全切分）短事务 `REQUIRES_NEW` 写入，既不长时间占连接、避免行爆炸，又完整保留了可恢复 SSE 游标语义。
- **问题 3：流式已经把草稿分片写入了 `agent_task_event`，如果流结束时引用白名单校验失败或用户中途点击取消，如何保证不残留错误答案？**
  - **回答**：架构上严格区分“临时草稿流（`ANSWER_CHUNK`）”与“唯一权威答案（`agent_task.final_answer` + `citations`）”。流式期间只追加 `ANSWER_CHUNK`，绝不写 `agent_task.final_answer`；流结束后必须通过 `validateCitations` 白名单校验，才在同一终态事务原子提交 `COMPLETED` 与 `final_answer`。一旦引用校验失败、断流或中途取消，任务进入 `FAILED` / `CANCELLED` 且数据库 `final_answer` 保持 `NULL`；前端 `stores/runtime.ts` 在收到非 `COMPLETED` 终态事件或刷新重建非 `COMPLETED` 终态 Trace 时，立即丢弃 `ANSWER_CHUNK` 拼接的未认证草稿，保证用户界面与数据库真相完全一致。
- **问题 4：流式模式下如何避免上游断流被误判为正常结束，以及如何统计 Token 用量？**
  - **回答**：`SpringAiOpenAiCompatibleLlmGateway.streamChat` 在请求中显式设置 `streamUsage(true)`（即 OpenAI `stream_options.include_usage=true`），并持续追踪每个 SSE 帧的 `finishReason`、`usage` 与首非空文本帧时间（`firstTokenLatencyMs`）。若流正常结束但未观测到任何有效 `finishReason`（例如代理或上游在半途静默断连），直接 fail-closed 抛出 `LlmFailureType.STREAM_INTERRUPTED`（映射为 `LLM_STREAM_INTERRUPTED`）而非把半截回答当成成功；若 provider 末帧未返回 usage，则用估算输入 + 实际已生成文本估算输出并标记 `TokenUsageQuality.ESTIMATED`，确保预算记账保守且不漏计。
