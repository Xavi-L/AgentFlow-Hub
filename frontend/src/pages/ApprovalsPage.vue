<script setup lang="ts">
import { onBeforeUnmount, onMounted, reactive, ref, shallowRef } from 'vue'
import { ApiError } from '../lib/api'
import { approvalApi, onApprovalsChanged } from '../lib/approval-api'
import type { ApprovalRecord, ApprovalStatus } from '../lib/types'
import { approvalStatuses, message, pretty, sideEffectLabels, taskFailureMessage, timestamp } from '../presentation'

const statusFilter = ref<ApprovalStatus | ''>('PENDING')
const items = shallowRef<ApprovalRecord[]>([])
const page = ref(1)
const hasNext = ref(false)
const total = ref<string | number>(0)
const loading = ref(false)
const error = ref('')
const comments = reactive<Record<string, string>>({})
const rowBusy = reactive<Record<string, 'approve' | 'reject' | ''>>({})
const rowError = reactive<Record<string, string>>({})
const nowMs = ref(Date.now())

let disposed = false
let controller: AbortController | undefined
let timer: ReturnType<typeof setInterval> | undefined

const filterOptions: { value: ApprovalStatus | ''; label: string }[] = [
  { value: 'PENDING', label: '待审批 (PENDING)' },
  { value: '', label: '全部状态' },
  { value: 'APPROVED', label: '已批准 (APPROVED)' },
  { value: 'REJECTED', label: '已拒绝 (REJECTED)' },
  { value: 'EXPIRED', label: '已过期 (EXPIRED)' },
  { value: 'CANCELLED', label: '已取消 (CANCELLED)' },
]

function countdown(expiresAt: string): string {
  const target = Date.parse(expiresAt)
  if (!Number.isFinite(target)) return '—'
  const sec = Math.max(0, Math.ceil((target - nowMs.value) / 1000))
  if (sec <= 0) return '已到期'
  return `${String(Math.floor(sec / 60)).padStart(2, '0')}:${String(sec % 60).padStart(2, '0')}`
}

async function load(targetPage = page.value) {
  controller?.abort()
  const current = new AbortController()
  controller = current
  loading.value = true
  error.value = ''
  try {
    const result = await approvalApi.list(statusFilter.value, targetPage, 20, current.signal)
    if (!disposed && current === controller) {
      items.value = result.items
      page.value = result.page
      hasNext.value = result.hasNext
      total.value = result.total
    }
  } catch (err) {
    if (!disposed && !current.signal.aborted) {
      error.value = message(err)
    }
  } finally {
    if (!disposed && current === controller) loading.value = false
  }
}

function selectStatus(next: ApprovalStatus | '') {
  statusFilter.value = next
  void load(1)
}

async function decide(item: ApprovalRecord, decision: 'approve' | 'reject') {
  if (rowBusy[item.approvalId]) return
  rowBusy[item.approvalId] = decision
  rowError[item.approvalId] = ''
  try {
    if (decision === 'approve') {
      await approvalApi.approve(item.approvalId, comments[item.approvalId])
    } else {
      await approvalApi.reject(item.approvalId, comments[item.approvalId])
    }
    if (!disposed) {
      delete comments[item.approvalId]
      await load(page.value)
    }
  } catch (err) {
    if (!disposed) {
      rowError[item.approvalId] = err instanceof ApiError
        ? `${err.code} · ${taskFailureMessage(err.code, err.message)}`
        : message(err)
    }
  } finally {
    if (!disposed) rowBusy[item.approvalId] = ''
  }
}

const removeListener = onApprovalsChanged(() => {
  if (!disposed && !loading.value) void load(page.value)
})

onMounted(() => {
  void load(1)
  timer = setInterval(() => { nowMs.value = Date.now() }, 1000)
})
onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
  removeListener()
  if (timer) clearInterval(timer)
})
</script>

<template>
  <div class="page-heading">
    <div>
      <div class="eyebrow">HUMAN-IN-THE-LOOP APPROVALS</div>
      <h1>人工审批中心</h1>
      <p class="muted">审核需要人工确认的写操作工具调用；审批决定会持久化落库并原子恢复任务执行。</p>
    </div>
    <button class="secondary" :disabled="loading" @click="load(page)">{{ loading ? '刷新中…' : '刷新列表' }}</button>
  </div>

  <section class="panel approvals-toolbar">
    <div class="filter-pills" role="tablist" aria-label="审批状态筛选">
      <button
        v-for="opt in filterOptions"
        :key="opt.value || 'ALL'"
        type="button"
        class="filter-pill"
        :class="{ active: statusFilter === opt.value }"
        :data-testid="`approval-filter-${opt.value || 'ALL'}`"
        @click="selectStatus(opt.value)"
      >
        {{ opt.label }}
      </button>
    </div>
    <span class="muted" data-testid="approvals-total">共 {{ total }} 条</span>
  </section>

  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <p v-else-if="loading && !items.length" class="empty">正在读取审批单…</p>
  <section v-else-if="!items.length" class="panel">
    <p class="empty" data-testid="approvals-empty">当前筛选条件下暂无审批单。</p>
  </section>

  <div v-else class="approvals-list" data-testid="approvals-list">
    <article
      v-for="item in items"
      :key="item.approvalId"
      class="panel approval-list-card"
      data-testid="approval-row"
      :data-approval-id="item.approvalId"
      :data-approval-status="item.status"
    >
      <div class="task-row-head">
        <div class="approval-row-title">
          <span class="status" :data-status="item.status">{{ approvalStatuses[item.status] || item.status }}</span>
          <strong>{{ item.toolName }}</strong>
          <span class="mono muted">{{ item.toolCode }}</span>
          <span class="tag-warning">{{ sideEffectLabels[item.sideEffectClass] || item.sideEffectClass }}</span>
        </div>
        <div class="turn-links">
          <RouterLink :to="`/tasks/${item.taskId}`" class="text-button" data-testid="approval-task-link">进入任务页 ↗</RouterLink>
          <RouterLink :to="`/tasks/${item.taskId}/trace`" class="text-button" data-testid="approval-trace-link">查看 Trace ↗</RouterLink>
        </div>
      </div>

      <div class="metadata approval-row-meta">
        <span class="mono">审批 #{{ item.approvalId }}</span>
        <span class="mono">任务 #{{ item.taskId }}</span>
        <span>创建 {{ timestamp(item.createdAt) }}</span>
        <span v-if="item.status === 'PENDING'">剩余 <strong class="mono">{{ countdown(item.expiresAt) }}</strong>（截止 {{ timestamp(item.expiresAt) }}）</span>
        <span v-else-if="item.decidedAt">处理于 {{ timestamp(item.decidedAt) }}<template v-if="item.decisionBy"> · 审批人 #{{ item.decisionBy }}</template></span>
      </div>

      <details open>
        <summary>参数快照</summary>
        <pre>{{ pretty(item.argumentsSnapshot) }}</pre>
      </details>

      <p v-if="item.decisionComment" class="muted approval-decision-comment">审批意见：{{ item.decisionComment }}</p>

      <div v-if="item.status === 'PENDING'" class="approval-inline-controls">
        <input
          v-model="comments[item.approvalId]"
          type="text"
          maxlength="500"
          placeholder="可选：填写审批备注"
          :disabled="!!rowBusy[item.approvalId]"
          data-testid="approval-row-comment"
        />
        <div class="approval-actions">
          <button
            type="button"
            class="primary"
            :disabled="!!rowBusy[item.approvalId]"
            data-testid="approval-row-approve"
            @click="decide(item, 'approve')"
          >
            {{ rowBusy[item.approvalId] === 'approve' ? '正在批准…' : '批准执行' }}
          </button>
          <button
            type="button"
            class="danger"
            :disabled="!!rowBusy[item.approvalId]"
            data-testid="approval-row-reject"
            @click="decide(item, 'reject')"
          >
            {{ rowBusy[item.approvalId] === 'reject' ? '正在拒绝…' : '拒绝' }}
          </button>
        </div>
        <p v-if="rowError[item.approvalId]" class="error" role="alert">{{ rowError[item.approvalId] }}</p>
      </div>
    </article>
  </div>

  <div v-if="items.length" class="pagination">
    <button class="secondary" :disabled="page <= 1 || loading" @click="load(page - 1)">上一页</button>
    <span>第 {{ page }} 页</span>
    <button class="secondary" :disabled="!hasNext || loading" @click="load(page + 1)">下一页</button>
  </div>
</template>
