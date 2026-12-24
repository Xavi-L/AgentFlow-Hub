# V1.3-C 施工契约：显式 Decision Repair（`LLM_DECISION_REPAIR`）

> 文档日期：2026-12-24。
> 审查基线：V1.3-B commit `a62f634`；本切片在严格保持 `AgentDecisionParser` 零妥协的前提下，引入默认关闭、单轮最多 1 次、预算与期限受控的显式决策修复步骤 `LLM_DECISION_REPAIR` / `DECISION_REPAIR`，并同步演进 `V19` 数据库生成列与复合外键约束、Trace/Episode/Evaluation CLI 与前端投影。
> 状态：**V1.3-C 实现与验收已完成（后端/真实 PG18 30/30 + Python Evaluation CLI 18/18 + 前端 156/156 与构建全通过）**。
> 契约来源：[V1.3 规划：Hybrid Search / Rerank、流式最终生成与决策自愈](../spec-docs/agentflow-hub-v1.3-rag-streaming-and-repair-plan.md)。

## 1. 目标与切片边界

- 1.1 纳入 V1.3-C：
  - **增量 Flyway 迁移 `V31`**（[V31__add_decision_repair_constraints.sql](../backend/src/main/resources/db/migration/V31__add_decision_repair_constraints.sql)，`V1–V30` 零改动）：
    - 为 `agent_app` 新增可空列 `decision_repair_enabled BOOLEAN`（`NULL` 继承部署默认 `false`）；
    - 严格同步 `V19` 强约束：扩展 `agent_step.ck_agent_step_type` 允许 `'LLM_DECISION_REPAIR'`，扩展 `llm_call_log.ck_llm_call_log_call_type` 允许 `'DECISION_REPAIR'`，重建生成列 `llm_call_log.expected_step_type` 映射 `WHEN 'DECISION_REPAIR' THEN 'LLM_DECISION_REPAIR'`，并完整保留复合外键 `fk_llm_call_log_step_task_type (step_id, task_id, expected_step_type) REFERENCES agent_step (id, task_id, step_type)` 不松动。
  - **严格解析器零妥协 + 预算受控单次显式修复**：
    - [AgentDecisionParser.java](../backend/src/main/java/com/agentflow/agent/engine/AgentDecisionParser.java) **一字未改**：不放宽 JSON 语法，不偷偷正则剥离 Markdown 围栏；
    - 扩展 [TaskPromptBuilder.java](../backend/src/main/java/com/agentflow/agent/engine/TaskPromptBuilder.java)（`decisionRepair`）：构造受限修复 Prompt（包含截断至 `<= 8 KiB` 的不可信原始畸形输出、严格单对象 JSON 规则及完全相同的 `availableTools` 白名单，禁止变更工具白名单）；
    - 扩展 [TaskSnapshotAgentExecutor.java](../backend/src/main/java/com/agentflow/agent/engine/TaskSnapshotAgentExecutor.java)（`callStrictDecisionWithOptionalRepair`）：
      - 仅当 `STRICT_JSON` 模式下首次 `LLM_DECISION` 返回完整响应（非 `length` 截断、非超时/取消、未超 192 KiB）但 `AgentDecisionParser.parse` 抛 `AgentExecutionException` 时，先忠实落盘失败的 `LLM_DECISION` step 与 `DECISION` llm_call_log（token 已记账，且不落库原始非法文本以免破坏 Trace JSON 净化）；
      - 仅当 5 个条件**同时满足**时才创建独立 `LLM_DECISION_REPAIR` step：① `STRICT_JSON` 模式；② `snapshot.executionSettings.decisionRepairEnabled == true`；③ 本轮尚未修复（每轮硬上限 `1` 次）；④ 任务未取消且剩余 deadline 为正；⑤ 扣除已消耗 token、`finalInput + finalTokenReserve` 及修复输入估算后剩余预算仍可分配 `>= 1` 输出 token；
      - 修复调用在 V0.2-B `TaskExternalCallDeadline` 并发许可与剩余 deadline 下执行，**不重复递增 `decisionTurnsUsed`**，计入精确/保守 token 预算，返回结果再次交由同一严格 `AgentDecisionParser.parse` 校验；成功则完成 `LLM_DECISION_REPAIR`（`repaired=true, repairAttempt=1`）继续正常 `CALL_TOOL`/`FINISH`；仍失败则记录失败 `DECISION_REPAIR` 日志并以 `AGENT_INVALID_DECISION` 终止，绝不进入二次修复。
  - **Trace / Episode / Evaluation CLI / 配置版本与前端投影**：
    - 扩展 `StepType.LLM_DECISION_REPAIR`、`LlmCallType.DECISION_REPAIR`、`ExecutionRecorderTransactionService.safeLlmResponse`（与 `DECISION` 同样经 `sanitizeDecisionResponse` 净化）、`TaskEpisodeQueryService`（`"LLM_DECISION_REPAIR" -> "llmCalls"`）与 [evaluation_metrics.py](../scripts/evaluation_metrics.py)（`trace_problems` 识别 `LLM_DECISION_REPAIR`）；
    - 扩展 `TaskExecutionProperties`、`AgentApp`、`AgentAppMapper`、`Create/UpdateAgentAppRequest` + 反序列化器、`AgentAppResponse`、`AgentAppService`、`AgentExecutionOptionsResponse`、`AgentExecutionSettingsPolicy`、`ResolvedAgentExecutionSettings`、`AgentConfiguration.Overrides` 与 `PublicTaskTraceProjector`（保持历史 null 覆盖 5 字段配置哈希完全向后兼容）；
    - 前端 [AgentConfigurationForm.vue](../frontend/src/components/AgentConfigurationForm.vue) 新增“决策格式显式修复”开关，[TracePage.vue](../frontend/src/pages/TracePage.vue) Steps 与 LLM Tab 清晰标注 `LLM_DECISION_REPAIR` / `DECISION_REPAIR` 的 `决策修复` 徽章。
- 1.2 明确不纳入 V1.3-C：
  - 隐藏式多轮自动修复或放宽 `AgentDecisionParser`；
  - 对 `NATIVE_TOOL_CALL` 或 `LLM_FINAL_GENERATION` 执行决策格式修复；
  - 跳过预算或取消边界强行发起修复调用。

## 2. 验收结果与证据分层

- 2.1 后端单元测试 + 真实临时 PostgreSQL 18 集成测试：
  - `bash scripts/v13c-decision-repair-acceptance.sh`（证据 `/var/folders/rk/2gmg78l55dl2m5ld98kpb3100000gn/T/agentflow-v13c-repair.NXn90s`）：**30/30 通过**（`V13CDecisionRepairPostgresIntegrationTest` 3、`AgentExecutionSettingsPolicyTest` 7、`AgentConfigurationTest` 9、`AgentAppMapperTest` 8、`AgentDecisionParserTest` 3）：
    - **V31 数据库强约束与负向复合外键测试**：实测 PG18 应用 `V1–V31` 后 `llm_call_log.expected_step_type` 对 `DECISION_REPAIR` 生成 `'LLM_DECISION_REPAIR'`；实测强行将 `DECISION_REPAIR` 写入 `LLM_DECISION` step 或将 `DECISION` 写入 `LLM_DECISION_REPAIR` step 均被 `fk_llm_call_log_step_task_type` 拒绝（`DataIntegrityViolationException`）；
    - **脏 JSON 单次修复闭环**：模拟 V47 历史真实失败形态（Markdown 围栏包裹的合法 JSON ` ```json ... ``` `），首次 `LLM_DECISION` 严格失败后触发 1 次 `LLM_DECISION_REPAIR` 修复为合法 `CALL_TOOL(order_query)` → 执行工具 → 下一轮 `FINISH` → `COMPLETED`；核验 token 精确合计 `620 = 150 + 125 + 160 + 185`、`decisionTurnsUsed = 2`（修复不虚增轮次）、`Episode = COMPLETE`（`missingSources = []`）；
    - **二次仍非法终止**：修复输出仍非法时严格只发生 `2` 次模型调用（`DECISION` + `DECISION_REPAIR`），以 `FAILED / AGENT_INVALID_DECISION` 终止且 `final_answer IS NULL`，无第二次修复；
    - **预算不足不触发修复**：`maxTokens=8000`（`finalReserve=2000`）下首次失败消耗 `4500` tokens 后剩余不足预留与修复输入，实测 `verify(llmGateway, times(1))`、`0` 个 `LLM_DECISION_REPAIR` step、立即失败于 `AGENT_INVALID_DECISION`；
    - **默认关闭向后兼容**：`decision_repair_enabled IS NULL` 继承部署默认 `false`，脏 JSON 直接以 `AGENT_INVALID_DECISION` 失败且 `0` 个修复 step。
- 2.2 Python Evaluation CLI 单测：
  - `python3 -m unittest discover -s scripts -p 'test_evaluation_b.py' -v`：**18/18 通过**，验证 `trace_problems` 放行完整 `LLM_DECISION_REPAIR` 步骤并拦截止缺失 `llmCalls` 的残缺修复步骤。
- 2.3 前端单元测试与生产构建：
  - `npm --prefix frontend test && npm --prefix frontend run build`：**14 文件 156/156 通过**，`vue-tsc --noEmit && vite build` 零错误通过。
- 2.4 边界说明：
  - V1.3-C 验证覆盖真实 PostgreSQL 18 约束/事务、完整 `TaskRunner + TaskSnapshotAgentExecutor + Trace + Episode` 与 Evaluation CLI 校验逻辑，采用受控 `LlmGateway` 稳定复现围栏脏 JSON、双次失败与边界预算耗尽场景，不依赖外部云模型随机输出格式错误。

## 3. 面试问题与回答

- **问题 1：为什么不直接在 `AgentDecisionParser` 里加正则剥离 ` ```json ` 围栏，而是大费周章做独立的 `LLM_DECISION_REPAIR` 步骤？**
  - **回答**：在解析器里偷偷正则清洗会掩盖模型协议遵循退化，使评估（V0.3 Evaluation CLI）和线上 Trace 无法区分“模型一次遵守协议”与“模型违约后靠兜底修回”，还会诱发更复杂的半截文本误提取风险。改为默认关闭的显式 `LLM_DECISION_REPAIR` 步骤后：① 严苛解析器始终作为唯一真理校验门禁；② 每一次格式违约与额外修复调用都在 `agent_step` 和 `llm_call_log` 中独立留痕、可统计违约率；③ 修复消耗的延迟和 token 全部透明记账并受任务总预算约束，评测时能客观衡量开启修复的收益与成本。
- **问题 2：数据库迁移 `V31` 为什么不能只改 `CHECK` 约束，还必须重建 `expected_step_type` 生成列和复合外键？**
  - **回答**：`V19` 为了在数据库层杜绝“把决策调用挂到工具或最终生成步骤上”的脏数据，在 `llm_call_log` 上定义了持久化生成列 `expected_step_type`（`CASE call_type WHEN ... END STORED`）并通过复合外键 `fk_llm_call_log_step_task_type (step_id, task_id, expected_step_type) REFERENCES agent_step (id, task_id, step_type)` 强绑定。PostgreSQL 不允许直接 `ALTER` 已有生成列的表达式，如果只改 `CHECK` 而不重建生成列，`DECISION_REPAIR` 的 `expected_step_type` 会算出 `NULL` 导致复合外键失效或写入失败。`V31` 在不回改 `V19` 的前提下，先卸除复合外键与旧 `CHECK`、扩展 `agent_step` 约束、重建含 `DECISION_REPAIR -> LLM_DECISION_REPAIR` 映射的生成列，再原样恢复复合外键，并通过 PG18 负向插入测试证明跨类型绑定仍被数据库硬拒绝。
- **问题 3：开启 Decision Repair 后，如何防止模型持续输出畸形 JSON 造成死循环或挤占最终回答预留预算？**
  - **回答**：有三道硬护栏：① **单轮硬上限 1 次**：`callStrictDecisionWithOptionalRepair` 只在一次决策循环内允许一次 `LlmCallType.DECISION_REPAIR` 调用，修复结果仍不过 `AgentDecisionParser` 直接以 `AGENT_INVALID_DECISION` 终止任务；② **预算预检保护最终回答预留**：触发修复前调用 `optionalOutputCap` 检查 `maxTotalTokens - consumed - repairInput - (finalInput + finalTokenReserve) >= 1`，若剩余预算不足以同时容纳修复和最终回答预留，直接跳过修复并按原 `AGENT_INVALID_DECISION` 失败，绝不创建修复步骤也不透支预留；③ **失败类型白名单**：仅当完整输出解析失败（`AgentExecutionException`）时才允许修复，`finishReason=length`、超时、取消或超 192 KiB 均直接终止不触发修复。
- **问题 4：`LLM_DECISION_REPAIR` 对 `decisionTurnsUsed` 和 `TaskEpisodeQueryService` / Evaluation CLI 完整度统计有什么影响？**
  - **回答**：`LLM_DECISION_REPAIR` 是对当前失败决策轮的格式修复，不是新一轮业务规划，因此只有 `LlmCallType.DECISION` 递增 `state.turns`（`decisionTurnsUsed`），修复调用不重复计数；而 token 用量则将首次失败的 `DECISION` 与 `DECISION_REPAIR` 全部累加进任务总 token。同时，`TaskEpisodeQueryService` 与 `scripts/evaluation_metrics.py` 均将 `LLM_DECISION_REPAIR` 映射到必填 `llmCalls` 集合，确保包含修复步骤的任务仍能通过 `Episode COMPLETE` 与 Evaluation CLI 完整度校验。
