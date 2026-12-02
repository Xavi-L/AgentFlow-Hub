<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ApiError } from '../lib/api'
import {
  buildUpdateMcpServerPayload, defaultMcpServerDraft, draftFromMcpServer, isAdminUser, mcpApi,
  type McpServerDraft, type McpServerView, type McpSyncResult, type McpToolView,
} from '../lib/mcp-api'
import { requestScope } from '../lib/knowledge-requests'
import { resourceId } from '../lib/sequence'
import { session } from '../lib/session'
import { mcpSyncActions, mcpSyncStatuses, pretty, timestamp } from '../presentation'

const serverId = String(useRoute().params.serverId)
const scope = requestScope()
const isAdmin = computed(() => isAdminUser(session.user))
const forbidden = ref(false)
const canManage = computed(() => isAdmin.value && !forbidden.value)

const server = ref<McpServerView>()
const tools = ref<McpToolView[]>([])
const loading = ref(false)
const loadError = ref('')
const actionError = ref('')
const actionNotice = ref('')

const syncing = ref(false)
const statusBusy = ref(false)
const syncReport = ref<McpSyncResult | null>(null)

const editing = ref(false)
const saving = ref(false)
const editError = ref('')
const editDraft = reactive<McpServerDraft>(defaultMcpServerDraft())

const toolBusyIds = reactive(new Set<string>())

let valid = true
try { resourceId(serverId) } catch {
  valid = false
  loadError.value = 'MCP Server 地址无效'
}

function isToolBusy(toolId: string): boolean {
  return toolBusyIds.has(toolId)
}

function handleAuthError(reason: unknown): boolean {
  if (reason instanceof ApiError && (reason.status === 403 || reason.code === 'AUTH_ACCESS_DENIED')) {
    forbidden.value = true
    return true
  }
  return false
}

function errorText(reason: unknown, fallback: string): string {
  return reason instanceof Error ? reason.message : fallback
}

/** Read the server and its tools together so the cards never diverge from toolCounts. */
async function readDetail(silent = false) {
  if (!valid || !canManage.value) return
  const flight = scope.start('detail')
  if (!silent) loading.value = true
  loadError.value = ''
  try {
    const [serverValue, toolValues] = await Promise.all([
      mcpApi.getServer(serverId, flight.signal),
      mcpApi.listServerTools(serverId, flight.signal),
    ])
    if (!flight.current()) return
    server.value = serverValue
    tools.value = toolValues
  } catch (reason) {
    if (!flight.current()) return
    if (handleAuthError(reason)) {
      server.value = undefined
      tools.value = []
      return
    }
    loadError.value = errorText(reason, 'MCP Server 详情暂时无法读取')
  } finally {
    if (flight.current()) loading.value = false
  }
}

function refresh() {
  void readDetail()
}

async function toggleStatus() {
  if (!canManage.value || !server.value || statusBusy.value) return
  const flight = scope.start('status')
  statusBusy.value = true
  actionError.value = ''
  actionNotice.value = ''
  const enable = server.value.status !== 'ACTIVE'
  try {
    const value = enable
      ? await mcpApi.enableServer(serverId, flight.signal)
      : await mcpApi.disableServer(serverId, flight.signal)
    if (!flight.current()) return
    server.value = value
    actionNotice.value = `${value.serverCode} 已${enable ? '启用' : '禁用'}`
  } catch (reason) {
    if (!flight.current()) return
    if (handleAuthError(reason)) return
    actionError.value = errorText(reason, '状态更新失败，请稍后重试')
  } finally {
    if (flight.current()) statusBusy.value = false
  }
}

async function syncTools() {
  if (!canManage.value || !server.value || syncing.value) return
  const current = server.value
  const flight = scope.start('sync')
  syncing.value = true
  actionError.value = ''
  actionNotice.value = ''
  try {
    const value = await mcpApi.syncServer(serverId, flight.signal)
    if (!flight.current()) return
    syncReport.value = value
    actionNotice.value = `已同步 ${current.serverCode} 的工具列表`
    await readDetail(true)
  } catch (reason) {
    if (!flight.current()) return
    if (handleAuthError(reason)) return
    actionError.value = errorText(reason, '工具同步失败，请稍后重试')
  } finally {
    if (flight.current()) syncing.value = false
  }
}

function toggleEdit() {
  if (!server.value) return
  if (editing.value) {
    editing.value = false
    editError.value = ''
    return
  }
  Object.assign(editDraft, draftFromMcpServer(server.value))
  editError.value = ''
  editing.value = true
}

async function submitEdit() {
  if (!canManage.value || !server.value || saving.value) return
  editError.value = ''
  let payload: ReturnType<typeof buildUpdateMcpServerPayload>
  try {
    payload = buildUpdateMcpServerPayload(editDraft, server.value)
  } catch (reason) {
    editError.value = errorText(reason, '请检查配置表单')
    return
  }
  const flight = scope.start('edit')
  saving.value = true
  actionError.value = ''
  actionNotice.value = ''
  try {
    const value = await mcpApi.updateServer(serverId, payload, flight.signal)
    if (!flight.current()) return
    server.value = value
    editing.value = false
    actionNotice.value = `已更新 ${value.serverCode} 配置`
  } catch (reason) {
    if (!flight.current()) return
    if (handleAuthError(reason)) return
    editError.value = errorText(reason, '保存失败，请稍后重试')
  } finally {
    if (flight.current()) saving.value = false
  }
}

async function mutateTool(
  tool: McpToolView,
  lane: string,
  action: (signal: AbortSignal) => Promise<McpToolView>,
  notice: string,
) {
  if (!canManage.value || isToolBusy(tool.id)) return
  const flight = scope.start(lane)
  toolBusyIds.add(tool.id)
  actionError.value = ''
  actionNotice.value = ''
  try {
    await action(flight.signal)
    if (!flight.current()) return
    actionNotice.value = notice
    await readDetail(true)
  } catch (reason) {
    if (!flight.current()) return
    if (handleAuthError(reason)) return
    actionError.value = errorText(reason, '工具审核操作失败，请稍后重试')
  } finally {
    toolBusyIds.delete(tool.id)
  }
}

function canEnableTool(tool: McpToolView): boolean {
  return server.value?.status === 'ACTIVE'
    && tool.readonly && !tool.schemaDrifted && !tool.remoteMissing
}

function toolDisabledReason(tool: McpToolView): string {
  const reasons: string[] = []
  if (server.value?.status !== 'ACTIVE') reasons.push('Server 已禁用')
  if (tool.schemaDrifted) reasons.push('存在未确认漂移')
  if (tool.remoteMissing) reasons.push('远端缺失')
  if (!tool.readonly) reasons.push('非只读')
  return reasons.length ? `不可启用：${reasons.join('；')}` : ''
}

function enableTool(tool: McpToolView) {
  if (!canEnableTool(tool)) return
  void mutateTool(tool, `tool-${tool.id}-enable`, signal => mcpApi.enableTool(tool.id, signal), `${tool.toolCode} 已启用`)
}

function disableTool(tool: McpToolView) {
  void mutateTool(tool, `tool-${tool.id}-disable`, signal => mcpApi.disableTool(tool.id, signal), `${tool.toolCode} 已禁用`)
}

function acceptToolDrift(tool: McpToolView) {
  void mutateTool(tool, `tool-${tool.id}-accept`, signal => mcpApi.acceptToolDrift(tool.id, signal), `${tool.toolCode} 已采纳漂移，仍需审核启用`)
}

onBeforeUnmount(scope.dispose)
if (valid && isAdmin.value) void readDetail()
</script>

<template>
  <RouterLink to="/mcp-servers" class="back-link">← MCP Server 列表</RouterLink>

  <template v-if="!isAdmin || forbidden">
    <section class="panel mcp-admin-only" data-testid="mcp-admin-only">
      <p class="eyebrow">MCP / 受控外部工具</p>
      <h1>仅管理员可管理 MCP Server</h1>
      <p class="muted">MCP Server 注册、同步与工具审核仅限管理员（ADMIN）操作。普通登录用户可在 Agent 详情页绑定管理员已审核启用的只读 MCP 工具。</p>
      <RouterLink to="/agents" class="secondary">前往 Agent 页面 →</RouterLink>
    </section>
  </template>

  <template v-else>
    <p v-if="!valid" class="error" role="alert">MCP Server 地址无效</p>

    <template v-else>
      <div class="page-heading">
        <div>
          <p class="eyebrow">MCP SERVER / 同步与工具审核</p>
          <h1 class="break">{{ server?.name || 'MCP Server 详情' }}</h1>
          <p class="mono muted">{{ server?.serverCode ? `${server.serverCode} · #${serverId}` : `#${serverId}` }}</p>
        </div>
        <div class="actions">
          <button class="secondary" :disabled="loading" @click="refresh()">刷新</button>
          <button class="primary" :disabled="syncing || !server" @click="syncTools()">{{ syncing ? '同步中…' : '同步工具' }}</button>
          <button class="secondary" :disabled="!server" @click="toggleEdit()">编辑配置</button>
          <button
            :class="server?.status === 'ACTIVE' ? 'danger' : 'secondary'"
            :disabled="statusBusy || !server"
            @click="toggleStatus()"
          >{{ server?.status === 'ACTIVE' ? '禁用 Server' : '启用 Server' }}</button>
        </div>
      </div>

      <p v-if="loadError" class="error" role="alert">{{ loadError }}</p>
      <p v-if="actionError" class="error" role="alert">{{ actionError }}</p>
      <p v-if="actionNotice" class="notice" role="status">{{ actionNotice }}</p>

      <p v-if="!server && loading" class="empty">正在读取 MCP Server…</p>

      <section v-if="server" class="panel" data-testid="mcp-server-overview">
        <div class="task-row-head">
          <div>
            <h2 class="break">{{ server.name }}</h2>
            <p class="mono muted">{{ server.serverCode }}</p>
          </div>
          <span class="status" :data-status="server.status">{{ server.status === 'ACTIVE' ? '已启用' : '已禁用' }}</span>
        </div>
        <p class="form-hint muted">禁用 Server 会立即阻断运行期对该 Server 下所有 MCP 工具的调用与缓存复用；新同步工具默认禁用，需审核后启用。</p>
        <dl class="config-grid mcp-overview-grid">
          <div><dt>传输协议</dt><dd class="mono">{{ server.transportType }}</dd></div>
          <div><dt>端点地址（仅管理员可见）</dt><dd class="mono break">{{ server.endpointUrl }}</dd></div>
          <div>
            <dt>鉴权方式</dt>
            <dd>
              <span class="mono">{{ server.authType }}</span>
              <template v-if="server.authType === 'API_KEY_HEADER'"> · Header 名 <span class="mono">{{ server.authHeaderName || '—' }}</span></template>
            </dd>
          </div>
          <div><dt>密钥引用状态</dt><dd>{{ server.hasSecretRef ? '已配置服务端密钥引用（不回显值）' : '未配置' }}</dd></div>
          <div><dt>超时与工具上限</dt><dd>{{ server.timeoutMs }} ms / 最多 {{ server.maxTools }} 个工具</dd></div>
          <div>
            <dt>最近同步</dt>
            <dd>
              {{ server.lastSyncStatus ? (mcpSyncStatuses[server.lastSyncStatus] || server.lastSyncStatus) : '尚未同步' }}
              · <span class="muted">{{ timestamp(server.lastSyncedAt) }}</span>
            </dd>
          </div>
          <div><dt>工具统计</dt><dd>总 {{ server.toolCounts.total }} · 启用 {{ server.toolCounts.active }} · 禁用 {{ server.toolCounts.disabled }} · 漂移 {{ server.toolCounts.drifted }} · 缺失 {{ server.toolCounts.missing }}</dd></div>
          <div><dt>描述</dt><dd class="break">{{ server.description || '暂无描述' }}</dd></div>
        </dl>
        <p v-if="server.lastSyncError" class="error" role="alert">最近同步错误：{{ server.lastSyncError }}</p>
      </section>

      <section v-if="editing && server" class="panel" data-testid="edit-mcp-server-form">
        <h2>编辑 Server 配置</h2>
        <form @submit.prevent="submitEdit">
          <label for="mcp-edit-server-code">serverCode</label>
          <input id="mcp-edit-server-code" :value="editDraft.serverCode" disabled>
          <label for="mcp-edit-name">名称</label>
          <input id="mcp-edit-name" v-model="editDraft.name" autocomplete="off" :disabled="saving">
          <label for="mcp-edit-description">描述（选填）</label>
          <textarea id="mcp-edit-description" v-model="editDraft.description" rows="3" :disabled="saving" placeholder="说明该 MCP Server 的用途与数据边界"></textarea>
          <label for="mcp-edit-transport">传输协议</label>
          <input id="mcp-edit-transport" :value="editDraft.transportType" disabled>
          <p class="form-hint muted">V1.0 仅支持 Streamable HTTP，不支持 stdio 子进程。</p>
          <label for="mcp-edit-endpoint">endpointUrl</label>
          <input id="mcp-edit-endpoint" v-model="editDraft.endpointUrl" autocomplete="off" :disabled="saving">
          <label for="mcp-edit-auth-type">鉴权方式</label>
          <select id="mcp-edit-auth-type" v-model="editDraft.authType" :disabled="saving">
            <option value="NONE">NONE</option>
            <option value="BEARER_TOKEN">BEARER_TOKEN</option>
            <option value="API_KEY_HEADER">API_KEY_HEADER</option>
          </select>
          <template v-if="editDraft.authType === 'API_KEY_HEADER'">
            <label for="mcp-edit-auth-header">鉴权 Header 名</label>
            <input id="mcp-edit-auth-header" v-model="editDraft.authHeaderName" autocomplete="off" placeholder="X-API-Key" :disabled="saving">
          </template>
          <template v-if="editDraft.authType !== 'NONE'">
            <label for="mcp-edit-secret-ref">密钥引用 (secretRef)</label>
            <input id="mcp-edit-secret-ref" v-model="editDraft.secretRef" autocomplete="off" placeholder="agentflow.mcp.secrets.demo_token" :disabled="saving">
            <p v-if="server.hasSecretRef && editDraft.authType === server.authType" class="form-hint muted">留空将保留服务端已配置的密钥引用；仅填写新引用名时替换。</p>
            <p v-else class="form-hint muted">仅填写服务端配置引用名（agentflow.mcp.secrets.* 或 AGENTFLOW_MCP_SECRET_*），切勿输入明文密钥。</p>
          </template>
          <label for="mcp-edit-timeout">超时时间 (ms)</label>
          <input id="mcp-edit-timeout" v-model="editDraft.timeoutMs" inputmode="numeric" autocomplete="off" :disabled="saving">
          <label for="mcp-edit-max-tools">最大工具数</label>
          <input id="mcp-edit-max-tools" v-model="editDraft.maxTools" inputmode="numeric" autocomplete="off" :disabled="saving">
          <p v-if="editError" class="error" role="alert">{{ editError }}</p>
          <div class="actions">
            <button type="button" class="secondary" :disabled="saving" @click="toggleEdit()">取消</button>
            <button type="submit" class="primary" :disabled="saving">{{ saving ? '正在保存…' : '保存配置' }}</button>
          </div>
        </form>
      </section>

      <section v-if="syncReport" class="panel mcp-sync-panel" data-testid="mcp-sync-report">
        <div class="task-row-head">
          <div>
            <h2>最近一次同步报告</h2>
            <p class="muted">{{ timestamp(syncReport.syncedAt) }}</p>
          </div>
          <span class="status" :data-status="syncReport.syncStatus">{{ mcpSyncStatuses[syncReport.syncStatus] || syncReport.syncStatus }}</span>
        </div>
        <p class="mcp-sync-counts">发现 {{ syncReport.discoveredCount }} · 新增 {{ syncReport.createdCount }} · 更新 {{ syncReport.updatedCount }} · 未变 {{ syncReport.unchangedCount }} · 漂移 {{ syncReport.driftedCount }} · 跳过 {{ syncReport.skippedCount }} · 缺失 {{ syncReport.missingCount }}</p>
        <ul v-if="syncReport.items.length" class="mcp-sync-items">
          <li v-for="(item, position) in syncReport.items" :key="`${item.remoteToolName}-${position}`">
            <span class="mono">{{ item.remoteToolName }}</span>
            <span class="small-tag">{{ mcpSyncActions[item.action] || item.action }}</span>
            <span v-if="item.toolCode" class="mono">{{ item.toolCode }}</span>
            <span v-if="item.status" class="status" :data-status="item.status">{{ item.status }}</span>
            <span v-if="item.readonly !== null" class="small-tag">{{ item.readonly ? 'READ_ONLY' : '非只读' }}</span>
            <span v-if="item.schemaDrifted" class="small-tag tag-warning">Schema 已漂移</span>
            <span v-if="item.reason" class="muted break">{{ item.reason }}</span>
          </li>
        </ul>
        <p v-else class="empty">该次同步没有发现任何远端工具。</p>
      </section>

      <section v-if="server" class="panel" data-testid="mcp-server-tools" :aria-busy="loading">
        <div class="task-row-head">
          <h2>映射工具 <span class="small-tag">{{ tools.length }}</span></h2>
        </div>
        <p v-if="!tools.length" class="empty">尚未同步到任何 MCP 工具，点击上方“同步工具”拉取远端工具定义。</p>

        <article
          v-for="tool in tools"
          :key="tool.id"
          class="mcp-tool-card"
          :data-mcp-tool-id="tool.id"
          :data-tool-code="tool.toolCode"
        >
          <div class="task-row-head">
            <div class="break">
              <strong class="mono">{{ tool.toolCode }}</strong><span v-if="tool.name" class="muted"> · {{ tool.name }}</span>
            </div>
            <div class="mcp-row-actions">
              <span class="status" :data-status="tool.status">{{ tool.status === 'ACTIVE' ? '已启用' : '已禁用' }}</span>
              <span class="small-tag tag-readonly">{{ tool.readonly ? 'READ_ONLY' : '非只读（禁止启用）' }}</span>
              <span v-if="tool.schemaDrifted" class="small-tag tag-warning" data-testid="tool-drift-badge">Schema 已漂移</span>
              <span v-if="tool.remoteMissing" class="small-tag tag-warning" data-testid="tool-missing-badge">远端缺失</span>
            </div>
          </div>

          <dl class="config-grid mcp-overview-grid">
            <div><dt>远端名</dt><dd class="mono">{{ tool.remoteToolName || '—' }}</dd></div>
            <div><dt>版本</dt><dd class="mono">{{ tool.implementationVersion || '—' }}</dd></div>
            <div><dt>超时</dt><dd>{{ tool.timeoutMs }} ms</dd></div>
            <div><dt>重试</dt><dd>{{ tool.retryCount }}</dd></div>
            <div><dt>最近同步</dt><dd>{{ timestamp(tool.lastSyncedAt) }}</dd></div>
            <div><dt>描述</dt><dd class="break">{{ tool.description || '暂无描述' }}</dd></div>
          </dl>

          <p v-if="tool.schemaDrifted && tool.pendingRemoteSchema" class="notice">检测到远端 Schema 或描述变更，工具已自动降级禁用。请核对下方待采纳 Schema 后点击“采纳漂移”，采纳后仍保持禁用，需再次审核启用。</p>
          <p v-else-if="tool.schemaDrifted" class="error" role="alert">远端工具定义不再满足只读或受控 Schema 安全契约，已降级禁用且不可采纳，需远端恢复合规定义后重新同步。</p>
          <p v-if="tool.remoteMissing" class="notice">最近一次同步未在远端发现该工具，已保留审计记录并禁用；需远端恢复后重新同步。</p>

          <div class="mcp-row-actions">
            <button
              v-if="tool.schemaDrifted && tool.pendingRemoteSchema"
              class="secondary"
              data-testid="accept-drift-btn"
              :disabled="isToolBusy(tool.id)"
              @click="acceptToolDrift(tool)"
            >采纳漂移</button>
            <template v-if="tool.status !== 'ACTIVE'">
              <button
                class="primary"
                data-testid="enable-tool-btn"
                :disabled="isToolBusy(tool.id) || !canEnableTool(tool)"
                @click="enableTool(tool)"
              >启用工具</button>
              <small v-if="!canEnableTool(tool)" class="muted">{{ toolDisabledReason(tool) }}</small>
            </template>
            <button
              v-else
              class="danger"
              data-testid="disable-tool-btn"
              :disabled="isToolBusy(tool.id)"
              @click="disableTool(tool)"
            >禁用工具</button>
          </div>

          <details>
            <summary>查看当前 inputSchema</summary>
            <pre>{{ pretty(tool.inputSchema) }}</pre>
          </details>
          <details v-if="tool.pendingRemoteSchema">
            <summary>查看待采纳 Schema（漂移）</summary>
            <p v-if="tool.pendingRemoteDescription" class="muted">待采纳描述：{{ tool.pendingRemoteDescription }}</p>
            <pre>{{ pretty(tool.pendingRemoteSchema) }}</pre>
          </details>
        </article>
      </section>
    </template>
  </template>
</template>
