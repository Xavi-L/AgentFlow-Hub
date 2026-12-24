# V1.3-A 施工契约：零新中间件 Hybrid Search（PostgreSQL + Qdrant + RRF）与可选 Rerank

> 文档日期：2026-12-24。
> 审查基线：V1.2 commit `657b492`；本切片在既有 PostgreSQL 18 + Qdrant + Spring Boot + Vue 3 架构上零新增检索中间件实现双路快照检索、确定性 RRF 融合（`k=60`）、窄接口 `RerankGateway`、Trace/前端投影与 V0.3 Evaluation CLI 三臂对比。
> 状态：**V1.3-A 实现与验收已完成（单元测试 + 真实 PG18 集成 43/43 + 前端单测 155/155 与构建 + V0.3 Evaluation CLI 3 臂 `COMPARABLE` 对比全通过）**。
> 契约来源：[V1.3 规划：Hybrid Search / Rerank、流式最终生成与决策自愈](../spec-docs/agentflow-hub-v1.3-rag-streaming-and-repair-plan.md)。

## 1. 目标与切片边界

- 1.1 纳入 V1.3-A：
  - **增量 Flyway 迁移 `V29`**（[V29__add_rag_hybrid_search_and_rerank.sql](../backend/src/main/resources/db/migration/V29__add_rag_hybrid_search_and_rerank.sql)，`V1–V28` 零改动）：
    - 启用 PostgreSQL 原生 `pg_trgm` 扩展，并为 `knowledge_chunk.content` 建立 `GIN (to_tsvector('simple', content))` 与 `GIN (content gin_trgm_ops)` 词法/子串索引；
    - 为 `agent_app` 新增可空列 `retrieval_mode VARCHAR(32)`（CHECK `IN ('VECTOR_ONLY', 'HYBRID_RRF', 'HYBRID_RRF_RERANK')`，`NULL` 继承部署默认 `VECTOR_ONLY`）；
    - 为 `rag_retrieval_log` 新增可空诊断列：`retrieval_mode`、`vector_candidate_count`、`lexical_candidate_count`、`rerank_applied`、`rerank_model`、`vector_latency_ms`、`lexical_latency_ms`、`rerank_latency_ms` 及非负/白名单约束。
  - **PostgreSQL 快照词法检索与 RRF 融合**：
    - 新增 [RetrievalMode.java](../backend/src/main/java/com/agentflow/agent/rag/RetrievalMode.java) 与 [LexicalQueryBuilder.java](../backend/src/main/java/com/agentflow/agent/rag/LexicalQueryBuilder.java)：确定性提取错误码/渠道码/规则编号（如 `E_PAY_TIMEOUT`、`RULE_RETRY_07`、`CH_UNIONPAY_03`），构造无注入风险的 OR `tsquery`、`pg_trgm` 文本与转义 `ILIKE` 模式；
    - 扩展 [KnowledgeChunkMapper.java](../backend/src/main/java/com/agentflow/knowledge/repository/KnowledgeChunkMapper.java)（`searchSnapshotLexicalChunks`）：严格复用与向量回查完全一致的 `user_id`、live/ACTIVE KB 与文档、`COMPLETED` 向量化、`chunk_strategy_version` 及冻结 `(document_id, vector_generation)` 护栏；
    - 扩展 [SnapshotRagService.java](../backend/src/main/java/com/agentflow/agent/rag/SnapshotRagService.java)：`VECTOR_ONLY` 保持原有排序；`HYBRID_RRF` / `HYBRID_RRF_RERANK` 执行双路检索 + 确定性 RRF（`k=60`，按 `chunkId` 去重、按 `rrfScore DESC / vectorRank / lexicalRank / knowledgeBaseId / chunkId` 稳定决胜），截断至有界 Top-M 候选池（默认 `M=20`）；`rag_retrieval_hit.metadata_snapshot` 仅写入实际执行阶段的原始观测字段（`vectorRank`、`lexicalRank`、`rrfScore`、`rerankScore`），绝不伪造未执行阶段分数。
  - **可选 Rerank 窄接口隔离**：
    - 新增 `com.agentflow.infra.rerank` 包（[RerankGateway.java](../backend/src/main/java/com/agentflow/infra/rerank/RerankGateway.java)、[HttpRerankGateway.java](../backend/src/main/java/com/agentflow/infra/rerank/HttpRerankGateway.java)、[RerankProperties.java](../backend/src/main/java/com/agentflow/infra/rerank/RerankProperties.java)、[RerankConfiguration.java](../backend/src/main/java/com/agentflow/infra/rerank/RerankConfiguration.java)）：默认关闭；开启后仅对有界 Top-M（`<= 20`）候选在 V0.2-B `TaskExternalCallDeadline` 许可与剩余 deadline 内调用 HTTP Rerank（兼容标准 `results` 与 DashScope `output.results` 响应），异常统一 fail-closed 为 `RERANK_PROVIDER_FAILED` 且不泄露 endpoint 或 API key。
  - **配置策略、快照、配置版本与 Trace/前端投影**：
    - `ErrorCode` 新增 `RETRIEVAL_MODE_UNSUPPORTED`（400）与 `RERANK_PROVIDER_FAILED`（502）；
    - `AgentExecutionOptionsResponse` 扩展 `defaults.retrievalMode` 与 `capabilities.supportedRetrievalModes`（未配置 Rerank 时仅开放 `VECTOR_ONLY` / `HYBRID_RRF`，显式请求 `HYBRID_RRF_RERANK` 拒绝并返回 `RETRIEVAL_MODE_UNSUPPORTED`）；
    - `AgentConfiguration.Overrides`、`AgentTaskExecutionSnapshot.RetrievalSnapshot`、`ResolvedAgentExecutionSettings` 与 `PublicTaskTraceProjector` 同步支持 `retrievalMode` 且保持历史 null 覆盖哈希完全向后兼容；
    - 前端 [AgentConfigurationForm.vue](../frontend/src/components/AgentConfigurationForm.vue) 新增 RAG 检索模式选择（无 Rerank 时置灰 `Hybrid + Rerank`），[TracePage.vue](../frontend/src/pages/TracePage.vue) RAG Tab 展示检索模式、双路候选数、Rerank 状态/模型/耗时与单条 hit 的分路排名/分数。
- 1.2 明确不纳入 V1.3-A：
  - 引入 Elasticsearch / OpenSearch / Milvus 等新中间件；
  - 语义分块（`semantic-v1`）或破坏性全量向量重算；
  - 未经评测的盲目调参或把受控对比外推为线上生产模型收益结论。

## 2. 验收结果与证据分层

- 2.1 后端单元测试 + 真实临时 PostgreSQL 18 集成测试：
  - `bash scripts/v13a-hybrid-rag-acceptance.sh`（证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v13a-hybrid.RtBzFG`）：**43/43 通过**（`LexicalQueryBuilderTest` 2、`HttpRerankGatewayTest` 2、`SnapshotRagServiceTest` 13、`AgentExecutionSettingsPolicyTest` 7、`AgentConfigurationTest` 9、`AgentAppMapperTest` 8、`V13AHybridRagPostgresIntegrationTest` 2）：
    - 实测真实 PG18 应用 `V1–V29`，验证 `pg_extension(pg_trgm)` 与两个 GIN 索引创建成功；
    - 实测纯向量漏召回 `E_CHANNEL_429` / `RULE_RETRY_07` 时，`HYBRID_RRF` 通过 PostgreSQL 词法路准确召回，且对快照后新增文档、软删除文档、跨 owner 文档和重建后的 `generation=2` 文档实现 **0 越界泄露**；
    - 实测 `HYBRID_RRF_RERANK` 通过真实 `HttpRerankGateway` 完成 loopback HTTP 重排并将目标错误码片段提升至第 1 名，Episode 完整度为 `COMPLETE`。
- 2.2 官方 V0.3 Evaluation CLI 三臂基线对比（受控语料 + 真实 PG18 + 真实 HTTP Rerank）：
  - `bash scripts/v13a-eval-hybrid-acceptance.sh`（证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v13a-eval.SY6Nmh`，摘要留存于 [V1.3-A-eval-20261224.json](evidence/V1.3-A-eval-20261224.json)）：
    - 固定 10 文档支付语料（5 篇通用总览 + 5 篇精确错误码/规则编号文档）与 6 条精确编号查询（`topK=5`），三臂全部 `6/6` 终态完成且 `scripts/evaluation.py compare` 三组两两对比全部 **`COMPARABLE`（`missingConditions = []`）**：
      - `VECTOR_ONLY`：`Hit@5 = 0.00`，`MRR@5 = 0.000000`，平均 RAG 耗时 `9.17 ms`，总 Token `2196`；
      - `HYBRID_RRF`：`Hit@5 = 1.00`（`+1.00`），`MRR@5 = 0.833333`（`+0.833333`），平均 RAG 耗时 `9.67 ms`，总 Token `2196`；
      - `HYBRID_RRF_RERANK`：`Hit@5 = 1.00`，`MRR@5 = 0.916667`（相对 RRF `+0.083333`，相对纯向量 `+0.916667`），平均 RAG 耗时 `11.17 ms`，观测模型 `local-exact-reranker-v1`，总 Token `2196`。
- 2.3 前端单元测试与生产构建：
  - `npm --prefix frontend test && npm --prefix frontend run build`：**14 文件 155/155 通过**，`vue-tsc --noEmit && vite build` 零错误通过。
- 2.4 边界说明：
  - V1.3-A 的三臂评测属于 `CONTROLLED_CONTRACT` 受控语料与本地 HTTP Rerank 服务对比，证明了双路快照检索、RRF 融合、Rerank 隔离边界与配置版本对比机制工作正确，不替代线上真实业务语料的大规模人工质量评测。

## 3. 面试问题与回答

- **问题 1：为什么选择 PostgreSQL 原生 `tsvector` + `pg_trgm` 做词法检索，而不是引入 Elasticsearch？**
  - **回答**：在 AgentFlow Hub 中，PostgreSQL 的 `knowledge_chunk` 本来就是分块正文的唯一权威真相源，且保存了 `user_id`、`knowledge_document.deleted_at`、`vector_generation` 和 `vectorization_status` 等强一致状态。直接基于 PostgreSQL GIN 索引（`to_tsvector('simple', content)` + `gin_trgm_ops`）做词法检索，既避免引入 Elasticsearch 带来的双写同步漂移、额外运维开销和内存占用，又能在一个 SQL 内原子复用冻结快照 `(document_id, vector_generation)` 与 owner 权限护栏，确保词法路与向量路看到完全一致的语料边界。
- **问题 2：为什么词法查询不能直接用 `plainto_tsquery`，`LexicalQueryBuilder` 做了哪些针对性设计？**
  - **回答**：`plainto_tsquery` 默认使用 AND（`&`）连接所有分词，对于“帮我分析 E_PAY_TIMEOUT 支付失败原因”这类中英混杂问句，只要文档正文里少了“帮我分析”这几个词就会整个匹配失败。`LexicalQueryBuilder` 将查询拆分为三层：先用正则提取精确技术标识（含下划线/连字符/数字/大写编码，如 `E_PAY_TIMEOUT`、`RULE_RETRY_07`、`3000ms`）生成转义 `ILIKE` 精确加权条件；再提取清洗后的安全字母/数字/下划线词素用 OR（`|`）拼成 `to_tsquery('simple', ...)` 防止特殊符号语法报错和注入；最后结合 `pg_trgm` 的 `similarity` 与 `word_similarity` 兼顾中英文子串模糊匹配，并用确定性排序加 `chunkId` 决胜。
- **问题 3：Hybrid Search 的 RRF 分数和外部 Rerank 分数如何满足数据库 `rag_retrieval_hit.score` 约束且不丢失原始诊断信息？**
  - **回答**：历史迁移 `V19` 在 `rag_retrieval_hit.score` 上有严格约束 `NUMERIC(10,8) CHECK (score BETWEEN -1 AND 1)`。RRF（`k=60`）双路最高分约 `2/61 ≈ 0.0328`，天然落在 `[-1, 1]` 内；而不同外部 Rerank 提供方可能返回概率（`[0, 1]`）或原始 logit（可能超出 `[-1, 1]`）。因此 `SnapshotRagService` 将落库排序列 `score` 规范到 `[-1, 1]`（保留 8 位小数）以满足表约束，同时在 `metadata_snapshot` 中分别记录原始可空观测值 `vectorRank`、`lexicalRank`、`rrfScore` 和 `rerankScore`，且未执行的阶段绝不写入伪造分数（例如 `HYBRID_RRF` 不写 `rerankScore`，仅词法命中的分块 `vectorRank` 为 `null`）。
- **问题 4：Rerank 提供方未配置或调用超时/故障时系统如何表现？为什么没有自动静默降级？**
  - **回答**：在配置层，`AgentExecutionOptionsResponse.capabilities.supportedRetrievalModes` 会根据 `RerankGateway.isConfigured()` 动态决定是否开放 `HYBRID_RRF_RERANK`；如果部署未配置 Rerank，用户显式创建或更新 Agent 为 `HYBRID_RRF_RERANK` 会被立即拒绝返回 `400 RETRIEVAL_MODE_UNSUPPORTED`。在运行期，`HttpRerankGateway` 仅对有界 Top-M（默认 `<= 20`）融合候选执行受 V0.2-B `TaskExternalCallDeadline` 许可与剩余任务 deadline 约束的 HTTP 请求；一旦外部 Rerank 超时、返回越界索引或 HTTP 异常，统一 fail-closed 为稳定错误码 `RERANK_PROVIDER_FAILED` 记入 Trace，而不是静默退回其他模式掩盖配置或依赖故障，从而确保 V0.3 评测和生产排障的归因清晰。
