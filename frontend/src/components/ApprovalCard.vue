<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ApiError } from '../lib/api'
import { approvalApi } from '../lib/approval-api'
import type { ApprovalRecord, PendingApprovalSummary } from '../lib/types'
import { pretty, sideEffectLabels, taskFailureMessage, timestamp } from '../presentation'

const props = defineProps<{
  approval: PendingApprovalSummary
  taskId: string
  disabled?: boolean
}>()

const emit = defineEmits<{
  decided: [record: ApprovalRecord]
}>()

const comment = ref('')
const busy = ref<'approve' | 'reject' | ''>('')
const error = ref('')
const nowMs = ref(Date.now())
let timer: ReturnType<typeof setInterval> | undefined

const expiresAtMs = computed(() => Date.parse(props.approval.expiresAt))
const remainingSeconds = computed(() => {
  if (!Number.isFinite(expiresAtMs.value)) return null
  return Math.max(0, Math.ceil((expiresAtMs.value - nowMs.value) / 1000))
})
const expired = computed(() => remainingSeconds.value !== null && remainingSeconds.value <= 0)
const countdownText = computed(() => {
  if (remainingSeconds.value === null) return '—'
  if (remainingSeconds.value <= 0) return '已到期（等待服务端收口）'
  const minutes = Math.floor(remainingSeconds.value / 60)
  const seconds = remainingSeconds.value % 60
  return `${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}`
})
const sideEffectLabel = computed(() => sideEffectLabels[props.approval.sideEffectClass] || props.approval.sideEffectClass)

async function submitDecision(decision: 'approve' | 'reject') {
  if (busy.value || props.disabled) return
  busy.value = decision
  error.value = ''
  try {
    const record = decision === 'approve'
      ? await approvalApi.approve(props.approval.approvalId, comment.value)
      : await approvalApi.reject(props.approval.approvalId, comment.value)
    emit('decided', record)
  } catch (err) {
    if (err instanceof ApiError) {
      error.value = `${err.code} · ${taskFailureMessage(err.code, err.message)}`
    } else {
      error.value = err instanceof Error ? err.message : '提交审批决定失败，请刷新重试。'
    }
  } finally {
    busy.value = ''
  }
}

onMounted(() => {
  timer = setInterval(() => { nowMs.value = Date.now() }, 1000)
})
onBeforeUnmount(() => {
  if (timer) clearInterval(timer)
})
</script>

<template>
  <section class="panel approval-card" data-testid="approval-card" :data-approval-id="approval.approvalId" role="region" aria-label="人工审批确认">
    <div class="approval-card-head">
      <div>
        <div class="eyebrow approval-eyebrow">HUMAN APPROVAL REQUIRED · WAITING_APPROVAL</div>
        <h2>写操作需人工确认后方可执行</h2>
      </div>
      <div class="approval-countdown" :class="{ expired }" data-testid="approval-countdown">
        <span class="label">审批剩余时间</span>
        <strong class="mono">{{ countdownText }}</strong>
      </div>
    </div>

    <div class="approval-meta">
      <div>
        <span class="label">目标工具</span>
        <strong data-testid="approval-tool-name">{{ approval.toolName }}</strong>
        <span class="mono muted"> ({{ approval.toolCode }})</span>
      </div>
      <div>
        <span class="label">副作用级别</span>
        <span class="tag-warning" data-testid="approval-side-effect">{{ sideEffectLabel }}</span>
        <span class="small-tag">{{ approval.sideEffectClass }}</span>
      </div>
      <div>
        <span class="label">审批单号 / 截止时间</span>
        <span class="mono">#{{ approval.approvalId }}</span>
        <span class="muted"> · 截止 {{ timestamp(approval.expiresAt) }}</span>
      </div>
    </div>

    <div class="approval-args-block">
      <div class="label">已脱敏参数快照（执行期将逐字节校验参数哈希与工具激活态）</div>
      <pre data-testid="approval-arguments">{{ pretty(approval.argumentsSnapshot) }}</pre>
    </div>

    <div class="approval-controls">
      <label :for="`approval-comment-${approval.approvalId}`">审批备注（可选，最多 500 字符）</label>
      <input
        :id="`approval-comment-${approval.approvalId}`"
        v-model="comment"
        type="text"
        maxlength="500"
        placeholder="例如：已核实 order_1024 支付超时证据，同意创建工单。"
        data-testid="approval-comment"
        :disabled="!!busy || disabled"
      />
      <p v-if="error" class="error" role="alert" data-testid="approval-error">{{ error }}</p>
      <div class="approval-actions">
        <button
          type="button"
          class="primary"
          data-testid="approval-approve-btn"
          :disabled="!!busy || disabled"
          @click="submitDecision('approve')"
        >
          {{ busy === 'approve' ? '正在提交批准…' : '批准执行' }}
        </button>
        <button
          type="button"
          class="danger"
          data-testid="approval-reject-btn"
          :disabled="!!busy || disabled"
          @click="submitDecision('reject')"
        >
          {{ busy === 'reject' ? '正在提交拒绝…' : '拒绝' }}
        </button>
        <span class="muted approval-hint">点击后按钮即锁定；同态重复审批保持幂等，不会触发双写。</span>
      </div>
    </div>
  </section>
</template>
