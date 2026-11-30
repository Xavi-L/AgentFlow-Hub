# AgentFlow Hub 设计文档索引与规范优先级

> 文档状态：**NORMATIVE**  
> 最近审查基线：`main@f276549`（V36 AgentEngine core loop）  
> 版本规划与目录对齐：2026-09-12，基于 `main@58b6145`；不重写历史实现或验收记录。\
> V0.2/V0.3 施工契约补充：2026-09-12，核对基线 `main@dce66e3365f45f2492d1b10d7c03118ac1564514`；仅定义待实现约束。\
> 适用范围：`spec-docs/`、后续设计变更、V0.1–V0.3 施工与 V1.x 演进

本目录保存 AgentFlow Hub 的产品边界、领域模型和工程设计。它不是若干互相独立的专题笔记集合，而是一套有明确权威来源和覆盖关系的系统规范。

任何实现、migration、API、前端状态或 slice 说明与本目录冲突时，必须先判断冲突属于合理版本差异、实现切片尚未完成，还是规范漂移；不得同时保留两种互斥解释。

---

## 1. 文档分类

### 1.1 规范性文档（Normative）

规范性文档定义系统必须遵守的契约：

| 文档 | 权威范围 |
| --- | --- |
| `agentflow-hub-project-spec.md` | 项目定位、V0.1 完成标准及 V0.2/V0.3/V1.x 版本边界 |
| `agentflow-hub-agent-engine-design.md` | 任务生命周期、执行阶段、AgentEngine、预算、取消、失败和事件语义 |
| `agentflow-hub-rag-design.md` | 文档入库、分块、embedding profile、向量身份、检索、citation 和重建语义 |
| `agentflow-hub-tool-system-design.md` | ToolRuntime、工具定义、绑定、参数校验、超时、重试和工具结果语义 |
| `agentflow-hub-data-model.md` | 目标 PostgreSQL/Qdrant 数据形状、外键、约束、索引和快照字段 |
| `agentflow-hub-backend-api-design.md` | HTTP、SSE、DTO、错误码和内部接口投影 |
| `agentflow-hub-frontend-design.md` | 前端页面边界、后端状态映射、SSE 恢复和展示规则 |
| `agentflow-hub-implementation-roadmap.md` | V0.1 施工与验收记录、V0.2/V0.3/V1.x 演进顺序和验收门槛 |
| `agentflow-hub-v1-mcp-plan.md` | 新 V1.0（受控 MCP 工具接入）总体规划、安全边界、数据/API/前端投影、演示 MCP Server 与分片顺序（当前规划态，尚未施工） |
| `agentflow-hub-v1.1-decision-and-conversation-plan.md` | 新 V1.1（Agent 第一梯队·上：Native Tool Calling 与轻量多轮 `conversation`）规划文档（规划态，尚未施工） |
| `agentflow-hub-v1.2-tool-policy-and-hitl-plan.md` | 新 V1.2（Agent 第一梯队·下：写工具副作用治理、最小 `ToolPolicy` 与 `WAITING_APPROVAL` 人工审批）规划文档（规划态，尚未施工） |
| `agentflow-hub-v1.3-rag-streaming-and-repair-plan.md` | 新 V1.3（Agent 第二梯队：Hybrid Search / Rerank、Provider Token Streaming 与 `LLM_DECISION_REPAIR`）规划文档（规划态，尚未施工） |

### 1.2 规划性文档（Future-Normative）与归档

`agentflow-hub-agent-harness-design.md` 描述 V0.3 的动态 Episode 与轻量 Evaluation，以及后续的 Tool Policy、自动配置对比和受控 MCP 治理边界。2026-11-30 起，受控只读 Streamable HTTP MCP Adapter 已前置为新 V1.0 规划（以 `agentflow-hub-v1-mcp-plan.md` 与 Project Spec 为准）；其余版本归属以 Project Spec 为准。规划条目不表示已经实现，未来章节不得反向扩大已完成版本范围。

`archive/legacy-v1-v2-roadmap-backup-2026-11-30.md` 保存 2026-11-30 调整前的旧版 V1.0–V2.0 及 V0.2 剩余规划备份，仅供查阅与后续按需挑选，不作为当前 V1.0 施工依据。

### 1.3 信息性文档（Informative）与切片施工契约

`agent-backend-ai-learning-guide.md` 是学习索引，不是产品需求、架构决策或里程碑验收依据。它不能为项目新增模块、表、依赖或完成标准。

`V0.1-slice-docs/` 保存 V0.1 阶段及后续维护切片的实现契约与验收证据。目录归属不等于 tag 内容，是否随版本发布仍以提交、tag 和 release-docs 为准。

后续切片目录统一命名为 `V0.2-slice-docs/`、`V0.3-slice-docs/`，现已分别建立第一份施工契约。规划契约、实际实现和已执行验收必须分别标明；目录或文档存在本身不构成完成证据。这些文档不单独重定义长期产品架构。若 slice 中出现比旧规范更精确且已经由代码和 migration 固化的契约，应通过新的设计变更将该契约回写到本目录，而不是让两套定义长期并存。

| 施工契约 | 切片与验收范围 |
| --- | --- |
| [V0.2：受控重启收尾与中断加固](../V0.2-slice-docs/01_TASK_RECOVERY_AND_INTERRUPTION_PACKAGE_INTERFACE.md) | A：进程互斥、启动准入、遗留 QUEUED/RUNNING 原子收尾与事实完整性（A01–A17）；B：不合作调用、迟到结果、资源边界与有限终态持久化重试（B01–B10） |
| [V0.3：配置版本、评测关联与回归基线](../V0.3-slice-docs/01_CONFIG_VERSION_AND_EVALUATION_PACKAGE_INTERFACE.md) | A：不可变配置、实际快照关联、幂等兼容、CLI 逐例记账（A01–A13）；B：固定材料与标注、分层指标、比较条件、动态 Episode 与真实基线（B01–B15） |

2026-09-12：V0.2-A 已交付于 `9012e26`，历史实现及 A01–A17 受控 17/17 证据见切片第 9 节。V0.2-B 从该提交核对并先同步规范投影，已实现实际工作许可/迟到写入保护和有限终态保存，B01–B10 受控验收通过，具体命令、回归和失败记录见第 10 节。V47 真实成功回归仍因凭据/环境缺失 BLOCKED，不宣称全部发布证据齐备；V0.3-A 本轮从 V0.2-B 交付 `b875bde` 核对 HEAD 后实现，已先同步规范投影；A01–A13 受控验收通过，CLI 19/19、真实 PG 九类 91/91、前端及 V0.2/V48 回归通过，完整结果见 V0.3 切片第 10 节。V47 真实成功回归仍 BLOCKED；V0.3-B 未施工。

两份文件是 Project Spec 已定义版本范围内的施工输入，明确列出已核对的当前行为、待实现扩展、接口/数据约束、验收矩阵和不做事项。实施者先按第 5 节将本次需要的扩展同步到对应 canonical/Data/API/Frontend 投影，再编写 migration 和代码；不能因为旧版本没有这些字段而省略新约束，也不能把切片的未来状态写成现行已交付能力。

施工按 `V0.2-A → V0.2-B → V0.3-A → V0.3-B` 分片推进；文档同时存在不授权一口气扩大施工范围。V0.3-A 的基础依赖是 V0.2-A，涉及迟到结果和运行期持久化故障的场景还须核对 V0.2-B。V0.2 的 retention、reconciliation、完整 Compose/容量验证仍另立契约，不因本文 A/B 完成而宣称全版本发布。

实现时尤其注意：恢复模式只控制是否执行启动收尾，**不是绕过进程互斥的开关**；无论是否自动恢复，参与同一受控执行域的新版执行进程都必须遵守同一个进程锁协议。评测的 `resume` 只恢复协调记录、核对原请求和观察原 task，不授权重新执行已失败的 task。缺少历史配置、调用事实或评测材料时保留未知，不补造证据。

---

## 2. 冲突时的优先级

发生冲突时，按以下顺序判断：

```text
已接受且仍生效的 canonical contract / ADR
> 本目录对应专题的规范性文档
> 数据模型与 API/Frontend 投影
> Implementation Roadmap
> 对应版本切片目录中的实现说明
> 学习材料和历史说明
```

补充规则：

1. **数据库事实优先保证可迁移性。** 已应用的 Flyway migration 不回改；规范调整通过更高版本 migration 实现。
2. **代码不是自动的长期规范。** 临时实现 shortcut 不会因为已提交就自动升级为永久设计。
3. **已经固化且正确的精确契约必须回写。** 例如当前稳定 UUID 向量身份、owner-scoped 复合外键、V36 配置快照边界。
4. **版本差异必须显式标注。** 不得用“以后再说”解释同一版本内的互斥状态、字段或职责。
5. **下游文档不得重新定义上游概念。** Frontend 只能映射 TaskStatus，Backend API 只能暴露 TaskStatus，不能各自创建另一套任务状态机。

---

## 3. Canonical Contract Register

以下概念只能在指定文档中定义一次，其他文档必须引用：

| 概念 | 唯一定义位置 |
| --- | --- |
| V0.1/V0.2/V0.3/V1.x 范围 | Project Spec |
| `TaskStatus`、`TaskPhase`、`terminationReason` | Agent Engine Design |
| `AgentDecision` 协议 | Agent Engine Design |
| 预算计数规则 | Agent Engine Design |
| ToolRuntime 硬校验所有权 | Tool System Design |
| 文档解析/向量化/检索就绪状态 | RAG Design |
| embedding profile 和 Qdrant collection | RAG Design |
| vector ID 精确字节契约 | RAG Design |
| 表字段、外键和索引 | Data Model |
| HTTP/SSE wire contract | Backend API Design |
| UI 状态映射 | Frontend Design |
| 施工顺序 | Implementation Roadmap |

如果需要变更上述概念，应先改其唯一定义位置，再依次更新投影文档。

---

## 4. 当前 V0.1 已冻结的架构决策

截至本次对齐，V0.1 固定采用：

- 模块化单体，不拆微服务；
- 当前 V36 同步、进程内 AgentEngine 作为执行内核；
- `AgentTaskApplicationService -> TaskDispatcher -> TaskRunner -> AgentEngine` 的生命周期所有权；
- 一个固定 Chat Model Profile；
- 一个固定 Embedding Profile 和一个与其绑定的 Qdrant collection；
- `structured-token-v1` 确定性分块；
- 前置 RAG；
- 严格 JSON `CALL_TOOL / FINISH` 决策协议；
- `order_query` 和 `payment_log_query` 两个只读工具；
- 最小 Agent-知识库、Agent-工具绑定；
- PostgreSQL task/step/LLM/RAG/tool/event 基础 Trace；
- 数据库事件日志驱动的可恢复 SSE；
- 本地文件存储、有界线程池和单实例部署。

V0.1 明确不包含：RabbitMQ、Redis 任务状态、MinIO、PDF、语义分块、rerank、Hybrid Search、PolicyGuard、人工确认、HTTP/MCP 工具、Episode 持久化、Evaluation UI、conversation、多 Agent 和复杂 RBAC。

---

## 5. 设计变更流程

涉及跨文档概念的修改应按以下顺序完成：

1. 写清问题、约束和决策；
2. 修改 canonical contract；
3. 修改 Data Model；
4. 修改 Backend API；
5. 修改 Frontend 投影；
6. 修改 Roadmap；
7. 新增或调整 migration/代码；
8. 在 slice-doc 中记录实际实现和验收边界。

禁止先在某个 DTO、migration 或页面中创造新状态，再事后让其他文档被动追随。

---

## 6. Migration 与历史设计规则

- V1–V16 migration 保持不可变；截至 V0.2-B，已应用的 V1–V22 均不回改；
- 新表、约束、外键和字段使用 V17+；
- 旧规范中已经被新规范取代的内容应删除或明确标记为历史，不保留两个“当前推荐”；
- 生成目录中的文档副本不具有规范效力；
- `backend/target/`、`out/`、`.DS_Store` 等生成物不得作为设计或验收证据提交。

---

## 7. 审查门槛

任何宣称“V0.1 完成”的提交，必须证明同一条真实链路：

```text
Task 创建
-> 执行快照冻结
-> 真实 Qdrant 前置检索
-> 真实模型决策
-> ToolRuntime 执行两个只读工具
-> 真实模型最终生成
-> task/step/LLM/RAG/tool/event 全部可回查
-> SSE 可从 sequence 恢复
-> 最终答案和引用可验证
```

单元测试、mock provider 或某个子模块单独成功，均不能替代这一端到端完成标准。

2026-09-12 交付补充：用户已确认 V0.3-A 手动验证通过并授权提交推送；这是用户确认结果，和此前 V47 自动预检 BLOCKED 的历史记录分开保存。IDE 中已有智谱/DashScope 凭据，此前未传入验收进程；具体说明见 V0.3 切片 §10.5。V0.3-B 仍未施工。

## V0.3-B 本轮规范同步

2026-09-12：HEAD 核对为 V0.3-A `3aa5ac6`，本轮开始 V0.3-B，旧段落的“未施工”描述保留为 A 交付时历史。B 的规范已先同步 Harness/Engine/Data/API/Frontend/Roadmap：固定材料与版本标注、分层指标、严格两报告 compare、只读终态 Episode。B01–B14 工程验证已完成；唯一12例真实运行全部终态，行为1通过/10失败/1待人工、质量0/11，B15人工验收未完成，不能声明全部通过或质量提升。结果与失败记录见切片第11节及其便携evidence。已应用 migration V1–V23 保持不可变。

2026-09-21：按用户调整的收尾目标冻结 `v0.3-baseline` 工程基线；人工质量验收延期，逐例 review 待办关闭。原 B15 未完成、10 个行为 FAIL、人工覆盖 0/11 和 NOT_COMPARABLE 保留，AI 预审仅归档。后续 V1.0 从该冻结点开始，人工 review 不再作为开工前置任务；规范依据见 [Project Spec §7.2–7.3](agentflow-hub-project-spec.md#72-v03质量回归)，交付边界见[基线发布说明](../release-docs/V0.3_BASELINE_RELEASE_NOTES.md)。

## 2026-11-30 新 V1.0 规划重定向（受控 MCP）

2026-11-30：项目定位明确聚焦 Agent 核心能力，暂停旧版偏通用后端基建的 V1.0 规划（已归档至 [legacy-v1-v2-roadmap-backup-2026-11-30.md](archive/legacy-v1-v2-roadmap-backup-2026-11-30.md)），建立 `V1.0 → V1.1 → V1.2 → V1.3` 四阶段 Agent 演进规划：
- **V1.0**：[受控 MCP 工具接入](agentflow-hub-v1-mcp-plan.md)（Streamable HTTP + 演示 MCP Server + 最小前端管理页）；
- **V1.1**：[Native Tool Calling 与轻量多轮对话](agentflow-hub-v1.1-decision-and-conversation-plan.md)（第一梯队·上）；
- **V1.2**：[写工具治理、最小 ToolPolicy 与人工审批（HITL）](agentflow-hub-v1.2-tool-policy-and-hitl-plan.md)（第一梯队·下）；
- **V1.3**：[Hybrid Search / Rerank、流式最终生成与决策自愈](agentflow-hub-v1.3-rag-streaming-and-repair-plan.md)（第二梯队）。

以上四份文档当前均处于规划冻结态，尚未开始任何切片施工；已应用 migration `V1–V23` 保持不可变。
