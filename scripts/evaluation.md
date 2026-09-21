# V0.3 Evaluation CLI

`python3 scripts/evaluation.py` 提供 `run`、`resume`、`report`、`judge`、`compare`、`episode`。使用 Python 3 标准库，通过普通 JWT HTTP 接口协调正常任务；B 的 report/compare 完全离线，episode 只 GET 原终态任务。没有 Evaluation UI、数据库评测平台、LLM judge 或 task 自动重跑。

连接和鉴权只从 `EVAL_BASE_URL`、`EVAL_TOKEN` 环境读取。地址可以是服务根地址或以 `/api/v1` 结尾；禁止含 userinfo、query、fragment 的地址，不跟随 HTTP 重定向。JWT 不通过命令行传入。以下命令假设环境已由本地秘密管理方式配置。

```sh
python3 scripts/evaluation.py run --suite /private/tmp/eval-suite.json --run-dir /private/tmp/eval-run-new
python3 scripts/evaluation.py resume --run-dir /private/tmp/eval-run-new
python3 scripts/evaluation.py report --run-dir /private/tmp/eval-run-new
```

`run` 要求全新目录；已有目录不会覆盖。`resume` 继续同一不可变计划，`report` 离线重新派生报告，不需要 JWT。进程退出码：`0` 表示全部样本完成协调（任务失败或明确准入拒绝也可以完成协调）；`2` 表示仍有未知提交/观察未完成/未发送样本或用户中断；`1` 表示计划、文件、身份、锁或其他操作错误。它们不是回答质量分数。

最小 suite 示例：先通过配置版本 API 发布并检查配置，将实际 Agent/version ID 写入该文件。

```json
{
  "agentId": "123",
  "configVersionId": "456",
  "suiteMode": "CONTROLLED_CONTRACT",
  "dataset": {"datasetId": "my-controlled-contract", "version": "v1"},
  "trials": 1,
  "cases": [
    {
      "caseId": "case-1",
      "userInput": "查询订单 ORDER-001 的支付状态。",
      "expected": {"taskStatus": "COMPLETED"},
      "requiredJudgments": ["tool-evidence"]
    }
  ],
  "budget": {
    "maxPlannedTasks": 1,
    "maxTotalTokens": 60000,
    "observationTimeoutSeconds": 120,
    "requestTimeoutSeconds": 10,
    "pollIntervalSeconds": 1,
    "maxNetworkChecks": 3
  },
  "materials": {"businessFixture": null, "corpusManifest": null},
  "ruleSet": null,
  "rubric": null,
  "metricSchema": null,
  "environment": {"applicationRevision": "development"}
}
```

`suiteMode` 必须显式选择 `CONTROLLED_CONTRACT` 或 `REAL_PROVIDER`；写成后者不证明使用了真实模型，实际调用身份保存在证据中。`cases`、`trials`（1–100）、输入、预期和判定项先一次性登记；case ID 不重复，试次从 1 开始。并发固定 1，按声明顺序执行，不随机抽样。未提供 `metricSchema` 的 A 计划继续只做关联报告；提供 B 指标版本的计划执行下述分层判定。缺项保留 null/未知。可以提供 `configHash` 来校验人工选中的版本；CLI 总会读取指定版本并用同一规范化算法验证返回的完整 config 和 hash。每个任务预算来自该不可变版本的 `budgets`，不会添加私有执行入口或更改任务预算。

`dataset.contentHash` 由全部源 case 内容（含标签和预期）重新计算。可选 `environment.effectiveConfigHash` 和 `environment.applicationRevision` 会与 Task/Trace 实际证据核对并记录漂移。`environment.executionSnapshot` 支持递归对象子集核对，例如 `{"chatModel":{"provider":"CONTROLLED","model":"fixture"}}`；数组按原顺序和长度核对，缺失字段不等于 null。其他 environment key 明确记录 `EXPECTED_CONDITION_UNSUPPORTED`，停止新增提交，不静默忽视预期。材料、规则的期望描述与 `actualEvidence` 实际采集证据分开；严格比较还要求可移植内容、实际 Task/Trace、构建证明及运行期间材料 guard。

运行目录为当前用户独占的 `0700`；文件为 `0600`。目录包含不可变 `manifest.json`、追加 `journal.jsonl`、`artifacts/`、派生 `report.json` 和 `report.md`。manifest 保存真实 `/users/me` owner ID、CLI Git SHA/dirty 和脚本内容 hash、完整样本计划、每例预生成 key、原始输入与精确请求内容。鉴权 header 只在发送时追加；manifest 中的 headers 仅有 `Idempotency-Key`。先创建空 journal，再原子发布/fsync manifest；出现完整 manifest 时已有可恢复 journal。若初始化在 manifest 发布前中断，则没有任务请求发出，残留目录不视为可恢复计划。

每次网络提交前先追加、flush、fsync 提交意图。journal 有递增序号和逐记录 hash 链；manifest、artifact 均核对内容 hash。崩溃形成的无换行末尾可以忽略；`resume` 持锁截除该尾部再追加，`report` 只报告忽略的字节数。完整中间行损坏、身份/序号/hash 不匹配会明确拒绝。`.lock` 使用本地 `flock` 排他锁，包含 report 在内的写入命令不能并发操作同一目录，崩溃由操作系统释放锁。

初次明确 4xx 业务拒绝记录为 `ADMISSION_REJECTED`，在原 run 不重试。5xx、断连、无效成功响应按 `SUBMISSION_UNKNOWN` 处理；最多核对 3 次（初始发送另计，因此最多 4 次 POST），每次发送前先持久化核对计数，所有 resume 共用该上限。核对严格重用完整原请求和原 key。已经未知的提交即使核对时得到 401、404、409，也不能证明第一次没有创建任务，继续保留未知；绝不自动换 key。核对成功只关联原 task。

`resume` 可以首次发送原计划的 `PLANNED` 样本。已经关联 task 的样本只 GET 原 Task/Trace；FAILED/CANCELLED/TIMED_OUT/COMPLETED 都不会重跑。有限观察时间届满记录 `OBSERVATION_INCOMPLETE`，不取消任务、不伪造任务 `TIMED_OUT`。Task 与 Trace 的 task ID、状态、事件水位及配置投影一致，且取得实际快照时，才记录收敛证据与持久终态。

总 token 上限和最大计划任务数先固定。每个新增提交都预留该版本的最大 task token 预算；已终态任务只有 `EXACT` 用量可用于计算剩余预算。未知提交、未完成观察、UNKNOWN/ESTIMATED 等非精确用量、配置/构建预期漂移都会停止新增提交，并保留余下 `PLANNED`。`plannedMaximumTokens` 记录全计划的最坏预算；总 token 上限小于它时，实际精确用量可能允许后续样本继续，但无法安全预留下一例时必须停止。停止原因进入报告，不缩减样本分母。

报告从 manifest 全集出发，逐例保留准入拒绝、无 task 的未知提交、已关联失败和中断、观察未完成及未发送样本，列出 `N_planned/N_submitted/N_admissionRejected/N_linked/N_terminal/N_incomplete` 和原 task 状态分布。A 计划的 `N_scored` 固定为 0；B 计划按适用人工判定记录计算，未判定仍为 `NOT_EVALUATED`。每例实际配置、effective hash、持久原因、usage、恢复事实、调用模型来自 Task/Trace；原始安全快照和结果保存在 artifact 中，不能用预期条件补写实际证据。

CLI 的 Git SHA/dirty 只能证明 CLI 本身；普通 Task/Trace 目前只提供服务端 `applicationRevision`，缺少服务端 clean/dirty 或镜像 digest 的可验证关联时，报告明确 `strictBuildIdentity.available=false`。`development`、手填 SHA、分支/镜像标签以及 CLI 本机 Git 都不会被提升为严格服务端构建身份。

为同时保留原始幂等输入并避免将凭据写入运行文件，CLI 在创建目录和 POST 之前拒绝检测到秘密的输入/预期/材料/配置；不会先改写输入再当成原实验。检测包括当前 JWT、常见凭据赋值、Bearer/JWT/API key 格式和带凭据 URL，也检测 JSON key。Trace/异常的持久化路径二次脱敏，秘密字段值替换，含秘密的 key 删除，错误不回显响应正文、连接地址或异常原文。原样、无标识的任意随机串无法自动判定为秘密，因此评测材料仍须使用无真实凭据的样本。resume 必须保持服务地址身份和实际 owner 一致；Trace 不可见时只报告未完成，不读取内部接口或数据库绕过鉴权。

验证命令：

```sh
python3 -m unittest discover -s scripts -p 'test_evaluation.py' -v
```

测试使用受控 loopback HTTP 服务、独立 CLI 子进程和真实文件 `fsync/flock`，覆盖共享 golden vectors、失败全集分母、POST 响应丢失、意图落盘后/POST 后且 taskId 写前 `SIGKILL`、恢复未发送样本、已关联失败不重跑、跨 resume 核对上限、401/404/409 不能消除提交未知、观察耗尽、尾行/中间损坏、单写者锁、预算停止、缺失严格构建身份、敏感内容与 Trace 访问拒绝。这是 CLI 工程受控证据，不是真实 PostgreSQL、V47 provider/Qdrant 或回答质量验收的替代品。


## B 固定材料与实际证据

固定业务数据位于 `eval/payment-diagnosis-v1/`，受控故障计划位于 `eval/controlled-contract-v1/`。两种 `suiteMode` 不能聚合为同一真实模型质量。源标注由材料审查产生；它不是用户对模型答案的人工判定。真实执行使用 `scripts/v03b-real-provider-acceptance.sh`，只初始化全新专用 PostgreSQL 数据库。

B suite 使用 `metricSchema={version,hash,content}`；`ruleSet`、`rubric` 同样记录规范化 JSON 内容及 hash。case 保留 `expected`、`relevance`、`quality` 和 `rubricRef`。`expected.tools={mode:"EXACT"|"SUBSET",names:[],order?:[]}` 读取持久 ToolRuntime 日志：`SUCCESS/FAILED` 属于已进入 handler 的记录，`REJECTED` 不计为执行。需要澄清等语义行为时声明 `requiredBehavior`，必须有显式人工 `behavior` 判定。

相关性标注为 `relevance={reviewStatus:"REVIEWED",evidenceKeys:[...],k:5}`。使用实际 `SUCCESS` RAG 的有效命中顺序、完整 rank 1..N 和 `documentId/generation/chunkId` 到 evidenceKey 的映射；映射还核对 hit 正文 hash。K 必须与实际 retrieval topK 一致。空成功检索记 0；已记录检索失败的端到端 Hit/MRR 记 0 并单列失败；未创建、未检索、缺 Trace/映射、检索窗口不足均为 null/NOT_EVALUATED。

`materials.files` 必须保存相对路径、UTF-8 `contentText`（兼容 `bytesText`）及字节 `sha256`（兼容 `hash`）。还需业务 fixture、语料 manifest、chunking、embedding/index、工具实现和初始化描述。`evidenceMapping` 含 `{documentId,generation,chunkId,evidenceKey,contentHash}`。`actualEvidence.materials` 是运行器从 PostgreSQL、owner HTTP 文档/块读取后取得的内容，不能将计划直接标为实际。

`actualEvidence.build` 记录 `source=RUNNER_BUILD_ATTESTATION`、Git SHA、dirty、实际编译产物 `artifactDigest` 和与任务 runtime 相同的 `applicationRevision`。比较还要求非空 `artifactEntries`，逐项相对唯一路径和 SHA-256、包含 `AgentFlowApplication.class`、`compiledFiles` 与条目数一致，并重新计算规范化清单 digest；仅有 digest 字符串或声明来源不足。

这是本地运行器对启动产物的证明，不是远端平台签名。普通 Task/Trace 没有服务器构建证明时仍保持 missing，CLI 自身 Git 身份不替代服务器身份。

运行器在每个 `before_submit` 和最后一次观察后验证业务行、工具目录、文档/块代次与内容、Qdrant index 配置和编译产物；写 `material-guards.json`。若发生漂移，在提交意图之前停止，当前及剩余样本保持 PLANNED，`RUN_STOPPED=ENVIRONMENT_DRIFT` 留在 journal。report 将 guard 内容和 hash 固定到自己的 revision；compare 要求每个计划样本与最终 guard 完整、来源标记明确、实际 hash 匹配，而不是只接受 `same=true` 声明。

## B 报告与人工修订

B 报告保存 `agent-eval-report-v2`、完整 manifest、脱敏原 Task/Trace、各项 metric version/value/status/reason/evidence/source 和原计划全集。`report.md` 显示指标值、分母、coverage 以及逐例行为/Hit/MRR/质量状态。

- `completedTaskRate = COMPLETED / N_planned` 只是执行比例。
- `expectedBehaviorPassRate = PASS / N_planned`，另报行为判定 coverage。预期失败或拒绝可以通过；缺输入的澄清由已声明的人工行为项判定。
- `qualityPassRate = PASS / (PASS+FAIL)`；`qualityCoverage = (PASS+FAIL) / N_qualityApplicable`，零分母为 null。四个语义维度分别保留未判定，严格比较另外要求 `N_qualityHumanComplete=N_qualityApplicable`。
- 用量保留原始已知 tokens，UNKNOWN/ESTIMATED/恢复不完整总量不进入精确用量 coverage；恢复停机间隔不计算为执行 latency。

引用检查同时核对答案 `[S数字]` 语法、body 引用和 task.citations 一致，以及 ID 位于本 task 的合法 RAG hits。它不判断引用是否支持结论。缺权威答案而要求回答时，答案可用性 FAIL；人工语义项仍保持未评。

提交已有人工判定（不要将下述示意结论直接用于真实样本）：

```sh
python3 scripts/evaluation.py judge --run-dir /private/tmp/eval-run-new --judgment /private/tmp/human-judgment.json
python3 scripts/evaluation.py report --run-dir /private/tmp/eval-run-new
```

判定 JSON 必须含 `caseExecutionId`、原 `taskId`、`rubric={version,hash,content}`、`reviewerId`、带时区的 ISO `judgedAt`、总 `reason`；`dimensions` 的键为 `factualCorrectness/evidenceSupport/recommendationReasonableness/uncertaintyExpression`，每项为 `{status:"PASS"|"FAIL",reason:"人工依据"}`。声明 `requiredBehavior` 的 case 还需 `behavior={status,reason}`。CLI 校验关联和记录形状，但不替用户确认判定人身份，也不会自动创建这些语义结论。

首次记录的 `supersedes` 省略或 null；修订必须指向该 case 最新 `recordHash`。记录写入追加的 `judgments.jsonl`，有全局 revision/hash 链，不覆盖旧判定。rubric 更新时保存新的完整内容与 hash；最新 rubric 为报告当前判定版本，仍使用旧 rubric 的 case 重新显示未评，不能把旧结论移植到新规则。每次报告按 `reportHash` 存入 `reports/<hash>.json`；顶层 report.json 是最新派生副本，旧报告留存。没有可核对的规则/rubric 内容时严格比较失败。

## 两报告 compare 与只读 Episode

```sh
python3 scripts/evaluation.py compare --left /private/tmp/run-a/report.json --right /private/tmp/run-b/report.json --changed-path configuration.agent.systemPrompt --output /private/tmp/comparison-new.json
python3 scripts/evaluation.py episode --task-id 123 --output /private/tmp/episode-123-new.json
```

compare 只读取指定的两个报告，不搜索其他报告、选择最佳配置或提交任务；`--changed-path` 可重复。只允许实际投影中的具体叶字段，禁止根路径/通配符。不同版本 ID/hash 只是身份，比较实际 snapshot、模型返回身份、语料/工具/参数、规则、计划/eligible 集和构建；同一版本部署默认变化也会被检出。材料重建时只有所有 bytes、配置及 evidence 映射可核对，才规范化物理 ID/代次。

compare 校验 manifest/report/artifact/judgment/guard 关联，并从原证据重新计算逐例指标与汇总；删除失败/未判定样本、修改分母或报告分数不能成为完整比较。计划不完整、人工四维覆盖不足、缺实际材料/构建、Trace 删除/截断、未声明变化均输出 `NOT_COMPARABLE`（退出 2），保留两份原报告及原因，不生成质量差值/胜负/提升结论。`COMPARABLE`（退出 0）只提供本轮配对观测和描述性差值，不表示稳定提高、因果关系或显著性；要求固定 provider 内部 revision 而不可观察时仍不可比。

Episode 只 GET `/api/v1/tasks/{taskId}/episode`，校验 schema、原 task ID、终态、规范化 `sourceTraceHash`、completeness 及 4 MiB 容量；409 非终态、404 owner 不可见、422 超容量如实返回。输出文件必须全新；不会查询当前 Agent、刷新任务或重新调用模型/工具。本地再次脱敏若改变正文，保留服务器 hash，并额外记录 `localSourceHash/localRedactionApplied`，不把脱敏后的内容假装为服务器原字节。恢复/retention 的 PARTIAL 原样保存。

B 受控边界测试：

```sh
python3 -m unittest discover -s scripts -p 'test_evaluation_b.py' -v
python3 -m unittest discover -s scripts -p 'test_evaluation.py' -v
```

真实服务与人工判定完成情况见切片最新证据；受控测试里的显式人工 fixture 判定不证明真实业务答案已经由用户审核。
