# 旧版 V1.0 / V1.5 / V2.0 演进规划备份（2026-11-30 归档）

> 文档状态：**ARCHIVED / INFORMATIVE**  
> 归档日期：2026-11-30  
> 来源基线：`v0.3-baseline`（`ee4d789`）时的 `spec-docs/agentflow-hub-project-spec.md` 与 `spec-docs/agentflow-hub-implementation-roadmap.md`  
> 归档原因：项目定位明确聚焦 **Agent 核心能力**，暂停通用后端基建扩张，将**受控 MCP 工具接入（Streamable HTTP）**前置为新的 **V1.0**（详见 [agentflow-hub-v1-mcp-plan.md](../agentflow-hub-v1-mcp-plan.md)）。

本文件完整保留 2026-09-12 至 2026-09-21 期间制定的旧版 V1.0 / V1.5 / V2.0 及 V0.2 剩余维护规划，便于后续按需恢复或挑选其中与 Agent 强相关的能力，不作为当前 V1.0 的施工依据。

---

## 1. 旧版 V1.0：选定的工程化升级（已暂缓）

原定位：以 `v0.3-baseline` 为起点，在 V0.2 / V0.3 基础上按实际需要选择，不要求全部同时实现：

- PDF 文档解析；
- MinIO 等对象存储；
- 可靠队列 / RabbitMQ（前提：单实例 DB task + thread pool 已无法满足可靠投递、吞吐或多 worker 需求）；
- `conversation` 和多轮展示；
- 工具管理和工具启停；
- richer Trace UI；
- Evaluation UI；
- 用户级限流；
- 多实例部署；
- provider token streaming。

原 V1.0 明确不要求：

- 多 Agent；
- 任意 HTTP/MCP 工具；
- 插件市场；
- 完整审批流；
- 复杂 RBAC；
- Kubernetes；
- 完整 Observability 平台。

---

## 2. 旧版 V1.5：基于评测基线的进阶优化（已暂缓）

原定位：只有在有基线评测后再考虑：

- `semantic-v1` 语义分块（需评测证明优于 `structured-token-v1` baseline）；
- Hybrid Search；
- rerank；
- 基于 V0.3 评测基线的自动 prompt / model / RAG 配置对比；
- Episode 持久化缓存；
- Tool Policy 规则；
- HTTP tool allowlist；
- 多实例 SSE fan-out；
- Redis 限流。

---

## 3. 旧版 V2.0：可选远期探索（其中受控 MCP 已前置至新 V1.0）

原定位：可选探索，不得成为早期版本隐藏前置条件：

- 受控 MCP Adapter（**注：受控只读 Streamable HTTP MCP Adapter 已于 2026-11-30 前置为新 V1.0 主线；写操作工具与 MCP 审批流仍留后续版本**）；
- 高风险工具审批（Approval / `WAITING_APPROVAL`）；
- 多 Agent；
- 可视化流程；
- 企业组织空间；
- OpenTelemetry / Prometheus / Grafana；
- 长期记忆。

---

## 4. 旧版 V0.2 剩余维护项与 V0.3 延期项（继续保留为非阻塞待办）

### 4.1 V0.2 未分片覆盖项

V0.2 已完成并受控验收 V0.2-A（受控单宿主机启动锁与遗留任务原子收尾）与 V0.2-B（外部调用并发限制、迟到结果隔离、终态持久化有限重试），以下原 V0.2 维护项未施工，继续暂缓：

- Trace retention（生命周期清理）；
- 文档 / 向量 reconciliation；
- Docker Compose 一键启动（当前 `compose.yml` 仅包含 Qdrant）；
- 压测与线程池参数验证。

### 4.2 V0.3 延期项

- V0.3-B 的 B15 人工答案质量验收（11 例人工质量判定、P02 澄清判定、严格两报告 `compare`），维持 `v0.3-baseline` 冻结时的 `INCOMPLETE_HUMAN_REVIEW` 状态，不作为新 V1.0 开工前置条件。
