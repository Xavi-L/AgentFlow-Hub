# AgentFlow Hub V1.3 规划：Hybrid Search / Rerank、流式最终生成与决策自愈

> 文档状态：**NORMATIVE-PLANNING（规划已冻结，尚未施工）**  
> 权威范围：新 V1.3（Agent 第二梯队能力）目标、零新中间件 Hybrid Search + Rerank、真实 Provider Token Streaming 与显式 `LLM_DECISION_REPAIR`、数据/API/前端投影、分片顺序与 Release Gate  
> 前置依赖：`V1.0`–`V1.2`（三项子能力彼此松耦合，也可按求职/业务侧重点单独提前挑片施工）；已应用历史 migration 严格不可变  
> 生效日期：2026-11-30

---

## 1. 目标与问题背景

在完成 V1.0（受控 MCP）、V1.1（Native Tool Calling + 多轮对话）和 V1.2（写工具策略与人工审批）后，平台已经具备完整的企业级 Agent 主干能力。V1.3 聚焦**效果、体验与鲁棒性**三个高价值工程打磨点，全部基于现有 PostgreSQL + Qdrant + Spring Boot + Vue 3 架构演进，**不引入 Elasticsearch、RabbitMQ 或额外运维中间件**：

1. **RAG 召回精度短板**：支付诊断场景存在大量精确错误码（如 `E_PAY_TIMEOUT`）、渠道编码与规则编号，纯向量相似度对精确词项召回天然较弱；
2. **SSE 最终答案流式体验缺口**：当前可恢复 SSE 基础设施已完备，但 `LLM_FINAL_GENERATION` 仍为同步等待完整响应后一次性写入 `ANSWER_CHUNK`，首字延迟（TTFT）较高；
3. **严格 JSON 协议的偶发格式脆性**：在 V47 历史真实运行中，模型曾因给合法 JSON 包了 Markdown 围栏而整任务 `AGENT_INVALID_DECISION` 失败；在保持严格解析器不妥协的前提下，需要可审计、受预算约束的显式单次修复机制。

---

## 2. 已冻结的核心设计决策

| 决策项 | V1.3 冻结选择 | 理由与边界 |
| --- | --- | --- |
| **Hybrid Search 实现方式** | **PostgreSQL 原生词法检索（`tsvector` + `pg_trgm`）+ Qdrant 向量检索 + 确定性 RRF 融合** | 不引入 Elasticsearch；PostgreSQL 本就是 `knowledge_chunk` 权威正文库，零数据同步漂移，直接复用 snapshot `(document_id, vector_generation)` 过滤 |
| **Rerank 隔离边界** | `infra.rerank.RerankGateway` 窄接口（可选开启，`retrievalMode = HYBRID_RRF_RERANK`） | 仅对 RRF 融合后的有界 Top-M 候选（如 `M <= 20`）重排；受 V0.2-B `TaskExternalCallDeadline` 并发许可与超时约束；缺配置/关闭时保持纯向量或纯 RRF |
| **效果验证门禁** | 必须使用 **V0.3 Evaluation CLI** 跑同基线对比（`VECTOR_ONLY` vs `HYBRID_RRF` vs `HYBRID_RRF_RERANK`） | 用可核查的 `Hit@K`、`MRR@K` 与延迟/成本数据证明收益，不做无证据的玄学调参 |
| **Provider Token Streaming 作用范围** | **仅用于 `LLM_FINAL_GENERATION`**，`LLM_DECISION` 仍同步完整返回 | 决策阶段输出的是内部动作协议而非面向用户正文；最终生成采用时间/字节双阈值批聚合写入持久 `ANSWER_CHUNK`，**严禁逐 token 写库** |
| **流式草稿与最终权威一致** | 流式 `ANSWER_CHUNK` 仍只是 `draftAnswer`；流结束后须通过 citation 白名单校验并在同一终态事务提交 `final_answer` + `citations` + `TASK_COMPLETED` | 保持“数据库 `task.final_answer` 是唯一权威、SSE 断线可从游标恢复”的既有不变式；若 citation 校验失败或中途取消，任务进入 `FAILED`/`CANCELLED`，前端清除未认证草稿 |
| **Decision Repair 契约** | 显式开关 `decisionRepairEnabled`（默认 `false`），每轮决策最多 `1` 次，独立记录 `LLM_DECISION_REPAIR` step 与 `DECISION_REPAIR` LLM 日志 | 不放宽 `AgentDecisionParser`（不偷偷正则剥围栏掩盖问题），不隐藏额外 provider 调用；计入 `maxTotalTokens` 预算与 `deadline` |

---

## 3. 核心架构设计

### 3.1 Hybrid Search + Rerank 检索管线

```text
SnapshotRagService.retrieve(query, corpusSnapshot)
  ├── 路 1：向量检索（既有 Qdrant 过滤 userId + snapshot document/generation -> PostgreSQL 二次校验）
  ├── 路 2：词法检索（仅 retrievalMode != VECTOR_ONLY 时执行）
  │         └── 直接查询 PostgreSQL knowledge_chunk（严格过滤 userId、live/ACTIVE、snapshot (document_id, vector_generation)、vectorization_status='COMPLETED'，结合 ts_rank_cd + pg_trgm 精确/模糊匹配错误码与关键词）
  ├── 确定性 RRF 融合（k=60，基于 chunkId 去重合并，产出 Top-M 有界候选，默认 M=20）
  ├── 可选 Rerank（仅 retrievalMode == HYBRID_RRF_RERANK 时调用 RerankGateway，受 V0.2-B 许可与剩余 deadline 约束）
  └── 截取 Top-K -> 分配 [S1..Sk] citationId -> 构造 bounded untrusted context -> 写入 rag_retrieval_log 与 rag_retrieval_hit
```

**关键约束**：

- **两路检索共享同一不可变语料快照**：词法检索绝不允许越界命中快照外的新上传文档、已撤销文档或非 `READY` generation；
- **Trace 可解释性**：`rag_retrieval_log` 记录实际 `retrieval_mode`、`vector_candidate_count`、`lexical_candidate_count`、`rerank_applied`、`rerank_model` 与分阶段耗时；`rag_retrieval_hit` 的 `metadata_snapshot` 记录该命中的 `vectorRank`、`lexicalRank`、`rrfScore`、`rerankScore`（均为可空原始观测值，不伪造未执行阶段的分数）。

### 3.2 Provider Token Streaming 最终生成管线

```text
LlmGateway.streamChat(finalRequest, onDelta)   // 位于 V0.2-B TaskExternalCallDeadline 许可与 deadline 内
  -> StreamChunkAggregator（内存有界聚合器）：
     - 每次收到 delta：检查 task cancel / deadline；追加到完整缓冲 fullText 与待刷出分片 pendingChunk；
     - 触发落盘条件（满足任一）：
         a. 距上次落盘 >= 150ms 且 pendingChunk 非空；或
         b. pendingChunk UTF-8 字节 >= 256 bytes（且单次落盘强制 <= 16 KiB payload 上限）；
     - 通过既有 TaskEventAppender 在独立短事务内写入 ANSWER_CHUNK（严格递增 sequenceNo，禁止长事务持有数据库连接）。
  -> 流自然结束：
     1. 刷出最后残留的 pendingChunk（若有）；
     2. 对 fullText 执行既有 Citation 白名单校验；
     3. 校验通过 -> 同一终态事务提交 agent_task(COMPLETED, final_answer, citations) + TASK_COMPLETED + LLM_FINAL_GENERATION 日志；
     4. 校验失败或流中断 -> 终态事务提交 FAILED / CANCELLED / TIMED_OUT，不发布 final_answer。
```

**关键约束**：

- **断线恢复无缝衔接**：由于聚合后的 `ANSWER_CHUNK` 已按顺序落盘到 `agent_task_event`，客户端断网重连只需继续带 `lastProcessedSequence` 订阅既有 SSE 端点，自动补齐漏掉的增量分片，终态再以 `GET /tasks/{taskId}` 权威收敛；
- **Usage 处理**：流式请求显式携带 `stream_options: { include_usage: true }`；若 provider 末帧未返回 usage，严格沿用既有保守估算器记为 `ESTIMATED`，绝不记 0。

### 3.3 显式 Decision Repair（`LLM_DECISION_REPAIR`）

```text
AgentEngine (DECIDING)
  -> 首次决策调用（LLM_DECISION）返回原始文本 -> AgentDecisionParser 严格解析失败
  -> 判断是否允许修复（须同时满足）：
       1. snapshot.executionSettings.decisionProtocolMode == STRICT_JSON；
       2. snapshot.executionSettings.decisionRepairEnabled == true；
       3. 本轮决策尚未触发过 repair（每轮最多 1 次）；
       4. 剩余 token 预算（扣除 reservedFinalOutputTokens 后）与 deadline 充足；
       5. 任务未被取消。
  -> 创建独立 Step（step_type = LLM_DECISION_REPAIR）
  -> 发送受限修复 Prompt（仅包含原始格式错误的模型输出与严格 JSON 协议要求，要求修正为合法 CALL_TOOL / FINISH 单对象，禁止改变工具白名单）
  -> 记录 llm_call_log（call_type = DECISION_REPAIR）并累加 token usage
  -> 再次交由同一严格 AgentDecisionParser 解析：
       - 成功 -> 正常进入 CALL_TOOL / FINISH 后续流程；
       - 仍失败 -> 任务以 AGENT_INVALID_DECISION 终止，不再二次修复。
```

---

## 4. 数据模型演进规划（增量 Migration 草案）

> 在 V1.2 migration 之后以更高版本号增量演进，绝不回改 `V1–V23` 及前置版本 migration。

### 4.1 RAG Hybrid Search 扩展

- 启用 PostgreSQL `pg_trgm` 扩展（若目标库未启用则在 migration 中 `CREATE EXTENSION IF NOT EXISTS pg_trgm`）；
- 为 `knowledge_chunk` 新增词法检索索引（如 `GIN (to_tsvector('simple', content))` 与 `GIN (content gin_trgm_ops)`，兼顾中英文错误码/标识符精确与子串匹配）；
- `agent_app` 新增可空列 `retrieval_mode VARCHAR(32)`（CHECK `IN ('VECTOR_ONLY', 'HYBRID_RRF', 'HYBRID_RRF_RERANK')`，`NULL` 继承默认 `VECTOR_ONLY`）；
- `rag_retrieval_log` 新增可空诊断列：`retrieval_mode VARCHAR(32)`、`lexical_candidate_count INT`、`rerank_applied BOOLEAN`、`rerank_model VARCHAR(128)`。

### 4.2 Decision Repair 扩展（对齐 `V19` 强约束）

- 现有 `V19` 在 `agent_step` 和 `llm_call_log` 上通过生成列 `expected_step_type` 与复合外键 `fk_llm_call_log_step_task_type` 强绑定步骤与调用类型。增量 migration 须严格同步：
  - 更新 `agent_step.ck_agent_step_type`：允许 `'LLM_DECISION_REPAIR'`；
  - 更新 `llm_call_log.ck_llm_call_log_call_type`：允许 `'DECISION_REPAIR'`；
  - 重建 `llm_call_log.expected_step_type` 生成列映射：`WHEN 'DECISION_REPAIR' THEN 'LLM_DECISION_REPAIR'` 并保留 `fk_llm_call_log_step_task_type` 复合外键不松动；
- `agent_app` 新增可空列 `decision_repair_enabled BOOLEAN`（`NULL` 继承默认 `false`）及 `final_streaming_enabled BOOLEAN`（`NULL` 继承部署默认）。

### 4.3 快照与 V0.3 配置版本兼容

- `AgentTaskExecutionSnapshot.RetrievalSnapshot` 新增 `retrievalMode`（历史快照缺省视为 `VECTOR_ONLY`）；
- `ResolvedAgentExecutionSettings` 新增 `decisionRepairEnabled` 与 `finalStreamingEnabled`；
- 均纳入 `AgentConfigVersion` 规范化配置与哈希计算，保证新旧配置可经 V0.3 Evaluation CLI 严格对比。

---

## 5. 后端 API 规划草案

V1.3 不新增复杂独立业务资源，主要扩展既有配置与 Trace 只读投影：

- **Agent 配置接口（`POST/PUT/GET /api/v1/agents...`）**：
  - `executionSettings` 扩展可选字段：`retrievalMode`（`VECTOR_ONLY` / `HYBRID_RRF` / `HYBRID_RRF_RERANK`）、`decisionRepairEnabled`（boolean）、`finalStreamingEnabled`（boolean）；
  - 部署能力只读接口补充 `supportedRetrievalModes`（取决于 Rerank 配置是否就绪）、`streamingSupported`。
- **Task / SSE / Trace / Episode 接口**：
  - `GET /api/v1/tasks/{taskId}/events` 保持协议完全不变，流式模式下会按时间/字节阈值陆续推送多个 `ANSWER_CHUNK` 事件；
  - `GET /api/v1/tasks/{taskId}/trace` 与 `GET /api/v1/tasks/{taskId}/episode` 向后兼容展示 `LLM_DECISION_REPAIR` 步骤、Hybrid/Rerank 检索元信息以及流式 `firstTokenLatencyMs`（TTFT）。

**新增稳定错误码草案**：`RETRIEVAL_MODE_UNSUPPORTED`、`RERANK_PROVIDER_FAILED`、`LLM_STREAM_INTERRUPTED`。

---

## 6. 前端最小改造规划

- **Agent 配置页（`/agents/:agentId`）**：在“高级执行设置”中增加：
  - 检索模式选择（`仅向量` / `Hybrid RRF` / `Hybrid + Rerank`，无 Rerank 配置时置灰提示）；
  - 开关：`启用流式最终生成`、`启用决策格式显式修复（最多 1 次）`。
- **任务运行页（`/tasks/:taskId`）**：
  - 既有 SSE reducer 已支持多 `ANSWER_CHUNK` 拼接到 `draftAnswer`，本版展示真实流式增量输出（带“生成中”轻提示，仍不做假逐字动画）；
  - 收到 `TASK_COMPLETED` 后仍以 `GET /tasks/{taskId}` 的 `finalAnswer` + `citations` 权威覆盖；若流中途失败或取消，清除未认证草稿并展示稳定错误码。
- **Trace 页（`/tasks/:taskId/trace`）**：
  - RAG Tab 展示 `retrievalMode`、向量/词法候选数、是否应用 Rerank 及单条 hit 的分路排名/分数；
  - Steps & LLM Tab 清晰区分 `LLM_DECISION`、`LLM_DECISION_REPAIR` 与 `LLM_FINAL_GENERATION`（含流式 TTFT 指标）。

---

## 7. 分片施工路线（3 片，彼此可按需独立调整先后）

### `V1.3-A`：Hybrid Search（PostgreSQL + Qdrant + RRF）与可选 Rerank

- 实现 `pg_trgm`/全文索引迁移、双路快照检索与 RRF 融合、`RerankGateway` 窄接口与 Trace 投影；
- 使用 V0.3 Evaluation CLI 在固定评测语料（尤其含错误码/规则编号样本）上对比 `VECTOR_ONLY` vs `HYBRID_RRF`（vs `HYBRID_RRF_RERANK`），留存 `Hit@K / MRR@K` 实测证据。

### `V1.3-B`：Provider Token Streaming 最终生成

- 扩展 `LlmGateway.streamChat` 与 `StreamChunkAggregator`（时间/字节双阈值聚合、16 KiB 上限、短事务落盘），接入 V0.2-B 并发许可与取消/超时中断；
- 真实浏览器验证流式增量渲染、流中途断网重连游标补发（不丢不重）、刷新恢复、citation 校验失败丢弃草稿及终态权威覆盖。

### `V1.3-C`：显式 Decision Repair（`LLM_DECISION_REPAIR`）

- 同步迁移 `agent_step` 与 `llm_call_log` 类型约束及生成列，实现最多 1 次的预算受控修复逻辑与 Trace/Episode 投影；
- 受控验证脏 JSON 修复成功、二次仍非法终止、预算不足不触发修复、token 精确记账及默认关闭向后兼容。

---

## 8. V1.3 明确不做（Stop-the-line 边界）

- 引入 Elasticsearch / OpenSearch / Milvus 等新检索存储；
- 语义分块（`semantic-v1`）或破坏性全量向量重算（除非后续专门评测证明必要）；
- `LLM_DECISION` 阶段的流式思考/思维链展示；
- 逐 token 写入 PostgreSQL `agent_task_event`；
- 隐藏式多轮自动修复或放宽 `AgentDecisionParser` 语法约束。

---

## 9. V1.3 Release Gate（完成标准）

1. Hybrid Search 两路检索严格服从 snapshot `(documentId, vectorGeneration)` 与 owner 边界，且通过 V0.3 Evaluation CLI 产出可核查的对比指标报告；
2. Provider Token Streaming 在真实浏览器下验证首字增量呈现、断线重连零丢失零重复、逐事件 `<= 16 KiB` 批聚合、取消/citation 失败不残留权威答案；
3. `LLM_DECISION_REPAIR` 的数据库复合外键/生成列约束、单次上限、预算扣除与 Trace/Episode 完整可回查验证通过；
4. V0.1–V1.2 既有受控回归、前端测试与构建无退化。
