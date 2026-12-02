import { ApiError, request } from './api'
import { resourceId, sequence } from './sequence'
import type { Page } from './types'

export type McpTransportType = 'STREAMABLE_HTTP'
export type McpAuthType = 'NONE' | 'BEARER_TOKEN' | 'API_KEY_HEADER'
export type McpServerStatus = 'ACTIVE' | 'DISABLED'
export type McpSyncStatus = 'SUCCESS' | 'PARTIAL' | 'FAILED'

export interface McpToolCounts {
  total: number; active: number; disabled: number; drifted: number; missing: number
}

export interface McpServerView {
  id: string; serverCode: string; name: string; description: string
  transportType: McpTransportType; endpointUrl: string
  authType: McpAuthType; authHeaderName: string | null; hasSecretRef: boolean
  timeoutMs: number; maxTools: number; status: McpServerStatus
  lastSyncedAt: string | null; lastSyncStatus: McpSyncStatus | null; lastSyncError: string | null
  createdAt: string; updatedAt: string; toolCounts: McpToolCounts
}

export interface McpToolView {
  id: string; mcpServerId: string; toolCode: string; name: string; description: string; type: string
  remoteToolName: string | null; status: string; readonly: boolean
  schemaDrifted: boolean; remoteMissing: boolean
  implementationVersion: string | null; remoteSchemaHash: string | null
  pendingRemoteSchemaHash: string | null; inputSchema: unknown; pendingRemoteSchema: unknown
  pendingRemoteDescription: string | null; timeoutMs: number; retryCount: number
  lastSyncedAt: string | null; createdAt: string; updatedAt: string
}

export interface McpSyncItemView {
  remoteToolName: string; toolId: string | null; toolCode: string | null; action: string
  status: string | null; readonly: boolean | null; schemaDrifted: boolean | null; reason: string | null
}

export interface McpSyncResult {
  syncedAt: string; syncStatus: McpSyncStatus; discoveredCount: number
  createdCount: number; updatedCount: number; unchangedCount: number
  driftedCount: number; skippedCount: number; missingCount: number; items: McpSyncItemView[]
}

export interface CreateMcpServerPayload {
  serverCode: string; name: string; description: string
  transportType: McpTransportType; endpointUrl: string
  authType: McpAuthType; authHeaderName: string | null; secretRef: string | null
  timeoutMs: number; maxTools: number
}

export interface UpdateMcpServerPayload {
  serverCode?: string; name: string; description: string
  transportType: McpTransportType; endpointUrl: string
  authType?: McpAuthType; authHeaderName?: string | null; secretRef?: string | null
  timeoutMs: number; maxTools: number
}

export interface McpServerDraft {
  serverCode: string; name: string; description: string
  transportType: McpTransportType; endpointUrl: string
  authType: McpAuthType; authHeaderName: string; secretRef: string
  timeoutMs: string; maxTools: string
}

const SERVER_CODE_PATTERN = /^[a-z][a-z0-9_-]{1,63}$/
const HEADER_NAME_PATTERN = /^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}$/
const PLATFORM_SECRET_PATTERN = /^agentflow\.mcp\.secrets\.[A-Za-z0-9][A-Za-z0-9._-]{0,95}$/
const ENV_SECRET_PATTERN = /^AGENTFLOW_MCP_SECRET_[A-Z0-9_]{1,96}$/
const AUTH_TYPES: readonly McpAuthType[] = ['NONE', 'BEARER_TOKEN', 'API_KEY_HEADER']
const SERVER_STATUSES: readonly McpServerStatus[] = ['ACTIVE', 'DISABLED']
const SYNC_STATUSES: readonly McpSyncStatus[] = ['SUCCESS', 'PARTIAL', 'FAILED']
const FORBIDDEN_HEADERS = new Set([
  'host', 'content-length', 'transfer-encoding', 'connection', 'authorization',
  'content-type', 'accept', 'mcp-session-id', 'mcp-protocol-version',
])
const MIN_TIMEOUT_MS = 500
const MAX_TIMEOUT_MS = 30000
const MIN_MAX_TOOLS = 1
const MAX_MAX_TOOLS = 100
const MAX_NAME_LENGTH = 128
const MAX_DESCRIPTION_LENGTH = 2000
const MAX_ENDPOINT_LENGTH = 512

export function isAdminUser(user?: { role?: string | null } | null): boolean {
  return user?.role?.toUpperCase() === 'ADMIN'
}

export function defaultMcpServerDraft(): McpServerDraft {
  return {
    serverCode: '', name: '', description: '', transportType: 'STREAMABLE_HTTP', endpointUrl: '',
    authType: 'NONE', authHeaderName: '', secretRef: '', timeoutMs: '5000', maxTools: '32',
  }
}

/** Never fabricate or echo a secret: the server only exposes hasSecretRef. */
export function draftFromMcpServer(server: McpServerView): McpServerDraft {
  return {
    serverCode: server.serverCode, name: server.name, description: server.description,
    transportType: server.transportType, endpointUrl: server.endpointUrl,
    authType: server.authType, authHeaderName: server.authHeaderName ?? '', secretRef: '',
    timeoutMs: String(server.timeoutMs), maxTools: String(server.maxTools),
  }
}

function validEndpoint(raw: string): string {
  const endpoint = raw.trim()
  if (!endpoint || endpoint.length > MAX_ENDPOINT_LENGTH) return 'endpointUrl 必填，最多 512 个字符'
  if (endpoint.includes('?') || endpoint.includes('#')) return 'endpointUrl 不能包含查询参数或片段'
  let url: URL
  try { url = new URL(endpoint) } catch {
    return 'endpointUrl 必须为合法的 http(s) 地址，且不能包含用户信息、查询参数或片段'
  }
  if ((url.protocol !== 'http:' && url.protocol !== 'https:') || !url.hostname
    || url.username || url.password || url.search || url.hash) {
    return 'endpointUrl 必须为合法的 http(s) 地址，且不能包含用户信息、查询参数或片段'
  }
  return ''
}

export function validateMcpServerDraft(
  draft: McpServerDraft,
  options: { mode: 'create' | 'edit'; existing?: McpServerView } = { mode: 'create' },
): string {
  const serverCode = draft.serverCode.trim()
  if (options.mode === 'create') {
    if (!SERVER_CODE_PATTERN.test(serverCode) || serverCode.includes('__')) {
      return 'serverCode 必须匹配 ^[a-z][a-z0-9_-]{1,63}$ 且不能包含双下划线'
    }
  } else if (options.existing && serverCode !== options.existing.serverCode) {
    return 'serverCode 创建后不可修改'
  }
  const name = draft.name.trim()
  if (!name || name.length > MAX_NAME_LENGTH) return '名称必填，最多 128 个字符'
  if (draft.description.length > MAX_DESCRIPTION_LENGTH) return '描述最多 2000 个字符'
  if (draft.transportType !== 'STREAMABLE_HTTP') return '传输类型仅支持 STREAMABLE_HTTP'
  const endpointError = validEndpoint(draft.endpointUrl)
  if (endpointError) return endpointError
  const timeoutMs = draft.timeoutMs.trim()
  if (!/^\d+$/.test(timeoutMs) || Number(timeoutMs) < MIN_TIMEOUT_MS || Number(timeoutMs) > MAX_TIMEOUT_MS) {
    return 'timeoutMs 必须为 500–30000 的整数'
  }
  const maxTools = draft.maxTools.trim()
  if (!/^\d+$/.test(maxTools) || Number(maxTools) < MIN_MAX_TOOLS || Number(maxTools) > MAX_MAX_TOOLS) {
    return 'maxTools 必须为 1–100 的整数'
  }
  if (!AUTH_TYPES.includes(draft.authType)) return 'authType 仅支持 NONE、BEARER_TOKEN 或 API_KEY_HEADER'
  if (draft.authType === 'API_KEY_HEADER') {
    const headerName = draft.authHeaderName.trim()
    if (!HEADER_NAME_PATTERN.test(headerName)) return 'authHeaderName 必须是合法的请求头名称'
    if (FORBIDDEN_HEADERS.has(headerName.toLowerCase())) return 'authHeaderName 不允许使用受保护的请求头'
  }
  const secretRef = draft.secretRef.trim()
  const authChanged = draft.authType !== options.existing?.authType
  const secretRequired = draft.authType !== 'NONE'
    && (options.mode === 'create' || authChanged || !options.existing?.hasSecretRef)
  if (secretRequired && !secretRef) return '当前鉴权配置需要填写 secretRef'
  if (draft.authType !== 'NONE' && secretRef
    && !PLATFORM_SECRET_PATTERN.test(secretRef) && !ENV_SECRET_PATTERN.test(secretRef)) {
    return 'secretRef 必须以 agentflow.mcp.secrets. 或 AGENTFLOW_MCP_SECRET_ 开头，且格式合法'
  }
  return ''
}

export function buildCreateMcpServerPayload(draft: McpServerDraft): CreateMcpServerPayload {
  const error = validateMcpServerDraft(draft, { mode: 'create' })
  if (error) throw new ApiError(error, 400, 'COMMON_PARAM_INVALID')
  const authType = draft.authType
  return {
    serverCode: draft.serverCode.trim(), name: draft.name.trim(), description: draft.description,
    transportType: 'STREAMABLE_HTTP', endpointUrl: draft.endpointUrl.trim(), authType,
    authHeaderName: authType === 'API_KEY_HEADER' ? draft.authHeaderName.trim() : null,
    secretRef: authType === 'NONE' ? null : draft.secretRef.trim(),
    timeoutMs: Number(draft.timeoutMs.trim()), maxTools: Number(draft.maxTools.trim()),
  }
}

export function buildUpdateMcpServerPayload(draft: McpServerDraft, existing: McpServerView): UpdateMcpServerPayload {
  const error = validateMcpServerDraft(draft, { mode: 'edit', existing })
  if (error) throw new ApiError(error, 400, 'COMMON_PARAM_INVALID')
  const payload: UpdateMcpServerPayload = {
    serverCode: existing.serverCode, name: draft.name.trim(), description: draft.description,
    transportType: 'STREAMABLE_HTTP', endpointUrl: draft.endpointUrl.trim(),
    timeoutMs: Number(draft.timeoutMs.trim()), maxTools: Number(draft.maxTools.trim()),
  }
  const secretRef = draft.secretRef.trim()
  if (draft.authType === existing.authType && !secretRef) {
    // Omit all auth keys so the server's resolveUpdateAuth retains the persisted secretRef.
    if (draft.authType === 'API_KEY_HEADER' && draft.authHeaderName.trim() !== (existing.authHeaderName ?? '')) {
      payload.authHeaderName = draft.authHeaderName.trim()
    }
    return payload
  }
  if (draft.authType === 'NONE') {
    payload.authType = 'NONE'
    payload.authHeaderName = null
    payload.secretRef = null
    return payload
  }
  payload.authType = draft.authType
  payload.authHeaderName = draft.authType === 'API_KEY_HEADER' ? draft.authHeaderName.trim() : null
  payload.secretRef = secretRef
  return payload
}

function checked<T>(value: T, validate: (value: T) => void, write = false): T {
  try { validate(value); return value } catch {
    throw new ApiError('服务器响应无法确认，请读回核对最新记录', 0, 'INVALID_RESPONSE', write)
  }
}

const nonNegativeInteger = (value: unknown): value is number =>
  typeof value === 'number' && Number.isSafeInteger(value) && value >= 0

function counts(value: McpToolCounts): void {
  if (!value || typeof value !== 'object'
    || !nonNegativeInteger(value.total) || !nonNegativeInteger(value.active)
    || !nonNegativeInteger(value.disabled) || !nonNegativeInteger(value.drifted)
    || !nonNegativeInteger(value.missing)) throw new Error('Invalid MCP tool counts')
}

function server(value: McpServerView): void {
  resourceId(value.id)
  // Jackson NON_NULL omits nullable fields from public projections.
  if (value.description === undefined) value.description = ''
  if (value.toolCounts === undefined) value.toolCounts = { total: 0, active: 0, disabled: 0, drifted: 0, missing: 0 }
  if (value.authHeaderName === undefined) value.authHeaderName = null
  if (value.lastSyncedAt === undefined) value.lastSyncedAt = null
  if (value.lastSyncStatus === undefined) value.lastSyncStatus = null
  if (value.lastSyncError === undefined) value.lastSyncError = null
  if (typeof value.serverCode !== 'string' || typeof value.name !== 'string'
    || typeof value.description !== 'string' || value.transportType !== 'STREAMABLE_HTTP'
    || typeof value.endpointUrl !== 'string' || !AUTH_TYPES.includes(value.authType)
    || !(value.authHeaderName === null || typeof value.authHeaderName === 'string')
    || typeof value.hasSecretRef !== 'boolean' || !nonNegativeInteger(value.timeoutMs)
    || !nonNegativeInteger(value.maxTools) || !SERVER_STATUSES.includes(value.status)
    || !(value.lastSyncedAt === null || typeof value.lastSyncedAt === 'string')
    || !(value.lastSyncStatus === null || (SYNC_STATUSES as readonly string[]).includes(value.lastSyncStatus as string))
    || !(value.lastSyncError === null || typeof value.lastSyncError === 'string')
    || typeof value.createdAt !== 'string' || typeof value.updatedAt !== 'string') {
    throw new Error('Invalid MCP server')
  }
  counts(value.toolCounts)
}

function tool(value: McpToolView): void {
  resourceId(value.id)
  resourceId(value.mcpServerId)
  if (value.description === undefined) value.description = ''
  if (value.remoteToolName === undefined) value.remoteToolName = null
  if (value.implementationVersion === undefined) value.implementationVersion = null
  if (value.remoteSchemaHash === undefined) value.remoteSchemaHash = null
  if (value.pendingRemoteSchemaHash === undefined) value.pendingRemoteSchemaHash = null
  if (value.inputSchema === undefined) value.inputSchema = null
  if (value.pendingRemoteSchema === undefined) value.pendingRemoteSchema = null
  if (value.pendingRemoteDescription === undefined) value.pendingRemoteDescription = null
  if (value.lastSyncedAt === undefined) value.lastSyncedAt = null
  if (typeof value.toolCode !== 'string' || typeof value.name !== 'string'
    || typeof value.description !== 'string' || typeof value.type !== 'string'
    || !(value.remoteToolName === null || typeof value.remoteToolName === 'string')
    || typeof value.status !== 'string' || typeof value.readonly !== 'boolean'
    || typeof value.schemaDrifted !== 'boolean' || typeof value.remoteMissing !== 'boolean'
    || !(value.implementationVersion === null || typeof value.implementationVersion === 'string')
    || !(value.remoteSchemaHash === null || typeof value.remoteSchemaHash === 'string')
    || !(value.pendingRemoteSchemaHash === null || typeof value.pendingRemoteSchemaHash === 'string')
    || !(value.pendingRemoteDescription === null || typeof value.pendingRemoteDescription === 'string')
    || !nonNegativeInteger(value.timeoutMs) || !nonNegativeInteger(value.retryCount)
    || !(value.lastSyncedAt === null || typeof value.lastSyncedAt === 'string')
    || typeof value.createdAt !== 'string' || typeof value.updatedAt !== 'string') {
    throw new Error('Invalid MCP tool')
  }
}

function syncItem(value: McpSyncItemView): void {
  if (value.remoteToolName === undefined) value.remoteToolName = ''
  if (value.toolId === undefined) value.toolId = null
  if (value.toolCode === undefined) value.toolCode = null
  if (value.status === undefined) value.status = null
  if (value.readonly === undefined) value.readonly = null
  if (value.schemaDrifted === undefined) value.schemaDrifted = null
  if (value.reason === undefined) value.reason = null
  if (value.toolId !== null) resourceId(value.toolId)
  if (typeof value.remoteToolName !== 'string'
    || !(value.toolCode === null || typeof value.toolCode === 'string')
    || typeof value.action !== 'string'
    || !(value.status === null || typeof value.status === 'string')
    || !(value.readonly === null || typeof value.readonly === 'boolean')
    || !(value.schemaDrifted === null || typeof value.schemaDrifted === 'boolean')
    || !(value.reason === null || typeof value.reason === 'string')) {
    throw new Error('Invalid MCP sync item')
  }
}

function syncResult(value: McpSyncResult): void {
  if (value.items === undefined) value.items = []
  if (typeof value.syncedAt !== 'string' || !SYNC_STATUSES.includes(value.syncStatus)
    || !nonNegativeInteger(value.discoveredCount) || !nonNegativeInteger(value.createdCount)
    || !nonNegativeInteger(value.updatedCount) || !nonNegativeInteger(value.unchangedCount)
    || !nonNegativeInteger(value.driftedCount) || !nonNegativeInteger(value.skippedCount)
    || !nonNegativeInteger(value.missingCount) || !Array.isArray(value.items)) {
    throw new Error('Invalid MCP sync result')
  }
  value.items.forEach(syncItem)
}

const serverPath = (id: string): string => `/mcp-servers/${resourceId(id)}`
const toolPath = (id: string): string => `/tools/${resourceId(id)}`

export const mcpApi = {
  async listServers(
    params: { page?: number; pageSize?: number; status?: string; keyword?: string } = {},
    signal?: AbortSignal,
  ): Promise<Page<McpServerView>> {
    const page = params.page ?? 1
    const pageSize = params.pageSize ?? 20
    let url = `/mcp-servers?page=${page}&pageSize=${pageSize}`
    if (params.status) url += `&status=${encodeURIComponent(params.status)}`
    if (params.keyword) url += `&keyword=${encodeURIComponent(params.keyword)}`
    return checked(await request<Page<McpServerView>>('GET', url, undefined, { signal }), (value) => {
      if (!Array.isArray(value.items) || value.page !== page || value.pageSize !== pageSize
        || typeof value.hasNext !== 'boolean') throw new Error('Invalid MCP server page')
      sequence(value.total)
      value.items.forEach(server)
    })
  },
  async getServer(serverId: string, signal?: AbortSignal): Promise<McpServerView> {
    return checked(await request<McpServerView>('GET', serverPath(serverId), undefined, { signal }), (value) => {
      server(value)
      if (value.id !== serverId) throw new Error('Wrong MCP server')
    })
  },
  async registerServer(payload: CreateMcpServerPayload, signal?: AbortSignal): Promise<McpServerView> {
    return checked(await request<McpServerView>('POST', '/mcp-servers', payload, { signal }), server, true)
  },
  async updateServer(serverId: string, payload: UpdateMcpServerPayload, signal?: AbortSignal): Promise<McpServerView> {
    return checked(await request<McpServerView>('PUT', serverPath(serverId), payload, { signal }), (value) => {
      server(value)
      if (value.id !== serverId) throw new Error('Wrong MCP server')
    }, true)
  },
  async enableServer(serverId: string, signal?: AbortSignal): Promise<McpServerView> {
    return checked(await request<McpServerView>('POST', `${serverPath(serverId)}/enable`, undefined, { signal }), (value) => {
      server(value)
      if (value.id !== serverId || value.status !== 'ACTIVE') throw new Error('Wrong MCP server state')
    }, true)
  },
  async disableServer(serverId: string, signal?: AbortSignal): Promise<McpServerView> {
    return checked(await request<McpServerView>('POST', `${serverPath(serverId)}/disable`, undefined, { signal }), (value) => {
      server(value)
      if (value.id !== serverId || value.status !== 'DISABLED') throw new Error('Wrong MCP server state')
    }, true)
  },
  async syncServer(serverId: string, signal?: AbortSignal): Promise<McpSyncResult> {
    return checked(await request<McpSyncResult>('POST', `${serverPath(serverId)}/sync`, undefined, { signal }), syncResult, true)
  },
  async listServerTools(serverId: string, signal?: AbortSignal): Promise<McpToolView[]> {
    return checked(await request<McpToolView[]>('GET', `${serverPath(serverId)}/tools`, undefined, { signal }), (value) => {
      if (!Array.isArray(value)) throw new Error('Invalid MCP tools')
      value.forEach(tool)
    })
  },
  async enableTool(toolId: string, signal?: AbortSignal): Promise<McpToolView> {
    return checked(await request<McpToolView>('POST', `${toolPath(toolId)}/enable`, undefined, { signal }), (value) => {
      tool(value)
      if (value.id !== toolId || value.status !== 'ACTIVE') throw new Error('Wrong MCP tool state')
    }, true)
  },
  async disableTool(toolId: string, signal?: AbortSignal): Promise<McpToolView> {
    return checked(await request<McpToolView>('POST', `${toolPath(toolId)}/disable`, undefined, { signal }), (value) => {
      tool(value)
      if (value.id !== toolId || value.status !== 'DISABLED') throw new Error('Wrong MCP tool state')
    }, true)
  },
  async acceptToolDrift(toolId: string, signal?: AbortSignal): Promise<McpToolView> {
    return checked(await request<McpToolView>('POST', `${toolPath(toolId)}/accept-drift`, undefined, { signal }), (value) => {
      tool(value)
      if (value.id !== toolId || value.schemaDrifted) throw new Error('Wrong MCP tool drift state')
    }, true)
  },
}
