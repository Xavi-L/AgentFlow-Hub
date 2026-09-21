# V0.3-B 证据索引（2026-09-12）

工程实现与B01–B14验证完成；**B15人工验收未完成**。2026-09-21用户决定延期人工质量验收，关闭逐例review待办，本次按 `v0.3-baseline` 冻结工程基线；不再要求填写模板。没有B的用户质量确认，不声明质量提升，人工review不再作为V1.0开工前置任务。

- [基线发布说明](../../../release-docs/V0.3_BASELINE_RELEASE_NOTES.md)：冻结范围、正式未完成状态和后续V1.0起点。
- [AI预审归档](AI_PRE_REVIEW_ARCHIVE.md)：仅AI建议，未经人工逐项复核，不计入人工覆盖率，不导入judge。

- [逐项验收汇总](acceptance.json)：B01–B15状态、测试计数、失败与修复；施工起点3aa5ac6，工作树dirty，V1–V23不改。
- [真实业务报告](real-provider-run/report.md) / [机器报告](real-provider-run/report.json)：唯一run927a0319-595f-4c93-86b7-effbb7f66663，12计划/12终态，11COMPLETED＋1预期FAILED；行为1通过/10失败/1未评，质量0/11。
- [最新严格比较](real-provider-run/compare-after-build-manifest-fix.json)：只消费明确两报告，NOT_COMPARABLE仅因为人工行为/质量覆盖缺失；无其他材料/配置/构建/Trace缺口。
- [历史人工审阅包](real-provider-run/HUMAN_REVIEW.md)：完整12例原输入、权威答案、预期事实、工具与引用证据；11份空模板原样归档，全部尚未判定。P03质量N/A，P02正式CLARIFY判断仍未评；当前填写待办已关闭。
- [manifest](real-provider-run/manifest.json) / [journal](real-provider-run/journal.jsonl)：全部原计划/key与协调事件；artifacts/保留原Task/Trace，初始材料读回和13次guard可复查。
- [实际构建清单](real-build-attestation.json)：593条实际Java classpath/资源/依赖内容身份，关联Task applicationRevision；这是本地runner实测，并非独立远端证明。
- [只读CLI计数](real-provider-run/database-call-counts.json) / [B13](real-provider-run/read-only-acceptance.json)：report/compare/episode/episode退出码0/2/0/0；任务12、LLM23、RAG12、工具1前后不变，[两次Episode](real-provider-run/episode.json) hash一致。
- [真实运行预检](real-preflight.json) / [运行结果](real-run-result.json)：真实GLM-5.2＋DashScope＋Qdrant，零任务重跑；执行完成，人工评审延期。
- [默认测试与CLI日志](test-logs/cli-b-final.log)：CLI B17/17；同目录包含A19/19、前端100/build、材料8、环境2、预检3。默认Java789通过、83真实PG opt-in跳过，独立真实PG展开99例全部运行通过。
- [真实PG首次失败](pg-first-failed.json) / [Episode最终8通过](pg-episode-final.json)：首次RAG hit表容量查询错误保留，旧9类91例通过；修正外键关联与脱敏后最终8通过。
- [V0.2-A最终17/17](v02a-final.json) / [V0.2-B最终10/10](v02b-final.json)：真实JVM中断/重启/PG与浏览器；首次并行重编译竞争失败另保留。
- [V48完整22/22](v48-final.json) / [803＋3项存储检查](v48-storage-checks.json)：受控故障、真实浏览器/PG，不混为真实provider质量。

report-before-reporting-fix.json、report-before-build-manifest-fix.json及reports/保留原始报告revision。真实任务执行后只做离线报告标题/完整判定标签和构建清单校验修正，没有修改Task/Trace、改标签或重跑；当前report.json与最新compare绑定当前评分实现hash。旧compare保留作为当时CLI只读验收的原记录。

P01/P04–P12的真实模型没有把eval_*当作订单号，因此没有调用预期工具；这些是保留的10个行为FAIL。P03明确给出编号后进入order_query并按预期失败，P02实际请求补信息但还缺人工确认。Hit@5=1、MRR@5≈0.8194不能替代语义质量：语料仅4份、K为5，本轮没有两个工具均成功的真实样本。正式B15的11份四维人工判断与P02行为判断门槛不变，状态仍未完成；它不再阻塞本次工程冻结或V1.0开工。

本目录不包含凭据、开发数据库、隐藏思考或真实个人业务数据；演示订单与新owner均来自独立临时库。数据库/后端原始运行日志仍留在私有临时目录；这里的便携报告含材料正文/hash和映射，不依赖这些临时目录继续存在。

离线重出报告（不访问网络）：

```sh
# 重新clone后仅对复制的评测目录恢复CLI要求的私有权限
chmod 700 V0.3-slice-docs/evidence/v03b-20260912/real-provider-run
chmod 700 V0.3-slice-docs/evidence/v03b-20260912/real-provider-run/artifacts
python3 scripts/evaluation.py report --run-dir V0.3-slice-docs/evidence/v03b-20260912/real-provider-run
```

完整实际命令与边界见[切片第11节](../../01_CONFIG_VERSION_AND_EVALUATION_PACKAGE_INTERFACE.md)。受控人工判断格式测试不是实际人工评审；归档模板保留NOT_EVALUATED及空身份/时间/理由，不能导入冒充评分，本次不要求填写。acceptance.json及原始运行JSON/JSONL证据保持原样，历史未完成状态不会因冻结决策被覆写。
