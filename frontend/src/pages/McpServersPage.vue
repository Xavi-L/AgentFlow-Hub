<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref } from 'vue'
import { ApiError } from '../lib/api'
import {
  buildCreateMcpServerPayload, defaultMcpServerDraft, isAdminUser, mcpApi,
  type McpServerDraft, type McpServerView, type McpSyncResult,
} from '../lib/mcp-api'
import { requestScope } from '../lib/knowledge-requests'
import { session } from '../lib/session'
import { mcpSyncActions, mcpSyncStatuses, timestamp } from '../presentation'
import type { Page } from '../lib/types'

const scope = requestScope()
const isAdmin = computed(() => isAdminUser(session.user))
const forbidden = ref(false)

const result = ref<Page<McpServerView>>()
const index = ref(1)
const loading = ref(false)
const error = ref('')
const statusFilter = ref('')
const keyword = ref('')

const actionError = ref('')
const actionNotice = ref('')
const createdServer = ref<{ id: string; serverCode: string } | null>(null)
const syncingIds = reactive(new Set<string>())
const togglingIds = reactive(new Set<string>())
const syncSummary = ref<{ serverId: string; serverCode: string; serverName: string; result: McpSyncResult } | null>(null)

const showCreate = ref(false)
const creating = ref(false)
const createError = ref('')
const draft = reactive<McpServerDraft>(defaultMcpServerDraft())

function isRowBusy(serverId: string): boolean {
  return syncingIds.has(serverId) || togglingIds.has(serverId)
}

function handleAuthError(reason: unknown): boolean {
  if (reason instanceof ApiError && (reason.status === 403 || reason.code === 'AUTH_ACCESS_DENIED')) {
    forbidden.value = true
    return true
  }
  return false
}

function notice(text: string) {
  actionError.value = ''
  actionNotice.value = text
  createdServer.value = null
}

async function refresh(target = index.value) {
  if (!isAdmin.value || forbidden.value) return
  const flight = scope.start('list')
  index.value = target
  loading.value = true
  error.value = ''
  try {
    const value = await mcpApi.listServers({
      page: target,
      pageSize: 20,
      status: statusFilter.value,
      keyword: keyword.value.trim(),
    }, flight.signal)
    if (flight.current()) result.value = value
  } catch (reason) {
    if (!flight.current()) return
    if (handleAuthError(reason)) { result.value = undefined; return }
    error.value = reason instanceof Error ? reason.message : 'MCP Server 列表暂时无法读取'
  } finally {
    if (flight.current()) loading.value = false
  }
}

async function syncTools(server: McpServerView) {
  if (!isAdmin.value || forbidden.value || isRowBusy(server.id)) return
  const flight = scope.start(`sync-${server.id}`)
  syncingIds.add(server.id)
  actionError.value = ''
  actionNotice.value = ''
  createdServer.value = null
  try {
    const value = await mcpApi.syncServer(server.id, flight.signal)
    if (!flight.current()) return
    syncSummary.value = {
      serverId: server.id, serverCode: server.serverCode, serverName: server.name, result: value,
    }
    actionNotice.value = `已同步 ${server.serverCode} 的工具列表`
    await refresh(index.value)
  } catch (reason) {
    if (!flight.current()) return
    if (handleAuthError(reason)) return
    actionError.value = reason instanceof Error ? reason.message : '工具同步失败，请稍后重试'
  } finally {
    syncingIds.delete(server.id)
  }
}

async function toggleServer(server: McpServerView) {
  if (!isAdmin.value || forbidden.value || isRowBusy(server.id)) return
  const flight = scope.start(`toggle-${server.id}`)
  togglingIds.add(server.id)
  actionError.value = ''
  actionNotice.value = ''
  createdServer.value = null
  const enable = server.status !== 'ACTIVE'
  try {
    const value = enable
      ? await mcpApi.enableServer(server.id, flight.signal)
      : await mcpApi.disableServer(server.id, flight.signal)
    if (!flight.current()) return
    const item = result.value?.items.find(candidate => candidate.id === server.id)
    if (item) Object.assign(item, value)
    notice(`${server.serverCode} 已${enable ? '启用' : '禁用'}`)
  } catch (reason) {
    if (!flight.current()) return
    if (handleAuthError(reason)) return
    actionError.value = reason instanceof Error ? reason.message : '状态更新失败，请稍后重试'
  } finally {
    togglingIds.delete(server.id)
  }
}

function openCreate() {
  if (!isAdmin.value || forbidden.value) return
  Object.assign(draft, defaultMcpServerDraft())
  createError.value = ''
  showCreate.value = true
}

function closeCreate() {
  if (creating.value) return
  showCreate.value = false
  createError.value = ''
}

async function submitCreate() {
  if (!isAdmin.value || forbidden.value || creating.value) return
  createError.value = ''
  let payload: ReturnType<typeof buildCreateMcpServerPayload>
  try {
    payload = buildCreateMcpServerPayload(draft)
  } catch (reason) {
    createError.value = reason instanceof Error ? reason.message : '请检查注册表单'
    return
  }
  const flight = scope.start('create')
  creating.value = true
  try {
    const value = await mcpApi.registerServer(payload, flight.signal)
    if (!flight.current()) return
    showCreate.value = false
    actionError.value = ''
    actionNotice.value = `已注册 ${value.serverCode}`
    createdServer.value = { id: value.id, serverCode: value.serverCode }
    await refresh(1)
  } catch (reason) {
    if (!flight.current()) return
    if (handleAuthError(reason)) return
    createError.value = reason instanceof Error ? reason.message : '注册失败，请稍后重试'
  } finally {
    if (flight.current()) creating.value = false
  }
}

onBeforeUnmount(scope.dispose)
if (isAdmin.value) void refresh()
</script>

<template>
  <template v-if="!isAdmin || forbidden">
    <section class="panel mcp-admin-only" data-testid="mcp-admin-only">
      <p class="eyebrow">MCP / 受控外部工具</p>
      <h1>仅管理员可管理 MCP Server</h1>
      <p class="muted">MCP Server 注册、同步与工具审核仅限管理员（ADMIN）操作。普通登录用户可在 Agent 详情页绑定管理员已审核启用的只读 MCP 工具。</p>
      <RouterLink to="/agents" class="secondary">前往 Agent 页面 →</RouterLink>
    </section>
  </template>

  <template v-else>
    <div class="page-heading">
      <div>
        <p class="eyebrow">MCP / 受控外部工具</p>
        <h1>MCP 工具</h1>
        <p class="muted">仅支持 Streamable HTTP 与只读工具审核，同步后默认禁用。</p>
      </div>
      <div class="actions">
        <button class="secondary" @click="refresh()">刷新列表</button>
        <button class="primary" @click="openCreate()">注册 Server</button>
      </div>
    </div>

    <section v-if="syncSummary" class="panel mcp-sync-panel" data-testid="mcp-sync-summary">
      <div class="task-row-head">
        <div>
          <h2>同步结果</h2>
          <p class="muted">目标 Server：<strong>{{ syncSummary.serverName }}</strong> <span class="mono">{{ syncSummary.serverCode }}</span></p>
        </div>
        <div class="actions">
          <button class="secondary" @click="syncSummary = null">关闭摘要</button>
          <RouterLink :to="`/mcp-servers/${syncSummary.serverId}`" class="secondary">查看 Server 详情 →</RouterLink>
        </div>
      </div>
      <p>
        <span class="status" :data-status="syncSummary.result.syncStatus">{{ mcpSyncStatuses[syncSummary.result.syncStatus] || syncSummary.result.syncStatus }}</span>
        <time>{{ timestamp(syncSummary.result.syncedAt) }}</time>
      </p>
      <p class="mcp-sync-counts">发现 {{ syncSummary.result.discoveredCount }} · 新增 {{ syncSummary.result.createdCount }} · 更新 {{ syncSummary.result.updatedCount }} · 未变 {{ syncSummary.result.unchangedCount }} · 漂移 {{ syncSummary.result.driftedCount }} · 跳过 {{ syncSummary.result.skippedCount }} · 缺失 {{ syncSummary.result.missingCount }}</p>
      <ul v-if="syncSummary.result.items.length" class="mcp-sync-items">
        <li v-for="(item, position) in syncSummary.result.items" :key="`${item.remoteToolName}-${position}`">
          <span class="mono">{{ item.remoteToolName }}</span>
          <span class="small-tag">{{ mcpSyncActions[item.action] || item.action }}</span>
          <span v-if="item.toolCode" class="mono">{{ item.toolCode }}</span>
          <span v-if="item.reason" class="muted break">{{ item.reason }}</span>
        </li>
      </ul>
    </section>

    <p v-if="actionError" class="error" role="alert">{{ actionError }}</p>
    <p v-if="actionNotice" class="notice" role="status">
      {{ actionNotice }}
      <RouterLink v-if="createdServer" :to="`/mcp-servers/${createdServer.id}`" class="text-button">查看 {{ createdServer.serverCode }} 详情 →</RouterLink>
    </p>

    <section class="panel" data-testid="mcp-server-list" :aria-busy="loading">
      <form class="mcp-filter-bar" @submit.prevent="refresh(1)">
        <div>
          <select v-model="statusFilter" aria-label="状态筛选">
            <option value="">全部</option>
            <option value="ACTIVE">已启用</option>
            <option value="DISABLED">已禁用</option>
          </select>
        </div>
        <div>
          <input v-model="keyword" aria-label="搜索关键字" placeholder="按 serverCode 或名称搜索">
        </div>
        <button type="submit" class="secondary" :disabled="loading">查询</button>
      </form>

      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <p v-else-if="loading" class="empty">正在读取 MCP Server…</p>
      <p v-else-if="!result?.items.length" class="empty">这一页还没有注册 MCP Server。点击“注册 Server”开始。</p>

      <div v-else class="mcp-table-wrap">
        <table class="mcp-table">
          <thead>
            <tr>
              <th>Server 标识 &amp; 名称</th>
              <th>传输协议</th>
              <th>状态</th>
              <th>最近同步</th>
              <th>工具数</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="server in result.items" :key="server.id" :data-mcp-server-id="server.id" :data-server-code="server.serverCode">
              <td>
                <RouterLink :to="`/mcp-servers/${server.id}`" class="mcp-server-identity">
                  <strong class="break">{{ server.name }}</strong>
                  <span class="mono muted">{{ server.serverCode }}</span>
                  <small class="mono muted">#{{ server.id }}</small>
                </RouterLink>
              </td>
              <td><span class="small-tag">STREAMABLE_HTTP</span></td>
              <td><span class="status" :data-status="server.status">{{ server.status === 'ACTIVE' ? '已启用' : '已禁用' }}</span></td>
              <td>
                <span>{{ server.lastSyncStatus ? (mcpSyncStatuses[server.lastSyncStatus] || server.lastSyncStatus) : '尚未同步' }}</span>
                <small class="muted">{{ timestamp(server.lastSyncedAt) }}</small>
                <small v-if="server.lastSyncError" class="config-warning break">{{ server.lastSyncError }}</small>
              </td>
              <td>
                <span>总 {{ server.toolCounts.total }} · 启用 {{ server.toolCounts.active }} · 禁用 {{ server.toolCounts.disabled }}</span>
                <span v-if="server.toolCounts.drifted > 0" class="tag-warning">漂移 {{ server.toolCounts.drifted }}</span>
                <span v-if="server.toolCounts.missing > 0" class="tag-warning">缺失 {{ server.toolCounts.missing }}</span>
              </td>
              <td>
                <div class="mcp-row-actions">
                  <button class="secondary" :disabled="isRowBusy(server.id)" @click="syncTools(server)">{{ syncingIds.has(server.id) ? '同步中…' : '同步工具' }}</button>
                  <button class="secondary" :disabled="isRowBusy(server.id)" @click="toggleServer(server)">{{ server.status === 'ACTIVE' ? '禁用' : '启用' }}</button>
                  <RouterLink :to="`/mcp-servers/${server.id}`" class="text-button">详情 →</RouterLink>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="pagination">
        <button class="secondary" :disabled="index === 1" @click="refresh(index - 1)">上一页</button>
        <span>第 {{ index }} 页</span>
        <button class="secondary" :disabled="!result?.hasNext" @click="refresh(index + 1)">下一页</button>
      </div>
    </section>

    <div v-if="showCreate" class="modal-backdrop" @click.self="closeCreate">
      <div class="modal-card panel" role="dialog" aria-modal="true" aria-label="注册 MCP Server" data-testid="register-mcp-server-dialog">
        <div class="task-row-head">
          <h2>注册 MCP Server</h2>
          <button class="text-button" type="button" :disabled="creating" @click="closeCreate">关闭</button>
        </div>
        <form @submit.prevent="submitCreate">
          <label for="mcp-server-code">serverCode</label>
          <input id="mcp-server-code" v-model="draft.serverCode" autocomplete="off" placeholder="例如：demo_pay" :disabled="creating">
          <label for="mcp-name">名称</label>
          <input id="mcp-name" v-model="draft.name" autocomplete="off" placeholder="例如：演示支付工具" :disabled="creating">
          <label for="mcp-description">描述（选填）</label>
          <textarea id="mcp-description" v-model="draft.description" rows="3" :disabled="creating" placeholder="说明该 MCP Server 的用途与数据边界"></textarea>
          <label for="mcp-transport">传输协议</label>
          <input id="mcp-transport" :value="draft.transportType" disabled>
          <p class="form-hint muted">V1.0 仅支持 Streamable HTTP，不支持 stdio 子进程。</p>
          <label for="mcp-endpoint">endpointUrl</label>
          <input id="mcp-endpoint" v-model="draft.endpointUrl" autocomplete="off" placeholder="http://127.0.0.1:18081/mcp" :disabled="creating">
          <label for="mcp-auth-type">鉴权方式</label>
          <select id="mcp-auth-type" v-model="draft.authType" :disabled="creating">
            <option value="NONE">NONE</option>
            <option value="BEARER_TOKEN">BEARER_TOKEN</option>
            <option value="API_KEY_HEADER">API_KEY_HEADER</option>
          </select>
          <template v-if="draft.authType === 'API_KEY_HEADER'">
            <label for="mcp-auth-header">鉴权 Header 名</label>
            <input id="mcp-auth-header" v-model="draft.authHeaderName" autocomplete="off" placeholder="X-API-Key" :disabled="creating">
          </template>
          <template v-if="draft.authType !== 'NONE'">
            <label for="mcp-secret-ref">密钥引用 (secretRef)</label>
            <input id="mcp-secret-ref" v-model="draft.secretRef" autocomplete="off" placeholder="agentflow.mcp.secrets.demo_token" :disabled="creating">
            <p class="form-hint muted">仅填写服务端配置引用名（agentflow.mcp.secrets.* 或 AGENTFLOW_MCP_SECRET_*），切勿输入明文密钥。</p>
          </template>
          <label for="mcp-timeout">超时时间 (ms)</label>
          <input id="mcp-timeout" v-model="draft.timeoutMs" inputmode="numeric" autocomplete="off" :disabled="creating">
          <label for="mcp-max-tools">最大工具数</label>
          <input id="mcp-max-tools" v-model="draft.maxTools" inputmode="numeric" autocomplete="off" :disabled="creating">
          <p v-if="createError" class="error" role="alert">{{ createError }}</p>
          <div class="modal-actions">
            <button type="button" class="secondary" :disabled="creating" @click="closeCreate">取消</button>
            <button type="submit" class="primary" :disabled="creating">{{ creating ? '正在注册…' : '确认注册' }}</button>
          </div>
        </form>
      </div>
    </div>
  </template>
</template>
