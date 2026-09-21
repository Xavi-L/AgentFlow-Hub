# V0.3 施工契约：配置版本、评测关联与最小回归基线

> 文档日期：2026-09-12。审查基线：`main@dce66e3365f45f2492d1b10d7c03118ac1564514`。
> 状态：**V0.3-A 已交付；V0.3-B 工程实现及 B01–B14 验证完成；2026-09-21 收尾目标改为 `v0.3-baseline` 工程基线冻结，人工质量验收延期，B15 仍未完成**。人工 review 待办关闭，不再作为 V1.0 开工前置任务。A 的历史自动预检与用户确认见第 10 节；B 的独立执行证据及冻结边界见第 11 节。
> 版本范围来源：[Project Spec §7.2](../spec-docs/agentflow-hub-project-spec.md)；边界继承 [Harness Design](../spec-docs/agentflow-hub-agent-harness-design.md)。
> 顺序：先完成 [V0.2-A](../V0.2-slice-docs/01_TASK_RECOVERY_AND_INTERRUPTION_PACKAGE_INTERFACE.md) 的中断收尾，再分别施工 **V0.3-A 版本与评测关联**、**V0.3-B 最小质量回归基线**。相关中断场景依赖 V0.2-B 的验收，不把其缺口藏到评测里。

## 1. 目标与已存在的基础

第一目标是每一条评测知道“计划测什么、实际执行了什么、使用什么配置和材料、按什么规则判断、与另一轮能否比较”。质量提高是数据结论，不是本版本功能交付后的默认结论。

[AgentTaskExecutionSnapshot](../backend/src/main/java/com/agentflow/agent/snapshot/AgentTaskExecutionSnapshot.java) 已记录 agent、runtime、chatModel、retrieval、tools 与 executionSettings；[高级设置切片](../V0.1-slice-docs/51_AGENT_ADVANCED_SETTINGS_PACKAGE_INTERFACE.md)已经使用 `agent-task-snapshot-v2` 冻结解析后的设置和来源，兼容历史 v1。

[AgentTaskSnapshotResolver](../backend/src/main/java/com/agentflow/agent/snapshot/AgentTaskSnapshotResolver.java)在短事务中解析依赖；`applicationRevision` 可回落为 `development`。这个字符串不能单独证明实际代码身份。不得把已有快照当作空白重写，也不得把历史缺失字段用今天默认补齐。

[AgentTaskApplicationService](../backend/src/main/java/com/agentflow/agent/task/service/AgentTaskApplicationService.java)已先查同 owner 的幂等请求，再执行独立创建事务。保留该顺序及并发唯一约束冲突后回读的模式；评测不获得绕过正常任务准入的特殊通道。

### 1.1 三个对象必须分开

| 对象 | 负责回答的问题 | 不负责证明 |
| --- | --- | --- |
| 不可变配置版本 | 用户选择了哪组 prompt、参数、预算、覆盖值和绑定选择 | 依赖数据永远不变、provider 永远不变 |
| 任务实际执行快照 | 这个 task 最终解析出哪些参数、工具定义和文档 generation | 崩溃后能继续执行、输出完全确定 |
| 评测运行清单与证据 | 本轮样本、数据、语料、评分规则、环境与实际 task 的关联 | 仅凭结构合法就证明回答正确 |

同一配置版本中的某项值可声明继承部署默认。因此相同 `configVersionId` 不保证不同时间创建任务的有效配置完全相同；比较必须读取实际快照与运行清单。

### 1.2 本轮选择的最小产品形态

A 实现配置版本 API、普通任务的版本关联，以及**本地 Evaluation CLI + 持久运行文件**。B 补固定标注集、指标/人工判定、报告、显式比较检查和动态 Episode 导出。

首版不建 Evaluation Web UI，不建 `eval_run/eval_case_result/agent_episode` 数据库平台。配置版本确实需要数据库持久化；评测运行采用可校验、可重入的本地清单与日志，避免为轻量基线新增调度平台。以后增加 Evaluation API 或数据库存储必须保持本文逻辑身份和指标定义，不能因此改变 task 事实所有权。

本文 A/B 完成不自动覆盖未来回归平台、自动配置搜索或质量提升承诺。

## 2. 给 Codex 的实施顺序与不变量

先核对施工 HEAD；先更新受影响的 Data Model、Backend API、Engine/Frontend 和 Harness 投影，再实现 migration、代码和测试。本文给出版本限定目标，不把新 API 写成当前已经存在。已应用 migration 不修改；按实际主线分配后续编号。

按以下顺序交付，每一步有独立可验收增量：

1. 不可变配置表示、版本发布/读取、普通 task 创建与幂等兼容。
2. A 的运行清单、逐例提交关联、未知提交核对、只读取证与无评分报告。
3. B 的固定材料、标注和规则指标、人工质量结果与覆盖率。
4. B 的显式比较条件检查、动态 Episode 导出与完整回归证据。

禁止先实现“自动找最优配置”再补数据版本；禁止 Evaluation 直接调用 Engine 私有方法、直接写 task 终态或通过修改当前 Agent 来轮流模拟历史配置。

## 3. V0.3-A：不可变配置版本

### 3.1 配置草稿与版本发布

现有 Agent 编辑接口继续操作可变草稿，保持现有字段省略/null、启停、owner 隔离和绑定保存语义。草稿编辑不修改任何已发布版本。所谓“修改配置产生新版本”，是指修改后的内容被发布或用于新任务时必须形成新的不可变记录；不是每次修改名称/描述都制造一个版本。

新增 `POST /api/v1/agents/{agentId}/config-versions`：在一个一致的数据库读取视图中捕获当前已提交草稿，校验配置并发布不可变版本。首版请求体为 `{}`；不接收任意 provider 地址、密钥或绕过 schema 的配置 blob。

显式发布返回版本及完整安全配置投影；调用者据此选择版本。不宣称连续多个现有编辑接口构成一个交互大事务。需要稳定评测时，先发布并检查所选版本，再提交任务。

按 `(owner, agent, configHash)` 去重复用同一内容版本；响应丢失后再次发布相同内容不产生不同语义版本。不同内容形成新版本；版本不可 UPDATE，不提供修改/删除版本 API。名称与可选显示标签不能作为执行身份。

### 3.2 配置内容与持久化

新增 `agent_config_version`，最小逻辑字段如下，物理类型采用项目既有 ID/时间规范：

| 字段 | 约束 |
| --- | --- |
| `id` | 不可变 ID，公开为字符串 |
| `user_id / agent_id` | owner-scoped 关联；不得引用另一 owner 的 Agent |
| `schema_version` | `agent-config-v1` |
| `config_hash` | 对规范化配置内容的 SHA-256；与 schema version 一起识别解释规则 |
| `config_json` | 完整不可变配置，不是指向可变 Agent 字段的指针 |
| `created_at` | 发布/首次捕获时间，不参与内容哈希 |

唯一约束为 `(user_id, agent_id, schema_version, config_hash)`；通过一致快照读取、必要的行锁与唯一约束处理并发发布，不以应用端“先查没有”替代数据库约束。发布过程不得包含 LLM、Qdrant 或工具 I/O。

`config_json` 必须覆盖：systemPrompt、模型选择及 temperature/topP、总决策/工具/token/时间预算、五项高级设置的原始覆盖值（包括明确继承的 null）、知识库绑定选择、工具绑定选择及现有影响执行的绑定参数。不能只给 Agent 主表加版本号而把绑定留在可变引用外。

配置版本冻结的是**配置选择**。实际文档 generation、工具当前 schema/implementationVersion、运行时规则、部署默认与能力策略由创建 task 时解析并写入实际快照；版本不归档全部外部依赖。该区别必须在 API 与报告中可见。

不保存密码、JWT、API key、连接串或带凭据地址；执行密钥仍从部署读取。旧版本不绕过当前 owner、Agent 启停、工具 hard validation 和知识 READY 准入；相关资源不可用时明确拒绝，不偷偷退回当前草稿或替换工具。

### 3.3 普通任务关联与实际快照

现有 `POST /api/v1/agents/{agentId}/tasks` 增加可选 `configVersionId`：

- 显式提供：必须属于同 owner、同 Agent，解析配置时只读该不可变配置内容；不得再从当前草稿拼接 prompt、预算或绑定。
- 省略/null：兼容旧调用，在创建事务的一致视图中捕获当前草稿，创建或复用配置版本，再生成任务实际快照。不要强制旧 UI 先调用发布接口。
- 新创建 task 都持久保存所用版本；历史 task 保持 nullable，不反向创建“当年的版本”。
- 配置捕获、依赖解析、task/原始事件写入与 after-commit dispatch 必须保持原有创建原子边界；失败不留下假成功 task 或提前执行。
- 依赖解析仍使用当前安全准入与部署策略；不同实际默认/generation/工具定义进入各自快照，不改写版本和旧 task。

新增 `agent_task.config_version_id`（历史可空，owner+agent 一致的复合外键）与 `effective_config_hash`（历史可空）。Task 详情与 Trace 增加 `configuration={configVersionId,configHash,effectiveConfigHash}` 投影；现有 `executionSnapshot` 继续保存全部实际值。

本片选择把版本关联放在 task 与独立投影中，**不为了产品名 V0.3 把 snapshotVersion 改成 3**。当前 v2 结构不变；以后真的改变快照结构时才升级格式并提供历史读取策略。读取历史 v1/v2 缺少的配置身份时显示未知/缺失，不从当前 Agent 推导。

### 3.4 哈希契约

冻结 `config-canonical-json-v1`，两种哈希都记录算法版本，不能依赖任意 JSON 序列化器的偶然输出：

- 对象键递归排序；规范化数值表示，等值的 `1/1.0` 与负零一致；拒绝非有限数值。
- 字符串保留原字符、大小写、空白与换行；不能 trim prompt/userInput，也不能对语义文本偷偷作 Unicode 归一化。
- 有语义顺序的数组保留顺序；仅对明确无序的绑定集合按稳定 ID 排序。
- null 与缺失是否等价由配置 schema 决定：先按该 schema 形成完整字段表示，再哈希，不用今天的部署默认代替 null。
- 保存规范化算法的跨 Java/CLI golden vectors，至少覆盖键顺序、数字、中文、换行、空白、null 和绑定顺序。

`configHash` 只针对不可变原始配置。`effectiveConfigHash` 针对实际快照中影响执行的值及规则/策略、模型、工具和检索依赖身份，排除 task ID、创建时间、显示标签和配置版本 ID 等观察性字段；不把相同实际值的来源标签误当成数值变化。完整实际快照和来源仍须保留。

哈希是完整性与快速检查手段，不代表模型输出相同，也不能取代字段级差异报告。跨重建数据库的材料等价性另见 §6，不直接比较雪花 ID 就认定材料不同或相同。

### 3.5 幂等指纹兼容

保留 `(owner, clientRequestId)` 唯一性以及原始 userInput 的精确字节语义。**先回读已有请求，再解析今天的配置**，否则用户只是确认旧提交也可能受到新配置/禁用状态影响。

- 未显式选择版本的请求继续使用原有 Agent ID + 原始 userInput 指纹规则，不为历史请求重算指纹。
- 显式 `configVersionId` 使用带域/版本标记的新指纹，包含 Agent ID、原始 userInput 与请求中显式版本 ID。省略与显式指定即使最终命中同版本，也视为不同请求形态；相同 key 切换形态返回冲突。
- 同 key 改 Agent、输入或显式版本：`409 / TASK_IDEMPOTENCY_CONFLICT`。
- 同一已成功创建的请求确认时，即使草稿/默认/启停状态后来变化，也返回原 task；不得重新解析后创建第二次执行。
- 发布版本的内容去重，不等于 task 幂等；不能拿 configHash 充当 clientRequestId。

新增版本 API 沿用鉴权与响应 envelope：

| 接口 | 行为 |
| --- | --- |
| `POST /agents/{agentId}/config-versions` | 新内容 201；相同内容复用 200；返回不可变版本 |
| `GET /agents/{agentId}/config-versions` | owner-scoped、分页列表，不泄露其他 owner 内容 |
| `GET /agents/{agentId}/config-versions/{configVersionId}` | owner+agent-scoped 详情 |
| `POST /agents/{agentId}/tasks` | 新建 201、确认原请求 200；新增可选版本选择 |

以上路径均以 `/api/v1` 为前缀。不存在、跨 owner 或不属于该 Agent 的版本统一按不可见资源返回 404，不泄露存在性；非法请求形态沿用 `COMMON_PARAM_INVALID`。历史版本当前不满足执行准入时返回对应既有安全错误，不自动回落。

## 4. V0.3-A：Evaluation CLI 与逐例运行关联

### 4.1 入口与存储选择

A 首版交付入口 `python3 scripts/evaluation.py run/resume/report`；本轮 B 已补 `judge/compare/episode` 和分层指标。A 的历史无评分报告仍按原 schema 读取，不回填 B 分数。完整运行说明见 [Evaluation CLI](../scripts/evaluation.md)。

CLI 通过普通鉴权 HTTP task/config/Trace 接口工作，不导入执行器内部方法。连接地址和凭据从环境读取，凭据不进入命令行、运行文件、错误日志或报告。生产执行默认仍由任务入口的预算与 owner 规则控制。

每次运行写入显式指定的全新私有目录；已有目录不覆盖，`resume` 才能继续同一运行。目录至少包含：

```text
manifest.json          # 不可变计划、样本及内容哈希
journal.jsonl          # 追加式、可恢复的运行事件
artifacts/             # 按 case/任务保存的脱敏 Trace/结果证据及哈希
report.json            # 派生机器可读报告
report.md              # 派生可读报告
```

本地 journal 是评测协调记录，不是 task 执行事实源。manifest 写入采用临时文件、原子重命名和必要的落盘；发送网络请求前，对应提交意图必须持久化。journal 每行有单调序号，写入 flush/fsync；读取时允许忽略崩溃形成的不完整末行，但中间损坏必须报告，不静默拼接。单个运行目录只允许一个 CLI 写者，使用本地排他锁；report 可重复生成。

### 4.2 不可变运行清单

manifest 使用 `schemaVersion=agent-eval-run-v1`，最小内容如下：

| 维度 | 必须记录 |
| --- | --- |
| 运行身份 | evalRunId、创建时间、执行 owner 的非秘密标识、suiteMode、CLI 代码/构建标识 |
| 计划全集 | 每条 caseId、trialIndex、原始输入、预期结果/所需判定项；先登记全部样本 |
| 配置选择 | Agent ID、显式 configVersionId/configHash；评测不得默认追踪“最新草稿” |
| 数据集 | datasetId/version/contentHash；固定 case 集及标签版本 |
| 判定 | ruleSetVersion/hash、rubricVersion/hash、指标 schema/version；缺失人工判定不能默认通过 |
| 材料 | 业务 fixture 与语料 manifest 的版本、文件 hash、初始化方式 |
| 环境预期 | 构建身份、模型/provider 配置身份、RAG/工具预期、并发/顺序/随机设置 |
| 预算与观察 | 每个 task 预算、总计划上限、有限观察时限、最大网络核对次数 |
| 提交身份 | 每个 case execution 唯一且预先生成的 clientRequestId 与完整请求内容 |

运行身份与内容哈希不依赖用户可修改的显示名称。变更样本、配置、材料、规则或预期条件必须创建新 evalRunId，不能原地修改 manifest 后保留旧分数。

首版默认每个 case 一个 trial、并发 1；支持显式预先声明重复次数，不能失败后临时增加成功样本并丢掉旧结果。不同 run/trial 使用不同 clientRequestId；同一个 case execution 在响应未知时只复用原 key。

### 4.3 关联模型与状态

逻辑关系冻结为：

```text
evalRunId
  └─ caseExecutionId = (caseId, trialIndex)
       ├─ 原始提交意图 + clientRequestId
       ├─ taskId（任务创建成功时）
       └─ admissionError / submissionUnknown（尚无 taskId 时）
```

记录协调状态，不能拿任务状态替代：

| 状态 | 含义与后续动作 |
| --- | --- |
| `PLANNED` | 已登记、尚未提交 |
| `SUBMITTING` | 完整原请求已落盘，网络提交可能尚未确认 |
| `SUBMISSION_UNKNOWN` | 响应未知；不宣称任务不存在，只核对同一原请求 |
| `ADMISSION_REJECTED` | 收到明确、可归属本 case 的准入拒绝响应，无 taskId |
| `TASK_LINKED` | 已关联原 task，后续仅观察同一 task |
| `OBSERVATION_INCOMPLETE` | 观察时限耗尽/服务不可用；并不改变 task.status |
| `TASK_TERMINAL` | 已取得持久 task 终态及需要的证据 |

评测执行完成、任务终态和指标是否已判定是不同维度。CLI 观察超时不得伪造 `TASK_TIMED_OUT`，也不得默认取消任务；服务端 deadline 仍由原任务负责。

`run` 只执行预先登记的计划。`resume` 校验 manifest 哈希与运行锁，核对未知提交、继续观察已关联 task，并可提交原计划中尚未发送的 case；它不是任务断点续跑。对于 `SUBMITTING/SUBMISSION_UNKNOWN`，使用完全相同的请求/key 调用正常幂等入口核对；若原请求确实未被创建，这只创建其第一次执行。最多 3 次网络核对后仍未知则保留该状态，禁止换 key。

已经关联且失败/取消/超时的 task 不重跑。已经明确 `ADMISSION_REJECTED` 的 case 不因环境后来修好而在原 run 重试；重新实验建立新 run。对不确定的 5xx/断连不能直接判定准入拒绝，应按响应语义分类为提交未知。

### 4.4 实际执行证据不能只抄 manifest

task 创建后读取 Task/Trace，记录真正的版本关联、effectiveConfigHash、executionSnapshot、终态/原因、usage 完整性及实际调用模型信息。manifest 是预期条件，实际证据不同就记录漂移；不得把希望使用的配置写成实际已使用。

至少采集 applicationRevision，并关联可验证的 Git SHA + clean/dirty 信息或不可变构建/镜像 digest。单独的 `development`、分支名、镜像 tag 或手填显示标签不足以构成严格构建身份；可以运行和报告，但比较时列出缺失依据。

保留全部 case，包括无 taskId 的准入失败、观察未完成、v0.2 中断收尾、正常失败和最终成功。不存在“从成功 task 列表反推本轮样本总数”的实现。

总评测预算只按预先声明的上限管理。发现足够证据表明已不能继续安全执行时停止新增提交，保留剩余 `PLANNED` 并标记运行未完成；未知用量不是剩余预算充足的证据。固定阈值与退出原因写入报告，不能静默少跑后缩小分母。

### 4.5 A 验收矩阵

| ID | 场景 | 必须成立 |
| --- | --- | --- |
| A01 | 发布配置后修改 prompt/预算/五项覆盖/绑定 | 旧版本不变；新任务按所选版本，旧 task 快照不变 |
| A02 | 同配置版本、部署默认改变 | 实际快照/hash 差异可见；不能只凭版本 ID 判为相同执行 |
| A03 | 配置草稿与绑定并发更新/发布/创建 task | 捕获一致的已提交视图，无跨读取时点拼接；唯一约束防重复内容版本 |
| A04 | 版本/Agent 跨 owner、Agent 停用、知识不 READY、工具不合法 | 不越权、不静默替换、不因旧版本绕过当前安全准入 |
| A05 | 历史 v1/v2 task 与旧式幂等请求 | 缺失字段保持缺失；原 fingerprint 与原 task 不重写 |
| A06 | 同 key 换显式版本、改变请求形态、原始输入空格变化 | 明确 409；原请求确认不受后续草稿改变影响 |
| A07 | 发布/任务创建应答丢失、并发重复提交 | 版本内容去重；同 case 只有一个 task、一次执行 |
| A08 | 成功、准入失败无 taskId、进程中断三个样本 | manifest 全部保留，逐例有关联/原因，不仅列成功任务 |
| A09 | CLI 在提交意图落盘后/POST 后/写 taskId 前退出并 resume | 只用原请求核对，不换 key；已终态任务不重跑 |
| A10 | 观察超时、journal 尾行不完整、文件中间损坏、两个 CLI 同目录 | 不伪造 task 超时；有限恢复或明确拒绝；无双写 |
| A11 | applicationRevision 为 development 且无其他构建证据 | 可记录，但不能冒充严格版本身份 |
| A12 | 哈希 golden vectors、标签修改、无序绑定重排与实际 prompt 差异 | 规范化跨端一致；无关标签不影响，有意义内容变化可识别 |
| A13 | 运行文件含秘密的输入/异常夹具、越权 Trace 查询 | 凭据不落文件；owner 规则不绕过；敏感内容安全处理 |

A 可用受控 suite 证明工程关联，不要求此时给出回答质量分数或真实模型质量提升结论。

## 5. V0.3-B：评测样本与判定规则

### 5.1 数据集结构与首版规模

创建有版本的 `eval/` 文本材料，首版 `payment-diagnosis-v1` 至少 12 条有明确预期的业务案例。它是小规模工程回归基线，不是行业 benchmark。覆盖正常诊断、缺少订单号、订单不存在、证据不足、支付结果未知、知识与工具证据不一致等有区别的情况。

每例至少含 caseId、原始输入、预期 task 状态/行为、需要的工具集合/可选顺序、引用与检索标注（适用时）、答案必需事实/禁止断言、质量 rubric 引用。必要输入缺失时可以预期 FINISH 后澄清，不能逼模型编造查询参数。

确定性故障注入、非法协议、取消/超时等另用 `suiteMode=CONTROLLED_CONTRACT`；真实模型业务评测使用 `REAL_PROVIDER`。两类 suite 不汇总成同一个“真实模型成功率/回答质量”。固定数据缺少标注时标记未评估，不批量自动生成参考答案后当成人工事实。

一条样本可以预期任务失败/拒绝。任务 `FAILED` 不一定表示测试失败；反之 `COMPLETED` 不一定表示预期行为或答案正确。若预期准入拒绝，使用明确的 `expectedAdmissionError`，不要求虚构 taskId。

### 5.2 固定材料不等于只记 generation

业务 fixture、源知识文件、chunk 策略、embedding profile/维度、索引构建参数、工具实现和初始化脚本须可定位并有内容哈希。验收只能向明确的 disposable/专用评测库初始化，不允许 reset 用户开发或生产数据。

保存 `vectorGeneration` 只能指认任务当时选中的代次，不能保证代次仍可重建。manifest 必须保存材料位置、bytes/contentHash、初始化方法以及本轮 `documentId/generation/chunkId` 与稳定 evidenceKey 的映射；严禁只有不可访问的本地路径或已经删除的语料代次。

最小受控比较优先在同一固定语料代次与固定业务数据上执行两组配置，不在两组之间改数据。跨重建数据库时，物理 ID/generation 可以不同，但只有在源文件、分块、embedding/索引配置和 evidenceKey 映射可核对等价时才可作为相同控制材料；缺映射则 NOT_COMPARABLE，不能简单忽略 generation。

发现共享评测业务数据/语料在运行中变化，应停止新增提交并记录 `ENVIRONMENT_DRIFT`。已完成样本仍保留，整轮的严格比较资格失效；不能事后用最新材料补写旧 manifest。

## 6. B 指标：定义、分母与未评估

每个指标项保存 `metricVersion`、value（可为 null）、`PASS/FAIL/NOT_EVALUATED/NOT_APPLICABLE`、reason、证据引用和需要的判定来源。`NOT_EVALUATED` 不等于失败，也绝不等于通过；`NOT_APPLICABLE` 必须由样本/rubric 的适用性规则支持。

### 6.1 执行与预期行为

| 指标 | 冻结定义 |
| --- | --- |
| 实际任务分布 | 按原 task.status 统计；无 task 的样本单列准入/提交状态 |
| 预期行为匹配 | 比较样本声明的准入错误或 task 状态/原因、工具要求与必要停止/澄清行为 |
| 工具集合 | 默认 EXACT 集合；可显式 SUBSET；读取真实调用日志，不把模型提出的意图当作 handler 已执行 |
| 工具顺序 | 仅在样本声明时检查；按持久 step/调用顺序，不能依赖事件到达顺序 |
| 引用白名单 | 引用格式/ID 均存在于本 task 的合法 RAG hit 集；不代表引用支持结论 |
| 答案存在性 | 需要答案的样本检查权威 finalAnswer；要求拒绝且不应有答案的样本按预期反向判断 |

报告分母固定从 manifest 的 `N_planned` 出发，逐项列出提交、准入失败、关联、终态、未完成和被评分数量。`completedTaskRate = COMPLETED / N_planned` 明确只是运行结果比例，预期拒绝案例也可能拉低它，不命名为“质量成功率”。

`expectedBehaviorPassRate = 预期行为通过数 / N_planned`；尚未评估项保留原状态与覆盖率，不伪装成已判定失败。运行未完成时该比例只能作为进度信息，不能发布最终比较结论。

### 6.2 检索指标

首版只要求 Hit@K 和 MRR@K，不同时引入 reranker 或复杂评价库。eligible 样本必须有非空、经审核的相关 evidenceKey 集，K 与检索配置写入运行记录。

```text
Hit@K(case) = 前 K 个有效返回项中有相关证据 ? 1 : 0
MRR@K(case) = 首个相关证据的名次倒数；无命中为 0
```

使用任务实际有效命中顺序和稳定证据映射，不把 stale/owner 不匹配/被丢弃候选当命中。成功检索返回空集得 0；已记录的检索执行失败单列执行错误，并在端到端检索指标中记 0，报告不得把它解释成纯排序相关性问题。

任务未创建、未进入检索，或 Trace/映射缺失时，不伪造排名，记 NOT_EVALUATED 并单列原因。报告同时给 `N_relevanceAnnotated/N_retrievalScored/N_retrievalFailed/N_notEvaluated`；平均值分母为实际可评分的标注样本，比较时要求相同 eligible 集与完整评分覆盖，不能通过少评失败样本抬高均值。

没有相关性标注的样本不参与 Hit/MRR，指标为 null/NOT_EVALUATED；零分与缺失必须不同。

### 6.3 回答质量与人工判定

首版采用确定性规则 + 版本化人工 rubric，不引入自动 LLM judge。事实正确性、证据支持关系、处理建议合理性与不确定性表达分别判定；人工记录包含 case/task、rubric 版本、判定人标识、判定时间、结论和理由。

必须包含以下反例：

- 工具成功返回“支付结果未知”，答案却写“确认没有扣款”：工具执行指标可能通过，回答质量 FAIL。
- 引用 ID 合法，但引用片段不支持答案中的退款期限：白名单检查通过，证据支持性 FAIL。
- 缺少订单号，模型不猜测并说明需要补充：按样本预期可通过，不能因为没有调用工具就算失败。
- 预期非法参数被拒绝，任务按预期 FAILED：行为测试通过；不要求答案的质量项为 NOT_APPLICABLE。

需要答案而没有权威答案时，答案可用性 FAIL（MISSING_REQUIRED_ANSWER），不能因为缺少正文就从总报告消失。对正文尚未人工判断的事实正确性记录 NOT_EVALUATED，不自动推断通过。历史用词规则、引用合法或字数符合均不能替代语义判断。

人工修订采用追加的判定 revision，保留旧记录；最终报告记录所用 revision/hash。修订 rubric 或规则应生成新的报告判定版本，不能静默覆盖旧分数。

`qualityPassRate = PASS / (PASS + FAIL)`，分母为适用且已判定的样本；同时报告 `qualityCoverage = (PASS + FAIL) / N_qualityApplicable`。零分母时 value=null；覆盖率不足时不得给出无保留的整体质量结论，严格比较要求适用样本全部有判定。

### 6.4 用量与性能

保留 input/output/total tokens、调用次数与延迟，区分 EXACT/ESTIMATED/UNKNOWN，并继承 V0.2 的记录完整性。恢复任务的 `completedAt-startedAt` 包含停机间隔，不当作真实执行延迟；未确认总用量不参与精确成本节省百分比。

首版以原始 tokens 和已观测 latency 为主，不引入会变动的货币价格模型。缺失或估算用量分别汇总并报告覆盖率；不得把缺失填 0 后计算“更便宜”。没有足够样本时不夸大分位数或吞吐结论。

## 7. 比较条件与结论门禁

`compare` 只比较调用者明确给出的两份已有报告，不搜索配置、不执行新任务、不自动挑最高分。

### 7.1 显式声明允许变化的变量

比较清单必须声明具体 `changedPaths`（例如 systemPrompt 或某一个模型参数），其余必要条件保持一致。不能用根路径、通配符或“全部配置”绕过控制检查；版本 ID/hash 自身的变化是身份信息，不替代真实内容差异说明。

至少核对：样本/标签及 trial 计划、ruleSet/rubric/metric 版本、业务数据、语料及 evidence 映射、工具实现/schema、embedding/索引/检索设置、实际模型与有效参数、runtime/policy、构建身份，以及并发/顺序和资源限制。目标就是某一项时，该项允许变化，但所有实际变化仍要列出。

同 configVersion 但有效值不同不能被漏检；不同 configVersion 但只有显示身份不同不应自动解释为模型改进。校验以实际快照、实际材料和构建证据为准，不只比较 manifest 的声明。

### 7.2 比较状态与缺失信息

报告包含 `comparability=COMPARABLE|NOT_COMPARABLE`、`missingConditions[]`、`unexpectedDifferences[]`、`limitations[]`。

以下情况必须 NOT_COMPARABLE：必要版本/材料无法验证、只有 development 且无构建身份、出现未声明配置差异/环境漂移、不同 eligible 样本集、计划未完成、严格比较所需判定覆盖不足、关键 Trace 被删除或截断且无法评分。

NOT_COMPARABLE 仍输出两侧原始逐例结果、已观测指标和缺失原因；不输出归因性的提升/退步百分比、胜负标签或“新版本更好”的自动结论。不能为了获得一个分数自动填补历史默认、排除失败案例或降低判定要求。

COMPARABLE 只说明本地记录的比较条件满足契约，可给逐例配对差异与描述性指标差异；不等于确定性重放或统计显著。远端 provider 未公开内部模型修订时，记录别名/实际返回模型和该限制，不声称控制了不可观测的权重变更；若所声明比较必须排除此变化，而无法提供固定模型身份，仍应 NOT_COMPARABLE。

### 7.3 质量提升的证据边界

第一次完整基线不生成“提升”结论。单次分数更高最多报告“在本数据集、本轮观测中更高”；不能写“稳定提高”或因果归因。

需要更强结论时另行设计固定配对数据上的重复试验、预先声明的样本/统计方法、人工盲评或一致性检查，保留所有失败与变异。B 不自动进行显著性检验，也不把增加输出上限、引用数量或工具成功次数当作质量提升代理。

## 8. Episode：从 Trace 导出，不新建执行事实

B 冻结一个只读接口 `GET /api/v1/tasks/{taskId}/episode`，CLI `episode` 子命令负责保存 JSON；首版不增加第二个 export HTTP 路径。接口沿用 JWT/owner 与响应 envelope。

仅对终态 task 导出；非终态返回 `409 / TASK_NOT_TERMINAL`，不可见资源按既有 404。通过一致的只读数据库视图聚合 task、原始实际 snapshot、配置身份、steps、LLM/RAG/tool 记录、events、预算/完整性、权威答案/引用和已有恢复信息，不查询今天的 Agent 来补历史。

沿用 Harness 的 `schemaVersion=agent-episode-v1` 思路，增加明确的 `sourceTaskId/sourceTraceHash/exportedAt/completeness`。sourceTraceHash 对规范化的源数据投影计算，排除 exportedAt 等导出时间字段；同一稳定源事实重复导出应得到相同 hash。质量评分仍属于报告，不反向写入 task。

导出与评测取证遵守既有脱敏、正文容量及 owner 限制；不能导出供应商凭据、隐藏思考、未脱敏请求或其他用户的文档。分页/截断不能伪装为完整 Trace。内容超出冻结的导出容量时，明确 `422 / EPISODE_EXPORT_LIMIT_EXCEEDED`，或按后续独立分页契约扩展；本片不默默截断后计算完整哈希/质量分数。B 冻结最终 JSON UTF-8 4 MiB、每类记录 10000 条；加载前另以 PostgreSQL 源行 JSON UTF-8 总量 4 MiB 作保守准入（含行元数据，脱敏后更小也不绕过源容量）。任何容量超限均返回上述 422。

中断 task 的 Episode 必须保留“本地记录已收尾但执行/用量完整性未确认”的区别。Trace 已被 retention 删除时，只能展示真实缺失/可用的历史导出，不能从当前业务数据重新拼出假的旧证据。评测应在取证后保存带 hash 的脱敏证据包；这是导出副本，不是第二套 task 状态源。

## 9. V0.3-B 验收矩阵

| ID | 场景 | 必须成立 |
| --- | --- | --- |
| B01 | 至少 12 条固定业务样本与受控故障 suite | 有标签/rubric 和材料 hash；两类证据不混为真实质量 |
| B02 | 工具成功但答案断言未扣款、引用合法但不支持结论 | 分层指标能够给出执行通过/质量失败 |
| B03 | 预期失败、预期准入拒绝、缺输入正确澄清 | 不以 task COMPLETED 作为统一通过标准 |
| B04 | 空检索、相关项位于第 1/第 K/第 K+1 位、检索执行失败 | Hit/MRR 值及失败分类正确，无 off-by-one |
| B05 | 未标注、未人工评、未创建、观察未完成与零分母 | 缺失不填 0/通过；coverage 与 planned 总数正确 |
| B06 | config ID 相同但部署默认变化；不同版本实际仅目标 prompt 变化 | 前者识别漂移；后者按声明的具体变量可比较 |
| B07 | dataset/rubric/语料/工具/构建任一未声明变化或缺失 | NOT_COMPARABLE，有原因，无自动提升结论 |
| B08 | 只保留 generation 而材料丢失；另一例材料重建且映射完整 | 前者不可比；后者能核对内容等价，不靠物理 ID 猜测 |
| B09 | 一侧少了失败样本、删去未判定样本或只展示成功 task | manifest 对账发现缺失，阻断误导性比较 |
| B10 | 中断 task 含部分已知 usage、恢复 completedAt 很晚 | 用量不归零、不假装精确；停机时间不当执行延迟 |
| B11 | 同 task 重复 Episode 导出、越权、非终态、超容量、retention 缺失 | 哈希稳定或明确差异；权限与缺失准确；无执行副作用 |
| B12 | 修改人工判断/rubric 后重出报告 | 判定 revision/hash 可追溯，旧分数不静默覆盖 |
| B13 | CLI report/compare/episode 在网关调用计数监测下运行 | 零新增模型/工具请求；只能读取与聚合 |
| B14 | 单轮分数较高、样本量小或 provider 内部版本不可观测 | 不写稳定提升/因果/显著性结论，限制明确 |
| B15 | 完整 REAL_PROVIDER 业务基线，保留全部成功与失败 | 至少 12 条计划都有终局协调记录；适用质量项完成判定并保留证据，实际分数高低不伪造 |

B15 中服务故障导致某些样本无 task 时，仍作为本轮失败事实保留；不通过重跑成功后替换原记录。修复后建立新 run。某一轮有未完成提交/观察则如实标为未完成，不能充当完整基线。

## 10. 交付与验收证据

A 交付配置版本表/关联迁移、API 与正常任务路径改造、哈希测试、CLI 运行目录协议及受控关联报告。B 交付固定样本/材料与初始化脚本、版本化规则与 rubric、机器/可读报告、比较检查器和动态 Episode 取证。

至少运行受影响 Java/真实 PostgreSQL 迁移与 owner/幂等测试、CLI 单元/文件恢复测试、前端兼容测试和构建、正常任务与历史快照回归。任务创建/执行路径修改须补跑 V47 真实成功主路径；保留 V48 失败与观察恢复回归。缺少真实 provider/环境时标注未执行，不把本地夹具当作真实业务基线。

报告与证据必须注明代码 SHA/构建、migration、样本/材料/规则版本、所选与实际配置、各 case execution 到 task 或准入错误的关联、planned/评估分母、完整性和比较资格。验收文件不得提交真实凭据、个人业务数据、隐藏思考或仅作者电脑可访问的临时路径。

| 里程碑 | 完成门槛 | 当前状态 |
| --- | --- | --- |
| V0.3-A | A01–A13；旧任务冻结、无样本漏记、无重复执行、历史兼容 | A01–A13 受控工程验收通过；V47 真实回归 BLOCKED |
| V0.3-B | B01–B15；指标分层、材料可核对、比较门禁及真实基线证据 | B01–B14 工程验证通过；12 例真实任务终态完整，B15 缺人工判定，未完成 |

没有已知好结果不是修改标签或删除失败样本的理由。该版本验收证明评测系统如实工作，不以虚构“相较 v0.1 提升 X%”作为完成条件。


### 10.1 本轮交付与身份边界（2026-09-12）

施工开始时 HEAD 与 V0.2-B 交付 `b875bde` 一致，无额外提交差异。先同步 Engine/Data/API/Frontend/Harness/Project Spec/Roadmap 与索引投影，再编写代码。既有 `backend/http/user-auth.http`、`backend/src/main/resources/application-dev.yml` 本地修改保留；V1–V22 migration 未回改，仅新增 [V23](../backend/src/main/resources/db/migration/V23__create_agent_config_version.sql)。本轮可移植验收摘要记录在 [V0.3-A evidence](evidence/V0.3-A-20260912.json)，原始失败和修复后结果分别保留，不把临时目录路径当作可共享证据。

配置版本由 `AgentConfigVersionTransactions/Service/Mapper/Controller` 实现。发布与普通任务捕获使用 REPEATABLE_READ 和同一 Agent 行锁，草稿及绑定处于一致已提交视图；并发序列化失败只在事务外有限重试数据库读写，不包围模型或工具调用。配置保存原始 nullable 覆盖值，以及按数值 ID 规范化排列但保留 priority/enabled 的绑定集合。V23 提供内容唯一约束、拒绝 UPDATE 的 trigger 和 task 到 `(version, agent, owner, configHash)` 的复合外键；没有修改/删除版本 API。

版本 DTO 为 `{configVersionId, agentId, schemaVersion, hashAlgorithmVersion, configHash, config, createdAt}`。Task/Trace 通过可选 `configuration={configVersionId, configHash, effectiveConfigHash, hashAlgorithmVersion}` 暴露同一持久关联；省略/null 版本仍可创建普通任务，旧 UI 无需先发布。旧 v1/v2 snapshot、旧省略式请求指纹及历史缺失配置身份保持原样；显式版本使用独立指纹域，原幂等确认先于当前配置解析与 Agent/依赖准入；V0.2 进程准入门禁仍按旧顺序首先执行。

[ConfigCanonicalJson](../backend/src/main/java/com/agentflow/agent/configversion/ConfigCanonicalJson.java) 和 CLI 共用 [golden vectors](../scripts/fixtures/config-canonical-json-v1-vectors.json)。对象按 Unicode scalar 排序，数字使用十进制等值表示，字符串不 trim/不 Unicode 归一化；实际 hash 排除 agentId/status、executionSettings.sources 和旧派生 tools[*].inputSchemaHash。完整 inputSchema 仍按新算法参与 hash；旧 inputSchemaHash 原样保留于快照并继续服务工具 hard validation。tool.name/description 会进入实际 prompt，仍参与实际 hash；不以排除显示标签之名遗漏执行内容。

CLI 已实现完整计划/原请求/key 先落盘、单写者锁、追加 journal、有限未知提交核对、Task/Trace 读回和无评分报告。先允许只读 owner/版本 hash 预检，空 journal 先创建，再原子发布完整 manifest；任何 task POST 均晚于计划与提交意图 fsync。未知提交的核对次数在网络前落盘，全部 resume 累计最多 3 次；核对中的 401/404/409 不能证明首次未创建，保留未知。已关联 task 只观察，明确拒绝不重试，剩余 PLANNED 与所有失败留在原分母。原输入含可识别秘密时在写运行文件/提交前拒绝，Trace/异常再脱敏，秘密 JSON key 同样处理。

实际配置、调用模型、usage 与中断原因来自 Task/Trace。严格服务端构建身份目前仍缺少可验证 clean/dirty 或不可变镜像关联；CLI 不把自身 Git 或 `applicationRevision=development` 当作服务端证明。非 EXACT 用量、未确认提交/观察或环境漂移会停止新增提交。A 的 `N_scored=0`、`qualityEvaluation=NOT_EVALUATED`，不宣称回答质量提升。

已保存可直接阅读的 [三例受控关联报告](evidence/cli-controlled-run-20260912/README.md)，含 [report.json](evidence/cli-controlled-run-20260912/report.json)、[report.md](evidence/cli-controlled-run-20260912/report.md)、完整 manifest/journal 与脱敏 artifacts。计划 3 例，关联 2 例、明确拒绝 1 例、未完成 0、评分 0；两次 resume 新增 POST 为 0。这里的中断状态是受控 HTTP fixture 返回值，不能冒充该报告实际中断 Java 进程或真实 PostgreSQL/provider 证据。

### 10.2 A01–A13 证据对应

| 验收项 | 本轮证据与边界 |
| --- | --- |
| A01 | 新配置 PostgreSQL 测试：prompt、预算、五项覆盖、两类绑定冻结；选择旧版本及原 task 快照不变 |
| A02 | 新配置 PostgreSQL 测试：同版本原始 null 不变，部署默认改变后实际快照/hash 不同 |
| A03 | 新配置 PostgreSQL 测试：并发草稿/绑定事务与发布阻塞、一致已提交捕获及内容去重 |
| A04 | 新配置 PostgreSQL/API 测试：跨 owner/Agent、禁用 Agent、非 READY 知识和非法工具均拒绝 |
| A05 | 新配置 PostgreSQL 测试与旧任务回归：历史 v1/v2 身份缺失、旧指纹原字节及原 task 保留 |
| A06 | 新配置 PostgreSQL 测试：同 key 变显式版本/请求形态/原始空白返回 409 |
| A07 | 新配置 PostgreSQL 并发/丢应答测试：一版本、一 task、一次 dispatch；CLI 原请求/key 核对测试 |
| A08 | CLI 受控 HTTP suite：成功、无 task 准入拒绝和中断样本均保留；真实中断事实另由 V0.2-A/B 回归证明，不把 loopback task fixture 写成真实后端 E2E |
| A09 | CLI 独立子进程 SIGKILL：意图落盘后、POST 后 taskId 落盘前恢复；跨 resume 核对上限、已关联终态不重跑 |
| A10 | CLI 文件/进程测试：观察到期不伪造 task 超时，尾部恢复/中间损坏拒绝和运行目录单写者锁 |
| A11 | CLI 读取实际 configuration/model calls；缺服务端严格构建证据明确 missing，未提升 development 为身份 |
| A12 | Java/CLI 共用向量，含键/数字/中文/换行/空白/null/绑定；标签不影响，priority 与实际 prompt 差异保留，旧派生 schema hash 不制造等值差异 |
| A13 | PostgreSQL owner/复合 FK/Trace 隔离及秘密发布拒绝；CLI 秘密输入/JSON key/异常/Trace 脱敏、越权读取保持未完成 |

以上均为工程受控验收。CLI 受控 HTTP/文件证据、真实 PostgreSQL 事务/HTTP API 证据与真实外部服务证据分开记录；A 不包含 B 的正式材料、质量判定或 Episode。

### 10.3 已执行命令与结果

Java 使用 JDK 21；Mockito 测试使用当前 Maven classpath 的 `mockito-core` javaagent。独立 PostgreSQL 脚本创建全新临时 PG18 cluster，各测试类使用独立数据库/JVM 锁，不连接开发库、不复用旧库。

```sh
# 默认 Java 测试；MOCKITO_AGENT 指向当前 Maven classpath 的 mockito-core jar
JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn -q -f backend/pom.xml "-DargLine=-javaagent:$MOCKITO_AGENT" test
bash scripts/v03a-postgres-acceptance.sh
# 有失败时仅复验明确选择的类；每次仍建立全新临时 PG18
bash scripts/v03a-postgres-acceptance.sh --class V03AConfigVersionPostgresIntegrationTest --class AgentExecutionTracePostgresIntegrationTest
python3 -m unittest discover -s scripts -p 'test_evaluation.py' -v
python3 scripts/evaluation-controlled-acceptance.py --output out/cli-controlled-association-new
npm --prefix frontend test
npm --prefix frontend run build
bash scripts/v02a-restart-acceptance.sh
bash scripts/v02b-interruption-acceptance.sh
bash scripts/v48-failure-recovery-acceptance.sh
bash scripts/v47-real-provider-acceptance.sh --preflight-only
```

V0.2-A/B 本轮使用 `--compiled-classpath` 复用已明确完成的当前 `test-compile dependency:build-classpath`，未跳过其进程/数据库/浏览器验收。V48 重新构建当前代码，包含 effective hash 的旧派生字段排除修正。

| 验证 | 结果 |
| --- | --- |
| 默认 Java suite | 864 报告条目：789 通过、75 个真实 PG opt-in 条目默认跳过；0 failure / 0 error |
| 真实 PG18 九类测试 | 最终 **91/91 通过、0 skip**：新配置 10、Trace 10、原六类 60、KnowledgeReadiness 11；各类最终结果来自 4 次独立运行，原失败另保留 |
| Java canonical focused | 4 tests 通过，含等值数字/来源与旧派生 schema hash 边界；已包含于默认 Java suite |
| CLI 受控 HTTP/文件/子进程 | 19/19 通过、0 skip；含真实 SIGKILL/fsync/flock 与 loopback HTTP，py_compile 通过 |
| 前端 Vitest / 构建 | 10 文件、100 tests 通过；vue-tsc 与 Vite build 通过 |
| V0.2-A | A01–A17 **17/17** 通过，含真实 JVM kill/restart、cold cutover 和浏览器观察 |
| V0.2-B | B01–B10 **10/10** 通过，含 B09 SIGKILL/waitpid/restart |
| V48 | **22/22** 浏览器通过；803 逐例 + 3 全局 PostgreSQL checks 通过，fullMatrixPassed=true，0 自动执行/Playwright 重试 |
| V47 真实成功回归 | **BLOCKED / 未执行成功链路**：host 预检缺 DASHSCOPE_API_KEY，chatModels 不可达；不是受控验收失败，也不是通过 |

默认 suite 的 75 个 PG opt-in 跳过条目按方法/容器计数；启用真实数据库后参数化测试展开为 91 个执行 case（KnowledgeReadiness 默认 6 个跳过方法实际展开 11 case）。二者不能机械相减判断覆盖；九类均已在独立真实 PG 中执行并最终通过。

### 10.4 失败、修复与未执行项

1. 初次编译暴露旧测试构造参数与新增服务依赖不匹配，更新受影响夹具后重新编译/测试。
2. 第一次真实 PG 运行中，新配置夹具重复 storage_object_key 造成 10 errors；旧 Trace migration 数量仍预期 22 导致 1 failure；修正夹具唯一身份及 V23 断言。wrapper 请求的 Surefire 目录参数未生效，错误统计为零测试；已改为清理/归档确切类 XML/TXT。原运行保持 FAILED，另补采并逐项核对原数据库/锁属性的 XML 证据，未覆盖原失败记录。
3. 第二次新配置 PG 测试 9/10，发布非法 body 返回 COMMON_REQUEST_BODY_INVALID 与本契约 COMMON_PARAM_INVALID 不一致；新增该配置版本 controller 的局部错误投影，第三次 10/10 通过。其余类以各自最后实际结果记账，没有把未执行类默认为通过。
4. 默认 Java 首次在 sandbox 中有 15 个 HTTP socket bind 权限 errors；host 上完整重跑后 0 failure/error。CLI 初次 sandbox 有 16 个 loopback bind setup errors，host 上重新运行；这些环境失败保留，不计为业务能力证据。
5. CLI 读审和受控夹具暴露过未知提交后鉴权错误误判拒绝、秘密 JSON key/嵌入 JSON 字符串脱敏及 journal framing 边界；host 首轮 JSON apiKey 引号检出不足造成 1 failure，修复后 17/17 通过；再补 expected snapshot 子集和裸 CR 中间损坏拒绝回归，最终 19/19 通过，不以早期通过数替代最终结果。
6. 前端仅既有 Vue Router 未匹配测试路由 warning，构建无失败。V47 首次 sandbox 预检的端口/网络限制与 host 预检分开；host 最终仍因凭据及 chatModels 缺失 BLOCKED。未跑真实模型/Qdrant 成功回归，不宣称真实服务验收完成。

V0.3-B 未施工；compare/episode、正式评分与固定质量基线、Evaluation UI/数据库平台均未纳入本轮。A 的可恢复文件记账与 V0.2 中断收尾通过，不等于任务自动续跑、供应商结果核对或真实回答质量提高。

### 10.5 用户手动验证与交付确认（2026-09-12）

用户在本轮明确反馈“我手动验证通过了，提交推送改动”，据此记录手动验证通过并授权提交推送。该结果来源为用户确认，未附具体 taskId、Trace 或逐项检查清单；不将其改写为本助手重新执行了 V47 自动验收。第 10.3/10.4 节保留此前自动预检 BLOCKED 的历史记录。

后续只读检查已确认：智谱和 DashScope 凭据存在于 IDE 的运行配置，此前未传入验收子进程；后端/V47 读取 OPENAI_API_KEY，IDE 使用 ZHIPU_API_KEY，当前开发地址和模型另有本地配置。此前“缺凭据”指该次验收进程未读到，并不表示用户没有配置。交付不包含 IDE 凭据文件，也保留既有认证示例和开发配置修改。

## 11. V0.3-B 施工与验收记录（2026-09-12）

### 11.1 起点、规范与环境

本轮 HEAD 与 fetch 后 origin/main 均为 `3aa5ac62a4b99d60613c3589c63b5ac3024bd861`。先同步 Harness、Engine、Data、Backend API、Frontend、Roadmap 和索引投影，再并行施工 CLI、Episode 与固定材料；不回改 V1–V23，无 Evaluation/Episode 新表。保留既有 `backend/http/user-auth.http` 与 `backend/src/main/resources/application-dev.yml` 修改。

IDE 的 `AgentFlowApplication` 含独立 ZHIPU/DashScope 凭据，当前开发配置为本地 Gemma。新增 [安全环境启动器](../scripts/evaluation-with-ide-env.py) 仅从 IDE 读取所需两个凭据，在子进程内映射 ZHIPU_API_KEY→OPENAI_API_KEY，不导入开发数据库/JWT 密钥；独立验收 profile 为 `https://open.bigmodel.cn/api/paas/v4` / `glm-5.2`、DashScope `text-embedding-v4` / 1024 维。出现不同已有 OPENAI key/地址/模型则拒绝冲突，源码、报告和数据库均不保存凭据。

首轮无付费预检受到沙箱网络、端口和浏览器权限限制，记录 BLOCKED；具备所需权限后独立新预检为 PREFLIGHT_READY，GET /models 列出指定模型且 Qdrant 可达。READY 仅表示执行环境就绪，不是业务基线通过。

### 11.2 实现与验收状态

[验收汇总](evidence/v03b-20260912/acceptance.json) 保存 B01–B15 矩阵与命令结果；[证据索引](evidence/v03b-20260912/README.md) 链接真实运行包和失败记录。B 工程实现完成，B15 尚缺人工判定，**不宣布 V0.3-B 全验收通过或质量提升**。A 的用户手动验证确认仅针对 A，B 没有用户确认质量的证据。

- 固定材料见 [eval/](../eval/README.md)：12 例、9 个订单、7 条日志、4 份知识文本，版本化 requiredFacts/forbiddenClaims、relevance 标注、rules/rubric 与原始文件 bytes/hash。标注来源为 Codex 对固定材料/当前代码的审查，明确不是用户确认参考答案或人工回答评分。受控故障定义另放 CONTROLLED_CONTRACT。
- 实际材料通过专用库初始化、普通 owner HTTP 入库/分块/向量化，核对源正文与实际 chunk 后才形成 document/generation/chunk→evidenceKey；固定800/120、DashScope text-embedding-v4/1024、Qdrant Cosine。逐例首次提交前及末尾共13次 guard 核对业务、工具、索引、映射和实际 classpath 内容；12例计划先登记，原 key/终态不重跑。
- [CLI](../scripts/evaluation.md) 对实际 Trace 分别计算执行、工具集合/顺序、引用白名单、答案存在性、Hit@K/MRR@K 和四维人工质量；识别实际 SUCCESS 状态及 REJECTED 工具边界。缺失、未执行、缺正文、恢复用量分别记录，所有计划/失败与 coverage 保留。judge 追加 reviewer/time/rubric/reason/revision/hash，报告按内容 hash 归档，不静默覆盖旧判断。
- compare 仅比较明确指定两份报告及具体 changedPaths。重新核对 manifest/计划/材料字节/映射/guard、实际快照/effective hash/模型/构建条目、逐例评分和人工 revision。构建清单需含主类、唯一相对路径、计数和由实际条目重新计算的 digest；本轮593条。条件不足仍返回双方原始报告及 NOT_COMPARABLE，无胜负或归因性提升。
- [Episode](../backend/src/main/java/com/agentflow/agent/trace/TaskEpisodeQueryService.java) 使用 owner-scoped 标量终态检查、容量预检、REQUIRES_NEW/REPEATABLE_READ 只读聚合原 Task/Trace；sourceTraceHash 基于脱敏规范化源，不含导出时间。401/404/409/422、重复稳定 hash、retention 缺口、恢复已知用量/未知完整性均有真实 PG 测试。历史缺失不补造，容量不截断，不查今天 Agent、不写执行事实；无新表/migration。

### 11.3 B01–B15 对应与实际真实结果

| 项目 | 证据与状态 |
| --- | --- |
| B01 | 8项材料测试通过；固定12业务例与独立受控 suite、版本/hash/来源说明齐备 |
| B02–B05 | CLI反例覆盖执行通过但语义失败、预期失败/拒绝/澄清、rank1/K/K+1/空集/检索错误、未标注/缺判定/未创建/未完成/零分母 |
| B06–B09 | 受控 prompt-only 可比；同版本默认漂移、材料/模型/工具/构建差异、缺映射、跨重建等价、丢失败样本/改分数均受门禁约束 |
| B10 | 真实V0.2恢复回归与Episode/CLI部分usage测试；已知用量不归零，恢复停机间隔不记执行延迟，不把EXACT已知子集当精确总成本 |
| B11 | Episode真实PG/JWT HTTP 8项通过，含一致读取期间并发提交、越权/非终态/容量/retention/脱敏 |
| B12 | 追加人工 revision/换rubric/混合未更新判定测试；旧报告仍在 reports/，实际用户判断未补造 |
| B13 | 真实CLI report/compare/episode/重复episode 退出码0/2/0/0；任务12、LLM23、RAG12、工具1前后不变；Episode hash稳定 |
| B14 | 首轮仅描述观测，provider内部修订不可观测明确为限制；无提升/因果/显著性/泛化声明 |
| B15 | **真实执行12/12终态；人工验收未完成**：11份适用答案四维未评、P02澄清行为未人工确认。保留10个实际行为失败，不能宣布完整通过 |

唯一真实 run 为 `927a0319-595f-4c93-86b7-effbb7f66663`，实际 provider=`openai-compatible`，requested/resolved model均为`glm-5.2`。完整 [report.json](evidence/v03b-20260912/real-provider-run/report.json) / [report.md](evidence/v03b-20260912/real-provider-run/report.md)、manifest、journal、全部12份脱敏Task/Trace及材料映射均已复制入仓库，脱离原临时库仍可只读审阅。

| 指标 | 本轮观测 |
| --- | --- |
| N_planned / N_terminal / N_incomplete | 12 / 12 / 0 |
| 实际任务 | COMPLETED 11、FAILED 1；不能称为11例质量通过 |
| 预期行为 | PASS 1、FAIL 10、NOT_EVALUATED 1；pass/planned=1/12，判定coverage=11/12 |
| 检索 | relevanceAnnotated=12、scored=12、failed=0；Hit@5=1、MRR@5=0.8194444444 |
| 人工回答质量 | applicable=11、scored=0、qualityCoverage=0/11、qualityPassRate=null |
| 用量 | 12例EXACT，总39158 tokens；LLM23次、工具1次、RAG12次；无重跑 |
| 严格compare | NOT_COMPARABLE，仅缺人工行为/质量覆盖；实际材料、构建、Trace及guard校验无其他缺口 |

P03 在真实调用前按当前代码固定为订单不存在→单次 order_query 失败、task FAILED/SYSTEM_ERROR/COMMON_NOT_FOUND，故行为PASS、答案质量N/A。P02未给订单号，真实无工具并要求补充，但语义澄清判断仍须人工。P01、P04–P12的实际Trace没有工具调用，答案把输入的`eval_*`当作尚未给出订单号，导致10项工具集合/顺序失败；保留该结果，不根据结果改标签或换提示词重跑。输入标识的可理解性可能影响行为，属于后续新版本材料要调查的问题，不事后改变本轮分母或预期。

四份语料配合K=5使Hit指标区分能力有限，Hit=1不能证明事实正确或回答质量。独立FINAL_GENERATION与真实检索存在，但本轮没有“两工具均成功”的真实样本，不能据此宣称该主路径成功。任务执行路径未修改，本轮未另跑V47单例成功浏览器流程；V48与V0.2浏览器/进程回归另行完成。

历史人工审阅材料为 [HUMAN_REVIEW.md](evidence/v03b-20260912/real-provider-run/HUMAN_REVIEW.md) 和11份 [空白模板](evidence/v03b-20260912/real-provider-run/review-templates/P01.json)。2026-09-21 已关闭本轮逐例 review 待办，不再要求用户填写；模板原样保留 NOT_EVALUATED 与空判定人/时间/理由，没有提交 HUMAN judgment。B15 保持未完成；[AI 预审归档](evidence/v03b-20260912/AI_PRE_REVIEW_ARCHIVE.md) 不计入人工覆盖率。

### 11.4 命令与结果

以下命令在仓库根目录执行。真实服务凭据只由IDE启动器在内存中读取；无凭据值出现在命令、报告或数据库。

```sh
python3 scripts/evaluation-with-ide-env.py --target v47 --preflight-only
python3 scripts/evaluation-with-ide-env.py --target v03b --preflight-only
python3 scripts/evaluation-with-ide-env.py --target v03b
bash scripts/v03a-postgres-acceptance.sh
bash scripts/v03a-postgres-acceptance.sh --class V03BEpisodePostgresIntegrationTest
JAVA_HOME=$(/usr/libexec/java_home -v 21) mvn -q -f backend/pom.xml \
  -DargLine=-javaagent:/Users/xavier/.m2/repository/org/mockito/mockito-core/5.17.0/mockito-core-5.17.0.jar test
python3 -m unittest discover -s scripts -p test_evaluation.py -v
python3 -m unittest discover -s scripts -p test_evaluation_b.py -v
python3 -m unittest discover -s scripts -p test_v03b_materials.py -v
python3 -m unittest discover -s scripts -p test_evaluation_ide_env.py -v
python3 -m unittest discover -s scripts -p test_v47_preflight.py -v
npm --prefix frontend test
npm --prefix frontend run build
bash scripts/v48-failure-recovery-acceptance.sh
bash scripts/v02a-restart-acceptance.sh --compiled-classpath /private/tmp/agentflow-v03b-pg-03/classpath.txt --run-dir /private/tmp/agentflow-v03b-v02a-02
bash scripts/v02b-interruption-acceptance.sh --compiled-classpath /private/tmp/agentflow-v03b-pg-03/classpath.txt --run-dir /private/tmp/agentflow-v03b-v02b-02
python3 scripts/evaluation.py report --run-dir V0.3-slice-docs/evidence/v03b-20260912/real-provider-run
```

上述真实PG每轮使用新的V03A_PG_RUN_DIR；进程回归的compiled-classpath来自已完成的当前test-compile，不与重编译并发。临时路径仅记录实际命令，便携结果已在evidence复制；重跑时使用新目录并重新生成自己的classpath。真实运行内执行的CLI只读命令、返回码和调用计数见 [database-call-counts.json](evidence/v03b-20260912/real-provider-run/database-call-counts.json)。

| 验证 | 最终结果 |
| --- | --- |
| 默认Java | 872条：789通过、83真实PG opt-in方法/容器跳过、0failure/0error |
| 真实PostgreSQL18 | 99/99通过、0skip：旧9类91例＋Episode8例；参数化展开与默认跳过计数口径不同 |
| CLI A/B | A19/19、B17/17通过；B包括材料重建、真实评分重算、报告修订和构建清单反例 |
| 固定材料/安全环境/预检规则 | 8/8、2/2、3/3通过；py_compile与shell语法通过 |
| 前端 | 100/100与vue-tsc/Vite build通过 |
| V0.2-A/B | 17/17与10/10，真实JVM中断/重启/专用PG与浏览器 |
| V48 | 22/22浏览器；803逐例＋3全局PG检查，0重试 |
| REAL_PROVIDER | 12/12终态，无重跑；行为失败与人工未评如上，B15不通过 |

### 11.5 失败、修复与未完成

所有失败保留于 [acceptance.json](evidence/v03b-20260912/acceptance.json) 和证据索引，没有用后一次通过覆盖前一次结果。

1. 沙箱首次预检网络/端口/浏览器失败；CLI A19项均在socket绑定setup阶段报PermissionError。具备权限后的独立运行通过，这不是业务模型失败。
2. 首次Episode PG8项中6failure、1error、1pass：容量SQL把rag_retrieval_hit误认为含task_id；按既有retrieval外键关联修复。第二轮8/8，最终凭据前缀/嵌入JSON脱敏补丁后的第三轮8/8。
3. 首次V0.2-A到A04、V0.2-B到B08时，另一Maven重编译移除了共享target/classes，重启JVM出现NoClassDefFoundError。后续冻结构建、各用新临时环境完整通过17/17与10/10；原未执行项仍保留。
4. 初次CLI B重建反例12/13通过，失败为测试夹具改Task未同步Trace.task，修复夹具一致性，没有放松比较规则。材料编写阶段的1000/0分块、分号导致漏解析日志、运行脚本文本触发秘密语法检测、订单不存在预期等均在付费任务前经代码核对修正。
5. 真实执行后修复报告的A标题残留与质量COMPLETE标签，以及比较器对构建条目的计数/digest校验；仅离线重出报告/compare，原report revision保留，Task/Trace不变、无新模型/工具调用。最终报告绑定新的metricImplementationHash，旧报告不冒充新评分实现。
6. 未完成：P02人工澄清判定＋11份适用回答四维人工判定；没有B的用户确认结果。未另跑V47单例成功主路径，不把本轮10个工具行为失败写成成功。默认PG skip已由独立99例实测补齐，不能把默认跳过标成执行通过。

### 11.6 工程基线冻结（2026-09-21）

用户明确将收尾目标改为“冻结当前工程基线”，不包含“完成人工答案质量验收”。人工质量验收延期，当前逐例 review 待办关闭；不再要求填写模板，也不代填 reviewerId、judgedAt 或提交 HUMAN judgment。9月19日 AI 预审的1个建议 PASS、10个建议 FAIL 及 P02 CLARIFY 建议只归档为未经人工逐项复核的意见，不计入人工覆盖率或正式分数。

本次采用 `v0.3-baseline` annotated tag 固定工程提交，保留原 B15 门槛及 `INCOMPLETE_HUMAN_REVIEW` 状态；不发布“全部通过”的正式 `v0.3`，不移动已有 tag。已确定的10个行为 FAIL、P02行为 NOT_EVALUATED、质量0/11与qualityPassRate=null、严格compare NOT_COMPARABLE均不变。冻结前 HEAD 为 `b02e8c7241a211a7fb8f21f952b0eba972024fb3`，是 A 起点 `3aa5ac6` 加后续架构文档提交；保留该历史，不倒退 HEAD，也不把历史真实运行的构建身份改写为新冻结提交。

未满足的验收项没有改为 PASS，但不阻塞本次工程基线冻结。V1.0 从 `v0.3-baseline` 对应提交开始，人工 review 不再作为开工前置任务。本次只归档、核对和提交，不重跑真实模型评测、不继续调优、不新增评分系统；正式判定文件、原始任务证据和 V1–V23 migration 原样保留。详见[基线发布说明](../release-docs/V0.3_BASELINE_RELEASE_NOTES.md)。

## 12. 明确不做

不新建第二个 Agent runtime，不自动续跑或重试 task，不实现 Evaluation UI/数据库实验平台、Episode 持久化缓存、自动 A/B 编排、自动 prompt/model 搜索、LLM judge、模型训练、rerank/Hybrid Search、工具写操作或供应商账单对账。不承诺零方差输出或仅凭合法引用提高答案质量。

## 面试问题与回答

**问题1：为什么配置版本与执行snapshot必须分别保存？**

回答：版本冻结用户选择，snapshot冻结该次实际默认、模型/工具/检索依赖。相同版本可以有不同effectiveConfigHash。A已通过真实PG验证一致捕获和幂等；B比较读取实际快照与构建/材料证据，历史缺失不从当前Agent补写。

**问题2：CLI崩溃恢复为什么不会重跑失败任务或丢分母？**

回答：完整计划/key和提交意图先fsync，未知提交最多复用原请求核对3次；已关联task只读，终态或明确准入拒绝不重跑。B沿用A的journal/锁机制，报告从manifest全部case出发，PLANNED、未知与失败保留；真实12例全部终态，无换key重跑。

**问题3：材料hash和evidenceKey能证明什么，标注是谁判断的？**

回答：它们核对固定源正文、初始化数据/策略及实际document/generation/chunk映射；跨重建仅在内容和配置等价时忽略物理ID。样本预期来自Codex对固定演示材料和代码的审查，明确不是用户确认或人工答案评分。真实运行有13次材料guard，缺映射或漂移拒绝严格比较。

**问题4：COMPLETED、合法引用和Hit@5=1为何不能等于回答质量通过？**

回答：本轮11个COMPLETED中，10例未执行预期工具而请求补订单号；工具集合/顺序FAIL，引用白名单仍PASS。Hit/MRR只衡量实际检索，四份资料/K5区分力有限。人工四维质量仍0/11，qualityPassRate=null；P03按预期失败反而行为PASS/质量N/A，P02语义澄清仍NOT_EVALUATED。9月21日用户决定延期人工验收并关闭review待办，AI预审不计分；因此冻结的是v0.3-baseline工程基线，B15不标PASS，人工review也不再阻塞V1.0开工。

**问题5：compare怎样防止通过删失败、换rubric或只改报告分数得到提升？**

回答：它只读指定两报告，对账全部计划、重算逐例指标/汇总与实际hash、校验材料/构建条目和具体changedPaths。人工judge追加revision/前序hash、rubric定义和理由，旧报告按hash归档；换rubric后旧判断未更新部分变未评。缺覆盖或未声明差异输出NOT_COMPARABLE，本轮仅因人工覆盖缺失不可比，不输出质量提升结论。

**问题6：Episode为什么只允许终态，如何处理超限、retention和恢复任务？**

回答：终态配合一致只读REPEATABLE_READ可导出稳定源投影；先owner/状态与容量检查，再聚合原Task/Trace。hash不含exportedAt，401/404/409/422和8项真实PG测试覆盖稳定性、并发、脱敏和缺失。任一集合超过10000条、源或输出超过4MiB拒绝；retention缺口标PARTIAL，恢复已知usage原样保留且停机时间不当执行延迟。真实CLI前后任务/LLM/RAG/工具计数不变，无执行副作用。
