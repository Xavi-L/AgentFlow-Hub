<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { api, ApiError } from '../lib/api'
import { conversationApi } from '../lib/conversation-api'
import { submission, submitTask, retrySubmission, abandonSubmission } from '../lib/submission'
import { createTaskRuntime } from '../stores/runtime'
import type { ConversationDetail, ConversationSummary, ConversationTurn, TaskSummary } from '../lib/types'
import { isTerminal } from '../lib/types'
import { connections, message, phases, statuses, taskFailureMessage, timestamp } from '../presentation'
import ApprovalCard from '../components/ApprovalCard.vue'

const route = useRoute(), router = useRouter()
type Agent = { id: string; name: string; description: string | null; status: string }
const agents = ref<Agent[]>([]), tasks = ref<TaskSummary[]>([])
const agentId = ref(submission.pending?.agentId || '')
const input = ref(submission.pending && !submission.pending.conversationId ? submission.pending.userInput : '')
const conversationInput = ref(submission.pending?.conversationId ? submission.pending.userInput : '')
const error = ref(''), conversationError = ref(''), loading = ref(true)
const taskPage = ref(1), taskHasNext = ref(false), agentPage = ref(1), agentHasNext = ref(false)

const conversations = ref<ConversationSummary[]>([])
const conversationsLoading = ref(false)
const conversationPage = ref(1), conversationHasNext = ref(false)
const selectedConversationId = ref('')
const selectedConversation = shallowRef<ConversationDetail | null>(null)
const conversationDetailLoading = ref(false)
const creatingConversation = ref(false)
const renaming = ref(false), renameDraft = ref(''), actionBusy = ref(false)

const turnRuntime = createTaskRuntime()
const trackedTaskId = ref('')
const cancelTurnBusy = ref(false)

let disposed = false
let detailController: AbortController | undefined

const activeAgent = computed(() => agents.value.find(a => a.id === agentId.value) || null)
const hasActiveTurn = computed(() => {
  if (!selectedConversation.value) return false
  if (selectedConversation.value.hasActiveTask) return true
  if (selectedConversation.value.turns.some(turn => !isTerminal(turn.status))) return true
  return !!trackedTaskId.value && !turnRuntime.state.settled && !isTerminal(turnRuntime.state.task?.status)
})
const isArchivedConversation = computed(() => selectedConversation.value?.status === 'ARCHIVED')
const conversationSubmitDisabled = computed(() =>
  loading.value
  || conversationDetailLoading.value
  || isArchivedConversation.value
  || hasActiveTurn.value
  || submission.busy
  || !!submission.pending
)

function formatError(err: unknown): string {
  if (err instanceof ApiError) {
    const mapped = taskFailureMessage(err.code, err.message)
    if (mapped && err.code.startsWith('CONVERSATION_')) return mapped
  }
  return message(err)
}

function queryConversationId(): string {
  const raw = route.query.conversationId
  return typeof raw === 'string' && /^[1-9][0-9]*$/.test(raw) ? raw : ''
}

function syncConversationQuery(id: string) {
  const current = queryConversationId()
  if (current === id) return
  const nextQuery = { ...route.query }
  if (id) nextQuery.conversationId = id
  else delete nextQuery.conversationId
  void router.replace({ path: route.path, query: nextQuery })
}

async function loadTasks(page = taskPage.value) {
  error.value = ''
  try {
    const result = await api.listTasks(page)
    if (!disposed) {
      tasks.value = result.items
      taskPage.value = result.page
      taskHasNext.value = result.hasNext
    }
  } catch (e) {
    if (!disposed) error.value = formatError(e)
  }
}

async function loadAgents(page = 1) {
  try {
    const result = await api.listAgents(page)
    if (!disposed) {
      agents.value = page === 1 ? result.items : [...agents.value, ...result.items]
      agentPage.value = page
      agentHasNext.value = result.hasNext
    }
  } catch (e) {
    if (!disposed) error.value = formatError(e)
  }
}

async function loadConversations(targetAgentId = agentId.value, page = 1) {
  if (!targetAgentId) {
    conversations.value = []
    conversationHasNext.value = false
    return
  }
  conversationsLoading.value = true
  try {
    const result = await conversationApi.listByAgent(targetAgentId, page)
    if (!disposed && targetAgentId === agentId.value) {
      conversations.value = page === 1 ? result.items : [...conversations.value, ...result.items]
      conversationPage.value = result.page
      conversationHasNext.value = result.hasNext
    }
  } catch (e) {
    if (!disposed) conversationError.value = formatError(e)
  } finally {
    if (!disposed) conversationsLoading.value = false
  }
}

async function openConversation(id: string, syncUrl = true) {
  detailController?.abort()
  const controller = new AbortController()
  detailController = controller
  selectedConversationId.value = id
  conversationError.value = ''
  renaming.value = false
  conversationDetailLoading.value = true
  if (syncUrl) syncConversationQuery(id)
  try {
    const detail = await conversationApi.get(id, controller.signal)
    if (disposed || controller !== detailController) return
    selectedConversation.value = detail
    if (detail.agentId && agentId.value !== detail.agentId) {
      agentId.value = detail.agentId
      void loadConversations(detail.agentId, 1)
    }
    const activeTurn = detail.turns.find(turn => !isTerminal(turn.status))
    const activeId = detail.activeTaskId || activeTurn?.taskId || ''
    if (activeId) {
      if (trackedTaskId.value !== activeId || turnRuntime.state.settled) {
        trackedTaskId.value = activeId
        void turnRuntime.open(activeId)
      }
    } else if (trackedTaskId.value && !detail.turns.some(turn => turn.taskId === trackedTaskId.value && !isTerminal(turn.status))) {
      trackedTaskId.value = ''
    }
  } catch (e) {
    if (!disposed && !controller.signal.aborted) {
      conversationError.value = formatError(e)
      selectedConversation.value = null
    }
  } finally {
    if (!disposed && controller === detailController) conversationDetailLoading.value = false
  }
}

function exitConversationMode() {
  detailController?.abort()
  selectedConversationId.value = ''
  selectedConversation.value = null
  trackedTaskId.value = ''
  renaming.value = false
  conversationError.value = ''
  syncConversationQuery('')
}

async function createNewConversation() {
  if (!agentId.value || creatingConversation.value) return
  creatingConversation.value = true
  conversationError.value = ''
  try {
    const created = await conversationApi.create(agentId.value)
    if (disposed) return
    await loadConversations(agentId.value, 1)
    await openConversation(created.conversationId)
  } catch (e) {
    if (!disposed) conversationError.value = formatError(e)
  } finally {
    if (!disposed) creatingConversation.value = false
  }
}

function startRename() {
  if (!selectedConversation.value) return
  renameDraft.value = selectedConversation.value.title
  renaming.value = true
}

async function saveRename() {
  if (!selectedConversation.value || !renameDraft.value.trim() || actionBusy.value) return
  actionBusy.value = true
  conversationError.value = ''
  try {
    const updated = await conversationApi.update(selectedConversation.value.conversationId, { title: renameDraft.value.trim() })
    if (!disposed && selectedConversation.value) {
      selectedConversation.value = { ...selectedConversation.value, title: updated.title, updatedAt: updated.updatedAt }
      renaming.value = false
      void loadConversations(agentId.value, 1)
    }
  } catch (e) {
    if (!disposed) conversationError.value = formatError(e)
  } finally {
    if (!disposed) actionBusy.value = false
  }
}

async function toggleArchive() {
  if (!selectedConversation.value || actionBusy.value) return
  actionBusy.value = true
  conversationError.value = ''
  const nextStatus = selectedConversation.value.status === 'ARCHIVED' ? 'ACTIVE' : 'ARCHIVED'
  try {
    const updated = await conversationApi.update(selectedConversation.value.conversationId, { status: nextStatus })
    if (!disposed && selectedConversation.value) {
      selectedConversation.value = { ...selectedConversation.value, status: updated.status, updatedAt: updated.updatedAt }
      void loadConversations(agentId.value, 1)
    }
  } catch (e) {
    if (!disposed) conversationError.value = formatError(e)
  } finally {
    if (!disposed) actionBusy.value = false
  }
}

async function removeConversation() {
  if (!selectedConversation.value || actionBusy.value) return
  actionBusy.value = true
  conversationError.value = ''
  const targetId = selectedConversation.value.conversationId
  try {
    await conversationApi.remove(targetId)
    if (!disposed) {
      exitConversationMode()
      await loadConversations(agentId.value, 1)
    }
  } catch (e) {
    if (!disposed) conversationError.value = formatError(e)
  } finally {
    if (!disposed) actionBusy.value = false
  }
}

async function submit(retry = false) {
  error.value = ''
  try {
    const task = retry ? await retrySubmission() : await submitTask(agentId.value, input.value)
    if (task && !disposed) await router.push(`/tasks/${task.taskId}`)
  } catch (e) {
    if (!disposed) error.value = formatError(e)
  }
}

async function submitConversationTurn(retry = false) {
  if (!selectedConversation.value) return
  conversationError.value = ''
  try {
    const task = retry
      ? await retrySubmission()
      : await submitTask(selectedConversation.value.agentId, conversationInput.value, selectedConversation.value.conversationId)
    if (task && !disposed) {
      conversationInput.value = ''
      trackedTaskId.value = task.taskId
      void turnRuntime.open(task.taskId)
      await openConversation(selectedConversation.value.conversationId, false)
      void loadConversations(selectedConversation.value.agentId, 1)
      void loadTasks(1)
    }
  } catch (e) {
    if (!disposed) conversationError.value = formatError(e)
  }
}

async function cancelActiveTurn() {
  if (cancelTurnBusy.value) return
  cancelTurnBusy.value = true
  conversationError.value = ''
  try {
    await turnRuntime.cancel()
  } catch (e) {
    if (!disposed) conversationError.value = formatError(e)
  } finally {
    if (!disposed) cancelTurnBusy.value = false
  }
}

function isTrackedTurn(turn: ConversationTurn): boolean {
  return trackedTaskId.value === turn.taskId && !turnRuntime.state.settled
}

function citationIds(turn: ConversationTurn): string[] {
  return turn.citations
    .filter((c): c is { citationId: string } => !!c && typeof c === 'object' && !Array.isArray(c) && typeof (c as Record<string, unknown>).citationId === 'string')
    .map(c => c.citationId)
}

watch(() => turnRuntime.state.settled, (settled) => {
  if (settled && selectedConversationId.value && !disposed) {
    void openConversation(selectedConversationId.value, false)
    void loadConversations(agentId.value, 1)
    void loadTasks(1)
  }
})

watch(agentId, (next, prev) => {
  if (loading.value || next === prev) return
  if (selectedConversation.value && selectedConversation.value.agentId !== next) {
    exitConversationMode()
  }
  void loadConversations(next, 1)
})

onMounted(async () => {
  await Promise.all([loadTasks(), loadAgents()])
  if (disposed) return
  const initialAgentId = submission.pending?.agentId
    || (typeof route.params.agentId === 'string' ? route.params.agentId : agents.value.find(a => a.status === 'ACTIVE')?.id || '')
  agentId.value = initialAgentId
  const initialConversationId = submission.pending?.conversationId || queryConversationId()
  if (initialAgentId) {
    await loadConversations(initialAgentId, 1)
  }
  if (!disposed && initialConversationId) {
    await openConversation(initialConversationId, false)
  }
  loading.value = false
})

onBeforeUnmount(() => {
  disposed = true
  detailController?.abort()
  turnRuntime.dispose()
})
</script>

<template>
  <div class="page-heading">
    <div>
      <div class="eyebrow">WORKSPACE</div>
      <h1>任务与会话</h1>
      <p class="muted">支持单次独立任务，或在同一 Agent 下按轮次连续追问排查。</p>
    </div>
    <div class="actions">
      <button class="secondary" @click="selectedConversationId ? openConversation(selectedConversationId, false) : loadTasks()">刷新</button>
    </div>
  </div>

  <div class="conversation-layout">
    <aside class="panel conversation-sidebar" data-testid="conversation-sidebar">
      <div class="section-label">CONVERSATIONS</div>
      <div class="sidebar-head">
        <h2>会话栏</h2>
        <button
          type="button"
          class="primary sidebar-new-btn"
          data-testid="new-conversation-btn"
          :disabled="loading || creatingConversation || !agentId || (activeAgent !== null && activeAgent.status !== 'ACTIVE')"
          @click="createNewConversation"
        >
          {{ creatingConversation ? '创建中…' : '+ 新建会话' }}
        </button>
      </div>

      <button
        type="button"
        class="conversation-item"
        :class="{ active: !selectedConversationId }"
        data-testid="single-task-mode-btn"
        @click="exitConversationMode"
      >
        <strong>单次独立任务</strong>
        <small class="muted">沿用标准任务创建与历史列表</small>
      </button>

      <div class="conversation-list" data-testid="conversation-list">
        <p v-if="!agentId" class="muted sidebar-empty">请先选择一个 Agent。</p>
        <p v-else-if="conversationsLoading && !conversations.length" class="muted sidebar-empty">正在读取会话…</p>
        <p v-else-if="!conversations.length" class="muted sidebar-empty">当前 Agent 尚无会话，点击上方新建。</p>
        <button
          v-for="item in conversations"
          :key="item.conversationId"
          type="button"
          class="conversation-item"
          :class="{ active: selectedConversationId === item.conversationId }"
          data-testid="conversation-item"
          :data-conversation-id="item.conversationId"
          @click="openConversation(item.conversationId)"
        >
          <div class="conversation-item-head">
            <strong class="break">{{ item.title }}</strong>
            <span v-if="item.hasActiveTask" class="status" data-status="RUNNING">执行中</span>
            <span v-else-if="item.status === 'ARCHIVED'" class="small-tag">已归档</span>
          </div>
          <small class="muted">共 {{ item.turnCount }} 轮 · {{ timestamp(item.updatedAt) }}</small>
        </button>
        <button
          v-if="conversationHasNext"
          type="button"
          class="text-button"
          @click="loadConversations(agentId, conversationPage + 1)"
        >
          加载更多会话
        </button>
      </div>
    </aside>

    <div v-if="selectedConversationId" class="conversation-main" data-testid="conversation-workspace">
      <section class="panel conversation-thread">
        <div class="conversation-header">
          <div class="conversation-header-title">
            <div class="section-label">MULTI-TURN CONVERSATION</div>
            <template v-if="renaming">
              <div class="rename-row">
                <input v-model="renameDraft" data-testid="conversation-rename-input" maxlength="128" />
                <button type="button" class="primary" :disabled="actionBusy || !renameDraft.trim()" @click="saveRename">保存</button>
                <button type="button" class="secondary" :disabled="actionBusy" @click="renaming = false">取消</button>
              </div>
            </template>
            <template v-else>
              <h2 data-testid="conversation-title">{{ selectedConversation?.title || '正在加载会话…' }}</h2>
            </template>
            <p v-if="selectedConversation" class="muted mono">
              #{{ selectedConversation.conversationId }} · Agent #{{ selectedConversation.agentId }} · 共 {{ selectedConversation.turnCount }} 轮
              <span class="status" :data-status="selectedConversation.status === 'ACTIVE' ? 'ACTIVE' : 'DISABLED'" style="margin-left:8px">
                {{ selectedConversation.status === 'ARCHIVED' ? '已归档' : '活跃' }}
              </span>
            </p>
          </div>
          <div v-if="selectedConversation" class="actions">
            <button type="button" class="secondary" data-testid="conversation-rename-btn" :disabled="actionBusy" @click="startRename">重命名</button>
            <button type="button" class="secondary" data-testid="conversation-archive-btn" :disabled="actionBusy" @click="toggleArchive">
              {{ isArchivedConversation ? '恢复会话' : '归档会话' }}
            </button>
            <button type="button" class="danger" data-testid="conversation-delete-btn" :disabled="actionBusy" @click="removeConversation">删除会话</button>
          </div>
        </div>

        <p v-if="conversationError || submission.error" class="error" role="alert">{{ conversationError || submission.error }}</p>
        <p v-if="conversationDetailLoading && !selectedConversation" class="empty">正在读取会话轮次…</p>

        <div v-else-if="selectedConversation" class="conversation-turns" data-testid="conversation-turns">
          <p v-if="!selectedConversation.turns.length" class="empty">还没有对话轮次。在下方输入第一个问题开始排查。</p>
          <article
            v-for="turn in selectedConversation.turns"
            :key="turn.taskId"
            class="turn-card"
            data-testid="conversation-turn"
            :data-turn-index="turn.turnIndex"
            :data-task-id="turn.taskId"
          >
            <div class="turn-card-head">
              <div class="turn-meta">
                <strong>第 {{ turn.turnIndex }} 轮</strong>
                <span class="status" :data-status="isTrackedTurn(turn) ? (turnRuntime.state.task?.status || turn.status) : turn.status" data-testid="turn-status">
                  {{ statuses[(isTrackedTurn(turn) ? (turnRuntime.state.task?.status || turn.status) : turn.status)] || turn.status }}
                </span>
                <time>{{ timestamp(turn.createdAt) }}</time>
              </div>
              <div class="turn-links">
                <RouterLink :to="`/tasks/${turn.taskId}`" class="text-button" data-testid="turn-task-link">查看任务 ↗</RouterLink>
                <RouterLink :to="`/tasks/${turn.taskId}/trace`" class="text-button" data-testid="turn-trace-link">查看 Trace ↗</RouterLink>
              </div>
            </div>

            <div class="turn-user-block">
              <span class="turn-role">用户提问</span>
              <p class="answer-text" data-testid="turn-user-input">{{ turn.userInput }}</p>
            </div>

            <div class="turn-assistant-block">
              <span class="turn-role">Agent 回复</span>
              <template v-if="isTrackedTurn(turn)">
                <div class="turn-live-bar">
                  <span class="muted">
                    阶段：{{ turnRuntime.state.task?.status === 'RUNNING' ? (phases[turnRuntime.state.task.phase || ''] || '执行中') : (statuses[turnRuntime.state.task?.status || turn.status] || '处理中') }}
                    · 连接：{{ connections[turnRuntime.state.connection] || turnRuntime.state.connection }}
                  </span>
                  <button
                    v-if="turnRuntime.state.task && !isTerminal(turnRuntime.state.task.status)"
                    type="button"
                    class="danger"
                    data-testid="cancel-active-turn-btn"
                    :disabled="cancelTurnBusy || !!turnRuntime.state.task.cancelRequestedAt"
                    @click="cancelActiveTurn"
                  >
                    {{ cancelTurnBusy ? '正在请求…' : turnRuntime.state.task.cancelRequestedAt ? '已请求取消' : '取消本轮' }}
                  </button>
                </div>
                <ApprovalCard
                  v-if="turnRuntime.state.task?.status === 'WAITING_APPROVAL' && turnRuntime.state.task.pendingApproval"
                  :approval="turnRuntime.state.task.pendingApproval"
                  :task-id="turnRuntime.state.task.taskId"
                  :disabled="cancelTurnBusy"
                  @decided="() => { if (turnRuntime.state.connection === 'stopped' || turnRuntime.state.connection === 'closed') void turnRuntime.retry() }"
                />
                <p class="answer-text" data-testid="turn-answer">{{ turnRuntime.state.answer || (turnRuntime.state.task?.status === 'WAITING_APPROVAL' ? '写工具调用等待人工审批确认…' : '任务正在执行，等待最终答案写入…') }}</p>
              </template>
              <template v-else-if="turn.finalAnswer">
                <p class="answer-text" data-testid="turn-answer">{{ turn.finalAnswer }}</p>
                <div v-if="citationIds(turn).length" class="turn-citations" data-testid="turn-citations">
                  <span v-for="cid in citationIds(turn)" :key="cid" class="citation-marker">[{{ cid }}]</span>
                </div>
              </template>
              <template v-else-if="turn.errorCode">
                <p class="error" data-testid="turn-error">{{ turn.errorCode }} · {{ taskFailureMessage(turn.errorCode, turn.errorMessage) }}</p>
              </template>
              <template v-else>
                <p class="muted" data-testid="turn-answer">
                  {{ !isTerminal(turn.status) ? '任务执行中…' : `本轮以「${statuses[turn.status] || turn.status}」结束，未生成最终答案。` }}
                </p>
              </template>
            </div>
          </article>
        </div>

        <form v-if="selectedConversation" class="conversation-composer" data-testid="conversation-composer" @submit.prevent="submitConversationTurn()">
          <p v-if="isArchivedConversation" class="notice" data-testid="conversation-archived-notice" role="status">
            该会话已归档，无法提交新轮次。可点击上方“恢复会话”重新开启。
          </p>
          <p v-else-if="hasActiveTurn" class="notice" data-testid="conversation-busy-notice" role="status">
            当前会话已有任务正在执行，请等待本轮完成后再提交下一轮。
          </p>
          <label for="conversation-input">继续向当前会话提问</label>
          <textarea
            id="conversation-input"
            v-model="conversationInput"
            data-testid="conversation-input"
            rows="4"
            placeholder="例如：先询问支付失败原因，若 Agent 追问订单号，再直接回复 order_1024。"
            :disabled="conversationSubmitDisabled"
            required
          />
          <div v-if="submission.pending && submission.pending.conversationId === selectedConversation.conversationId" class="notice" role="status">
            <strong>上次轮次提交尚待确认</strong>
            <p>继续查询原请求会复用相同的幂等键与会话关联。</p>
            <button type="button" class="primary" :disabled="submission.busy" @click="submitConversationTurn(true)">确认原提交结果</button>
            <button type="button" class="text-button" :disabled="submission.busy" @click="abandonSubmission()">放弃本地提交记录</button>
          </div>
          <button
            v-else
            class="primary wide"
            data-testid="conversation-submit-btn"
            :disabled="conversationSubmitDisabled || !conversationInput.trim()"
          >
            {{ submission.busy ? '正在提交…' : '发送下一轮 →' }}
          </button>
        </form>
      </section>
    </div>

    <div v-else class="workspace-grid">
      <section class="panel composer">
        <div class="section-label">01 / 新建任务</div>
        <h2>交给 Agent 处理</h2>
        <form @submit.prevent="submit()">
          <label for="agent">Agent</label>
          <select id="agent" v-model="agentId" :disabled="loading || submission.busy || !!submission.pending" required>
            <option value="" disabled>选择已配置的 Agent</option>
            <option v-if="agentId && !agents.some(agent => agent.id === agentId)" :value="agentId">Agent {{ agentId }}（当前列表未加载）</option>
            <option v-for="agent in agents" :key="agent.id" :value="agent.id" :disabled="agent.status !== 'ACTIVE'">{{ agent.name }}{{ agent.status !== 'ACTIVE' ? '（已停用）' : '' }}</option>
          </select>
          <button v-if="agentHasNext" type="button" class="text-button" @click="loadAgents(agentPage + 1)">加载更多 Agent</button>
          <p v-if="!loading && !agents.length" class="muted">暂无 Agent。<RouterLink to="/agents" class="text-button">创建并配置 Agent</RouterLink></p>
          <label for="user-input">任务输入</label>
          <textarea id="user-input" v-model="input" rows="7" placeholder="例如：分析订单支付失败的原因，并给出处理建议。" :disabled="submission.busy || !!submission.pending" required />
          <div v-if="submission.pending && !submission.pending.conversationId" class="notice" role="status">
            <strong>上次提交尚待确认</strong>
            <p>继续查询原请求会使用相同的幂等键和原始输入。</p>
            <button type="button" class="primary" :disabled="submission.busy" @click="submit(true)">确认原提交结果</button>
            <button type="button" class="text-button" :disabled="submission.busy" @click="abandonSubmission()">放弃本地提交记录</button>
            <p class="muted">放弃记录不会取消服务端可能已创建的任务；可先检查右侧任务列表。</p>
          </div>
          <button v-else class="primary wide" :disabled="loading || submission.busy || !agentId || !input.trim()">{{ submission.busy ? '正在提交…' : '创建任务 →' }}</button>
        </form>
        <p v-if="error || submission.error" class="error" role="alert">{{ error || submission.error }}</p>
      </section>

      <section class="panel task-list">
        <div class="section-label">02 / 我的任务</div>
        <h2>最近的执行</h2>
        <p v-if="loading" class="empty">正在读取任务…</p>
        <p v-else-if="!tasks.length" class="empty">还没有任务。从左侧提交第一个任务。</p>
        <RouterLink v-for="task in tasks" :key="task.taskId" :to="`/tasks/${task.taskId}`" class="task-row">
          <div class="task-row-head">
            <div>
              <span class="status" :data-status="task.status">{{ statuses[task.status] || task.status }}</span>
              <span v-if="task.conversation" class="small-tag">会话第 {{ task.conversation.turnIndex }} 轮</span>
            </div>
            <time>{{ timestamp(task.createdAt) }}</time>
          </div>
          <p>{{ task.userInput }}</p>
          <span class="mono muted">#{{ task.taskId }}</span>
          <span class="row-arrow" aria-hidden="true">↗</span>
        </RouterLink>
        <div class="pagination">
          <button class="secondary" :disabled="taskPage === 1" @click="loadTasks(taskPage - 1)">上一页</button>
          <span>第 {{ taskPage }} 页</span>
          <button class="secondary" :disabled="!taskHasNext" @click="loadTasks(taskPage + 1)">下一页</button>
        </div>
      </section>
    </div>
  </div>
</template>
