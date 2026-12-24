<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { ElTabs, ElTabPane } from 'element-plus'
import 'element-plus/theme-chalk/el-tabs.css'
import 'element-plus/theme-chalk/el-tab-pane.css'
import { useRoute } from 'vue-router'
import { api } from '../lib/api'
import { extractConversationContext, extractDecisionProtocolMode, decisionProtocolLabel, extractSnapshotTools, resolveToolSource, toolSourceLabel } from '../lib/trace-tools'
import { approvalStatuses, policyDecisions, retrievalModeLabels, sideEffectLabels, taskStatusLabel, recoveryUsageMessage, timestamp, pretty, message, taskFailureMessage } from '../presentation'
import AnswerPanel from '../components/AnswerPanel.vue'
import EventTimeline from '../components/EventTimeline.vue'
import TaskRecoveryNotice from '../components/TaskRecoveryNotice.vue'

const route = useRoute()
const trace = shallowRef<Awaited<ReturnType<typeof api.getTrace>> | null>(null), loading = ref(false), error = ref('')
let controller: AbortController | undefined, disposed = false
const rag = computed(() => trace.value?.steps.flatMap(s => s.ragRetrievals) || [])
const llm = computed(() => trace.value?.steps.flatMap(s => s.llmCalls) || [])
const tools = computed(() => trace.value?.steps.flatMap(s => s.toolCalls.map(call => ({ ...call, stepId: s.id }))) || [])
const policyChecks = computed(() => trace.value?.policyChecks || [])
const approvals = computed(() => trace.value?.approvals || [])
const snapshotTools = computed(() => extractSnapshotTools(trace.value?.executionSnapshot))
const decisionProtocolMode = computed(() => extractDecisionProtocolMode(trace.value?.executionSnapshot))
const conversationContext = computed(() => extractConversationContext(trace.value?.executionSnapshot))
const taskConversation = computed(() => trace.value?.task.conversation ?? null)
function toolSource(call: { toolId?: unknown; toolCode?: unknown; toolType?: unknown; mcpServerCode?: unknown }) {
  return resolveToolSource(call, snapshotTools.value)
}
function policyForStep(stepId: string) {
  return policyChecks.value.filter(check => check.stepId === stepId)
}
function approvalForStep(stepId: string) {
  return approvals.value.filter(item => item.stepId === stepId)
}
function hitStageSummary(metadata: unknown): string {
  if (!metadata || typeof metadata !== 'object' || Array.isArray(metadata)) return ''
  const record = metadata as Record<string, unknown>
  const items: string[] = []
  if (typeof record.vectorRank === 'number') items.push(`向量 #${record.vectorRank}`)
  if (typeof record.lexicalRank === 'number') items.push(`词法 #${record.lexicalRank}`)
  if (typeof record.rrfScore === 'number') items.push(`RRF ${record.rrfScore.toFixed(4)}`)
  if (typeof record.rerankScore === 'number') items.push(`Rerank ${record.rerankScore.toFixed(4)}`)
  return items.join(' · ')
}
async function load() {
  controller?.abort(); const current = new AbortController(); controller = current; loading.value = true; error.value = ''
  try { const result = await api.getTrace(String(route.params.taskId), current.signal); if (!disposed && current === controller) trace.value = result }
  catch (e) { if (!disposed && !current.signal.aborted) error.value = message(e) }
  finally { if (!disposed && current === controller) loading.value = false }
}
onMounted(load)
onBeforeUnmount(() => { disposed = true; controller?.abort(); trace.value = null })
</script>

<template>
  <RouterLink :to="`/tasks/${route.params.taskId}`" class="back-link">← 返回任务</RouterLink>
  <div class="page-heading"><div><div class="eyebrow">EXECUTION TRACE</div><h1>执行记录</h1><p class="mono muted break">#{{ route.params.taskId }}</p></div><button class="secondary" :disabled="loading" @click="load">{{ loading ? '正在读取…' : '刷新 Trace' }}</button></div>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <template v-if="trace"><section class="panel trace-overview"><div><span class="label">任务状态</span><strong class="status" :data-status="trace.task.status">{{ taskStatusLabel(trace.task) }}</strong></div><div><span class="label">步骤</span><strong>{{ trace.steps.length }}</strong></div><div><span class="label">持久事件</span><strong>{{ trace.events.length }}</strong></div><div><span class="label">策略 / 审批</span><strong data-testid="trace-governance-counts">{{ policyChecks.length }} / {{ approvals.length }}</strong></div><div><span class="label">{{ trace.task.recovery ? '已记录 Token 用量' : 'Token 用量 / 质量' }}</span><strong>{{ trace.task.recovery ? recoveryUsageMessage(trace.task) : `${trace.task.totalTokens} / ${trace.task.tokenUsageQuality}` }}</strong></div><div><span class="label">决策协议</span><strong data-testid="trace-decision-protocol">{{ decisionProtocolLabel(decisionProtocolMode) }}</strong></div><div v-if="conversationContext || taskConversation" data-testid="trace-conversation-summary"><span class="label">会话 / 轮次</span><strong class="mono">#{{ conversationContext?.conversationId || taskConversation?.conversationId }} · 第 {{ conversationContext?.turnIndex ?? taskConversation?.turnIndex }} 轮</strong><small v-if="conversationContext" class="muted" style="display:block;margin-top:4px">冻结历史 {{ conversationContext.historyTurnCount }} 轮<template v-if="conversationContext.omittedTurnCount > 0">（已裁剪 {{ conversationContext.omittedTurnCount }} 轮）</template></small></div></section>
    <TaskRecoveryNotice :task="trace.task" />
    <section class="panel trace-snapshot-tools" data-testid="trace-snapshot-tools">
      <h2>冻结工具快照 ({{ snapshotTools.length }})</h2>
      <p v-if="!snapshotTools.length" class="empty">本次任务未绑定工具。</p>
      <ul v-else class="snapshot-tool-list">
        <li v-for="tool in snapshotTools" :key="tool.toolId || tool.toolCode">
          <span class="mono break">{{ tool.toolCode }}</span>
          <span v-if="tool.name" class="break">{{ tool.name }}</span>
          <span class="tool-badge" :data-tool-type="tool.toolType">{{ toolSourceLabel({ toolType: tool.toolType, mcpServerCode: tool.mcpServerCode }) }}</span>
          <span v-if="tool.requiresConfirmation || tool.sideEffectClass !== 'READ_ONLY'" class="tag-warning">{{ sideEffectLabels[tool.sideEffectClass] || tool.sideEffectClass }}</span>
          <span v-else class="small-tag tag-readonly">只读</span>
          <span v-if="tool.implementationVersion" class="small-tag">{{ tool.implementationVersion }}</span>
        </li>
      </ul>
    </section>
    <section class="panel trace-tabs"><el-tabs model-value="steps">
      <el-tab-pane :label="`Steps (${trace.steps.length})`" name="steps"><p v-if="!trace.steps.length" class="empty">尚无执行步骤。</p><article v-for="step in trace.steps" :key="step.id" class="trace-entry"><h3>{{ step.stepIndex }} · {{ step.title || step.stepType }} <span class="small-tag">{{ step.stepType }}</span> <span v-if="step.stepType === 'LLM_DECISION_REPAIR'" class="tag-warning" data-testid="trace-step-repair">决策修复</span> <span class="small-tag">{{ step.status }}</span></h3><p class="muted">{{ timestamp(step.startedAt) }} · {{ step.latencyMs ?? '—' }} ms · Step {{ step.id }}</p><details><summary>步骤摘要</summary><pre>{{ pretty(step.summary) }}</pre></details><p v-if="step.errorCode" class="error">{{ step.errorCode }} · {{ taskFailureMessage(step.errorCode, step.errorMessage) }}</p></article></el-tab-pane>
      <el-tab-pane :label="`RAG (${rag.length})`" name="rag"><p v-if="!rag.length" class="empty">尚无检索记录。</p><article v-for="retrieval in rag" :key="retrieval.id" class="trace-entry" data-testid="trace-rag-entry"><h3>{{ retrieval.query }} <span v-if="retrieval.retrievalMode" class="small-tag" data-testid="trace-rag-mode">{{ retrievalModeLabels[retrieval.retrievalMode] || retrieval.retrievalMode }}</span></h3><p class="muted">{{ retrieval.status }} · 有效命中 {{ retrieval.validHitCount }} / 候选 {{ retrieval.candidateCount }}<template v-if="retrieval.vectorCandidateCount != null || retrieval.lexicalCandidateCount != null">（向量 {{ retrieval.vectorCandidateCount ?? 0 }} / 词法 {{ retrieval.lexicalCandidateCount ?? 0 }}）</template><template v-if="retrieval.rerankApplied"> · Rerank: {{ retrieval.rerankModel || '已应用' }}<template v-if="retrieval.rerankLatencyMs != null"> ({{ retrieval.rerankLatencyMs }} ms)</template></template> · 总耗时 {{ retrieval.latencyMs }} ms</p><details v-for="hit in retrieval.hits" :key="hit.id"><summary>[{{ hit.citationId }}] · 排名 {{ hit.rankNo }} · 分数 {{ hit.score }}<template v-if="hitStageSummary(hit.metadataSnapshot)"> · {{ hitStageSummary(hit.metadataSnapshot) }}</template></summary><p class="answer-text">{{ hit.contentSnapshot }}</p><pre>{{ pretty(hit.metadataSnapshot) }}</pre><p class="mono muted">文档 {{ hit.documentIdSnapshot }} · 片段 {{ hit.chunkIdSnapshot }}</p></details></article></el-tab-pane>
      <el-tab-pane :label="`LLM (${llm.length})`" name="llm"><p v-if="!llm.length" class="empty">尚无模型调用记录。</p><article v-for="call in llm" :key="call.id" class="trace-entry"><h3>{{ call.callType }} <span v-if="call.callType === 'DECISION_REPAIR'" class="tag-warning" data-testid="trace-llm-repair">决策修复</span> <span class="small-tag">{{ call.status }}</span><span v-if="call.streamingApplied" class="small-tag" data-testid="trace-llm-streaming">流式</span></h3><p class="muted">{{ call.provider }} / {{ call.resolvedModel || call.requestedModel }} · {{ call.latencyMs }} ms<template v-if="call.firstTokenLatencyMs != null"> · <span data-testid="trace-llm-ttft">TTFT {{ call.firstTokenLatencyMs }} ms</span></template> · {{ call.totalTokens ?? '未知' }} tokens ({{ call.usageQuality }})</p><details><summary>公开请求快照</summary><pre>{{ pretty(call.requestSnapshot) }}</pre></details><details><summary>公开响应</summary><pre>{{ call.responseText }}</pre></details><p v-if="call.errorCode" class="error">{{ call.errorCode }} · {{ taskFailureMessage(call.errorCode, call.errorMessage) }}</p></article></el-tab-pane>
      <el-tab-pane :label="`工具 (${tools.length})`" name="tools"><div data-testid="trace-tool-calls"><p v-if="!tools.length" class="empty">尚无工具调用记录。</p><article v-for="call in tools" :key="call.id" class="trace-entry"><h3>{{ call.toolName || call.toolCode }} <span class="tool-badge" :data-tool-type="toolSource(call).toolType" data-testid="trace-tool-badge">{{ toolSourceLabel(toolSource(call)) }}</span> <span class="small-tag">{{ call.status }}</span><template v-for="policy in policyForStep(call.stepId)" :key="policy.id"> <span class="policy-badge" :data-decision="policy.decision">{{ policy.decision }}</span></template><template v-for="appr in approvalForStep(call.stepId)" :key="appr.id"> <span class="status" :data-status="appr.status">{{ approvalStatuses[appr.status] || appr.status }}</span></template></h3><p class="muted">{{ call.latencyMs ?? '—' }} ms · {{ timestamp(call.startedAt) }}<template v-if="call.toolCode && call.toolCode !== call.toolName"> · <span class="mono">{{ call.toolCode }}</span></template></p><details><summary>参数</summary><pre>{{ pretty(call.arguments) }}</pre></details><details><summary>结果</summary><pre>{{ pretty(call.result) }}</pre></details><p v-if="call.errorCode" class="error">{{ call.errorCode }} · {{ taskFailureMessage(call.errorCode, call.errorMessage) }}</p></article></div></el-tab-pane>
      <el-tab-pane :label="`策略审计 (${policyChecks.length})`" name="policy"><div data-testid="trace-policy-checks"><p v-if="!policyChecks.length" class="empty">尚无 ToolPolicy 评估记录。</p><article v-for="check in policyChecks" :key="check.id" class="trace-entry" data-testid="trace-policy-item"><h3><span class="mono">{{ check.toolCode }}</span> <span class="policy-badge" :data-decision="check.decision" data-testid="trace-policy-decision">{{ check.decision }} · {{ policyDecisions[check.decision] || check.decision }}</span> <span class="small-tag">{{ check.policyVersion }}</span></h3><p class="muted">{{ timestamp(check.createdAt) }} · Step {{ check.stepId }} · 记录 #{{ check.id }}</p><p>{{ check.safeReason }}</p><div class="policy-codes"><span v-for="code in check.policyCodes" :key="code" class="small-tag mono">{{ code }}</span></div><p class="mono muted fingerprint-line">inputFingerprint: {{ check.inputFingerprint }}</p></article></div></el-tab-pane>
      <el-tab-pane :label="`人工审批 (${approvals.length})`" name="approvals"><div data-testid="trace-approvals"><p v-if="!approvals.length" class="empty">本次任务未触发人工审批。</p><article v-for="item in approvals" :key="item.id" class="trace-entry" data-testid="trace-approval-item"><h3>{{ item.toolName }} <span class="mono muted">{{ item.toolCode }}</span> <span class="status" :data-status="item.status" data-testid="trace-approval-status">{{ approvalStatuses[item.status] || item.status }}</span> <span class="tag-warning">{{ sideEffectLabels[item.sideEffectClass] || item.sideEffectClass }}</span></h3><p class="muted">审批 #{{ item.id }} · Step {{ item.stepId }} · 创建 {{ timestamp(item.createdAt) }} · 截止 {{ timestamp(item.expiresAt) }}</p><p v-if="item.decidedAt || item.decisionBy || item.decisionComment" class="approval-audit-line" data-testid="trace-approval-audit">审批人：{{ item.decisionBy ? `#${item.decisionBy}` : '—' }} · 处理时间：{{ timestamp(item.decidedAt) }}<template v-if="item.decisionComment"> · 备注：{{ item.decisionComment }}</template></p><details><summary>已脱敏参数快照（argumentsHash: {{ item.argumentsHash.slice(0, 12) }}…）</summary><pre>{{ pretty(item.argumentsSnapshot) }}</pre></details></article></div></el-tab-pane>
      <el-tab-pane :label="`事件 (${trace.events.length})`" name="events"><EventTimeline :events="trace.events" :snapshot-tools="snapshotTools" /></el-tab-pane>
      <el-tab-pane label="执行快照" name="snapshot"><pre>{{ pretty(trace.executionSnapshot) }}</pre></el-tab-pane>
    </el-tabs></section>
    <AnswerPanel :answer="trace.task.finalAnswer" :citations="trace.task.citations" :trace="trace" :final="['COMPLETED','FAILED','CANCELLED','TIMED_OUT'].includes(trace.task.status)" />
  </template><p v-else-if="loading" class="empty">正在读取公开执行快照…</p>
</template>
