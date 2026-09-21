# V0.3-B 固定业务材料

2026-09-21工程冻结说明：本轮人工质量验收延期，逐例review待办已关闭，不再要求填写模板。下文的人工判定要求描述正式质量证据契约；现有11例仍NOT_EVALUATED，AI预审不计入人工覆盖。`v0.3-baseline`冻结不宣称B15通过，人工review不再作为V1.0开工前置任务，见[发布说明](../release-docs/V0.3_BASELINE_RELEASE_NOTES.md)。

`payment-diagnosis-v1/` 是十二例小规模工程回归基线，包含九条独立订单与七条支付日志、四份短知识文本、版本化规则/rubric 和精确文件字节 SHA-256。它不是行业 benchmark。案例覆盖正常超时、缺订单号、订单不存在、未知扣款、无日志、等待状态、旧失败日志与当前已付状态、余额不足、无依据退款承诺、数据冲突、缺超时时长和重复扣款风险。

`cases.json` 的 requiredFacts/forbiddenClaims 和相关 evidenceKey 来自同目录固定业务记录、固定知识文本与既有只读工具契约，标注为 Codex 编写并对照来源审查。`REVIEWED` 指材料与标注的来源一致性审查；不表示用户已确认参考答案，也不表示真实模型输出经过人工评分。所有真实回答的四维语义判定仍须由用户指定的人补充，默认 `NOT_EVALUATED`。

P03 订单不存在按当前 `DemoOrderService` 和任务执行器契约预期 `FAILED/SYSTEM_ERROR/COMMON_NOT_FOUND`，仅已尝试的 `order_query` 被记账，不要求第二个工具或答案，语义质量为 `NOT_APPLICABLE`。这属于真实业务预期失败，不是故障注入。P07 同时核对当前 PAID 与带发生时间的超时日志；订单 DTO 不公开更新时间，不能据固定数据库中存在的审计时间宣称模型实际读到了该时间。

`controlled-contract-v1/` 单独定义非法工具参数、准入拒绝、中断等受控场景。受控结果不并入真实模型样本分母或质量分数；受控测试实际执行证据见切片验收记录，不能仅凭该文件存在判定通过。

运行前通过安全环境准备设置 Chat 与独立 DashScope 凭据，禁止把值写入参数或日志。可调用仓库的 IDE 环境启动器（参数见该脚本帮助），再执行：

```sh
bash scripts/v03b-real-provider-acceptance.sh --preflight-only
bash scripts/v03b-real-provider-acceptance.sh
python3 -m unittest discover -s scripts -p 'test_v03b_materials.py' -v
```

预检只有只读服务探测，不发 Chat/embedding 请求。正式运行创建全新 `agentflow_v03b_real` PostgreSQL cluster 和独立 Qdrant collection，编译生产 Java 类与运行依赖，记录实际 classpath 内容身份，再初始化固定业务记录。`initialize.sql` 拒绝其他数据库名及已有 `eval_` 记录；不修改 V1–V23 migration，不 reset 用户数据库。

文档通过普通 owner HTTP API 上传、解析、向量化。固定分块是 `structured-token-v1` 的 `800/120`，四份短文本各须形成一个 chunk；embedding 为 DashScope `text-embedding-v4/1024`。运行清单嵌入可复制的材料正文/字节 hash，并保存实际 `documentId/generation/chunkId` → evidenceKey、源文件 hash、chunk 正文与 hash，不依赖原机器文件路径或代次继续留存。

十二例计划一次性登记，每例一 trial、并发一、每 task 24,000 tokens/5 steps/3 tool calls/300 秒，总预定上限 288,000 tokens。每次首次提交前及最后取证后核对 PostgreSQL 固定行、工具定义、知识 generation/READY/chunk 正文、Qdrant 参数/四个 point 与实际编译产物 digest；漂移或读证据失败时停止新增提交，保留未执行计划、原分母及失败。既有任务只观察，不自动换 key 或重跑；未知用量沿用 CLI 保守预算门禁。

每轮使用全新 `V03B_CONTROL_DIR`，不覆盖旧轮。`run/` 保存 manifest、journal、脱敏 Task/Trace、材料初始读回、逐例 guards、报告及只读调用计数。脚本在后端仍运行时用真实 CLI 执行 report、显式两报告 compare、同 task 两次 episode；记录前后 PostgreSQL LLM/ToolRuntime/RAG/task 计数、CLI 退出码和稳定 Episode hash。复制 `run/` 后仍可离线核对材料和重出报告；原始后端日志/PG data 只留在私有临时目录，不作为便携证据提交。

compare 的同轮副本检查只证明读取和门禁；人工质量覆盖缺失时应返回 `NOT_COMPARABLE`，不能宣布改善。单轮基线不产生提升、因果、显著性或泛化结论。没有人工判定时，正式 B15 仍未完成，即使十二个 task 都是 `COMPLETED`。

本轮不提供 Evaluation UI/数据库平台、自动调参、LLM judge、自动重跑或写操作工具。
