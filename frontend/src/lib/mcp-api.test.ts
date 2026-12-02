import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError, http } from './api'
import {
  buildCreateMcpServerPayload, buildUpdateMcpServerPayload, defaultMcpServerDraft,
  draftFromMcpServer, isAdminUser, mcpApi, validateMcpServerDraft,
  type McpServerDraft, type McpServerView, type McpToolView, type McpTransportType,
} from './mcp-api'
import { clearSession, setSession } from './session'

const login = () => setSession({ accessToken: 'token', tokenType: 'Bearer', expiresIn: 3600,
  user: { id: '1', username: 'admin', displayName: 'Admin', role: 'ADMIN' } })
const draft = (patch: Partial<McpServerDraft> = {}): McpServerDraft => ({
  ...defaultMcpServerDraft(), serverCode: 'demo_pay', name: 'Demo Pay', description: '',
  endpointUrl: 'http://127.0.0.1:9090/mcp', ...patch,
})
const server = (patch: Partial<McpServerView> = {}): McpServerView => ({
  id: '9007199254740993', serverCode: 'demo_pay', name: 'Demo Pay', description: '',
  transportType: 'STREAMABLE_HTTP', endpointUrl: 'http://127.0.0.1:9090/mcp',
  authType: 'NONE', authHeaderName: null, hasSecretRef: false, timeoutMs: 5000, maxTools: 32,
  status: 'ACTIVE', lastSyncedAt: null, lastSyncStatus: null, lastSyncError: null,
  createdAt: '2026-09-12T00:00:00+08:00', updatedAt: '2026-09-12T00:00:00+08:00',
  toolCounts: { total: 0, active: 0, disabled: 0, drifted: 0, missing: 0 }, ...patch,
})
const tool = (patch: Partial<McpToolView> = {}): McpToolView => ({
  id: '9007199254740995', mcpServerId: '9007199254740993', toolCode: 'mcp__demo_pay__status',
  name: 'Status', description: '', type: 'MCP', remoteToolName: 'status', status: 'DISABLED',
  readonly: true, schemaDrifted: false, remoteMissing: false,
  implementationVersion: 'mcp-v1:abcdef123456', remoteSchemaHash: 'a'.repeat(64),
  pendingRemoteSchemaHash: null, inputSchema: {}, pendingRemoteSchema: null,
  pendingRemoteDescription: null, timeoutMs: 5000, retryCount: 0, lastSyncedAt: null,
  createdAt: '2026-09-12T00:00:00+08:00', updatedAt: '2026-09-12T00:00:00+08:00', ...patch,
})
const syncResult = () => ({
  syncedAt: '2026-09-12T00:00:00+08:00', syncStatus: 'PARTIAL',
  discoveredCount: 2, createdCount: 1, updatedCount: 0, unchangedCount: 0,
  driftedCount: 1, skippedCount: 0, missingCount: 0,
  items: [{ remoteToolName: 'status', toolId: '9007199254740995', toolCode: 'mcp__demo_pay__status',
    action: 'DRIFTED', status: 'DISABLED', readonly: true, schemaDrifted: true, reason: null }],
})
const reply = (data: unknown, status = 200) => ({ status, data: JSON.stringify({ code: 'OK', data }) })
const failure = (status: number, code: string, message: string) =>
  ({ status, data: JSON.stringify({ code, message, data: null }) })
const apiError = (run: () => unknown): unknown => {
  try { run() } catch (error) { return error }
  throw new Error('Expected ApiError')
}

afterEach(() => { clearSession(); vi.restoreAllMocks() })

describe('MCP server draft validation', () => {
  it('implements the backend defaults and never fabricates or echoes a secret ref', () => {
    expect(defaultMcpServerDraft()).toEqual({ serverCode: '', name: '', description: '',
      transportType: 'STREAMABLE_HTTP', endpointUrl: '', authType: 'NONE', authHeaderName: '',
      secretRef: '', timeoutMs: '5000', maxTools: '32' })
    const restored = draftFromMcpServer(server({ authType: 'API_KEY_HEADER', authHeaderName: 'X-Api-Key',
      hasSecretRef: true, timeoutMs: 9000, maxTools: 12 }))
    expect(restored.secretRef).toBe('')
    expect(restored.authHeaderName).toBe('X-Api-Key')
    expect(restored.timeoutMs).toBe('9000')
    expect(restored.maxTools).toBe('12')
    expect(draftFromMcpServer(server({ authHeaderName: null })).authHeaderName).toBe('')
    expect(isAdminUser({ role: 'admin' })).toBe(true)
    expect(isAdminUser({ role: 'USER' })).toBe(false)
    expect(isAdminUser(null)).toBe(false)
  })

  it.each(['Demo_Pay', 'a', 'a'.repeat(65), 'demo__pay', '1demo', 'demo.pay', 'demo pay'])(
    'rejects invalid server code %s', code => expect(validateMcpServerDraft(draft({ serverCode: code }))).not.toBe(''),
  )

  it('accepts the server-code bounds and keeps the edit-time code immutable', () => {
    expect(validateMcpServerDraft(draft({ serverCode: 'ab' }))).toBe('')
    expect(validateMcpServerDraft(draft({ serverCode: `a${'b'.repeat(63)}` }))).toBe('')
    expect(validateMcpServerDraft(draft({ serverCode: 'demo-pay' }))).toBe('')
    const existing = server()
    expect(validateMcpServerDraft(draft({ serverCode: ' demo_pay ' }), { mode: 'edit', existing })).toBe('')
    expect(validateMcpServerDraft(draft({ serverCode: 'other_code' }), { mode: 'edit', existing }))
      .toBe('serverCode 创建后不可修改')
  })

  it.each([
    '', 'ftp://example.com/mcp', 'http://user@example.com/mcp', 'http://:secret@example.com/mcp',
    'https://example.com/mcp?x=1', 'https://example.com/mcp#frag', 'not-a-url', 'http://',
    `http://example.com/${'a'.repeat(500)}`,
  ])('rejects unsafe endpoint %s', endpointUrl =>
    expect(validateMcpServerDraft(draft({ endpointUrl }))).not.toBe(''))
  it('accepts only an http(s) endpoint without userinfo, query or fragment', () => {
    expect(validateMcpServerDraft(draft({ endpointUrl: 'https://example.com/mcp' }))).toBe('')
    expect(validateMcpServerDraft(draft({ endpointUrl: 'http://127.0.0.1:9090/mcp' }))).toBe('')
  })

  it('rejects every non-STREAMABLE_HTTP transport', () => {
    expect(validateMcpServerDraft(draft({ transportType: 'SSE' as McpTransportType }))).not.toBe('')
    expect(validateMcpServerDraft(draft({ transportType: 'STREAMABLE_HTTP' }))).toBe('')
  })

  it('validates API key header names and rejects protected headers', () => {
    const apiKey = (authHeaderName: string) => draft({ authType: 'API_KEY_HEADER', authHeaderName,
      secretRef: 'agentflow.mcp.secrets.demo' })
    expect(validateMcpServerDraft(apiKey('X-Api-Key'))).toBe('')
    for (const header of ['Host', 'authorization', 'MCP-Session-Id', 'Content-Length']) {
      expect(validateMcpServerDraft(apiKey(header))).not.toBe('')
    }
    for (const header of ['', 'bad header', 'X'.repeat(65)]) {
      expect(validateMcpServerDraft(apiKey(header))).not.toBe('')
    }
  })

  it('enforces the secret-ref namespace and requires one for new non-NONE auth', () => {
    const bearer = (secretRef: string) => draft({ authType: 'BEARER_TOKEN', secretRef })
    expect(validateMcpServerDraft(bearer('agentflow.mcp.secrets.demo'))).toBe('')
    expect(validateMcpServerDraft(bearer('AGENTFLOW_MCP_SECRET_DEMO_1'))).toBe('')
    expect(validateMcpServerDraft(bearer('agentflow.mcp.secrets.a-b_c.d'))).toBe('')
    for (const secretRef of ['secret', 'agentflow.mcp.secrets.', 'AGENTFLOW_MCP_SECRET_',
      'agentflow.mcp.secrets/abc', 'agentflow.mcp.secrets.a b']) {
      expect(validateMcpServerDraft(bearer(secretRef))).not.toBe('')
    }
    expect(validateMcpServerDraft(bearer(''))).not.toBe('')
    expect(validateMcpServerDraft(draft({ authType: 'BEARER_TOKEN', secretRef: 'agentflow.mcp.secrets.demo',
      timeoutMs: '500', maxTools: '1' }))).toBe('')
  })

  it('accepts only integer timeout/maxTools bounds and required text lengths', () => {
    for (const timeoutMs of ['499', '30001', 'abc', '1000.5', '', '500.0', '5 00']) {
      expect(validateMcpServerDraft(draft({ timeoutMs }))).not.toBe('')
    }
    expect(validateMcpServerDraft(draft({ timeoutMs: '500' }))).toBe('')
    expect(validateMcpServerDraft(draft({ timeoutMs: ' 500 ' }))).toBe('')
    expect(validateMcpServerDraft(draft({ timeoutMs: '30000' }))).toBe('')
    for (const maxTools of ['0', '101', 'x', '', '1.5']) {
      expect(validateMcpServerDraft(draft({ maxTools }))).not.toBe('')
    }
    expect(validateMcpServerDraft(draft({ maxTools: '1' }))).toBe('')
    expect(validateMcpServerDraft(draft({ maxTools: ' 100 ' }))).toBe('')
    expect(validateMcpServerDraft(draft({ name: ' ' }))).not.toBe('')
    expect(validateMcpServerDraft(draft({ name: 'x'.repeat(129) }))).not.toBe('')
    expect(validateMcpServerDraft(draft({ description: 'x'.repeat(2001) }))).not.toBe('')
  })

  it('ignores a residual secretRef when auth is switched back to NONE', () => {
    expect(validateMcpServerDraft(draft({ authType: 'NONE', secretRef: 'leftover-invalid' }))).toBe('')
    expect(validateMcpServerDraft(draft({ authType: 'NONE', authHeaderName: 'X-Api-Key',
      secretRef: 'agentflow.mcp.secrets.stale' }))).toBe('')
    expect(buildCreateMcpServerPayload(draft({ authType: 'NONE', secretRef: 'leftover-invalid' })))
      .toMatchObject({ authType: 'NONE', authHeaderName: null, secretRef: null })
  })
})

describe('MCP request payload builders', () => {
  it('builds NONE/BEARER/API_KEY create payloads without echoing unused credentials', () => {
    const none = buildCreateMcpServerPayload(draft({ serverCode: ' demo_pay ', name: ' Demo ',
      description: 'kept', endpointUrl: ' http://127.0.0.1:9090/mcp ', authType: 'NONE',
      authHeaderName: 'ignored', secretRef: 'agentflow.mcp.secrets.demo' }))
    expect(none).toEqual({ serverCode: 'demo_pay', name: 'Demo', description: 'kept',
      transportType: 'STREAMABLE_HTTP', endpointUrl: 'http://127.0.0.1:9090/mcp', authType: 'NONE',
      authHeaderName: null, secretRef: null, timeoutMs: 5000, maxTools: 32 })
    const bearer = buildCreateMcpServerPayload(draft({ authType: 'BEARER_TOKEN',
      authHeaderName: 'ignored', secretRef: ' agentflow.mcp.secrets.demo ' }))
    expect(bearer.authHeaderName).toBeNull()
    expect(bearer.secretRef).toBe('agentflow.mcp.secrets.demo')
    const apiKey = buildCreateMcpServerPayload(draft({ authType: 'API_KEY_HEADER',
      authHeaderName: ' X-Api-Key ', secretRef: ' AGENTFLOW_MCP_SECRET_DEMO ' }))
    expect(apiKey.authHeaderName).toBe('X-Api-Key')
    expect(apiKey.secretRef).toBe('AGENTFLOW_MCP_SECRET_DEMO')
    expect(apiError(() => buildCreateMcpServerPayload(draft({ name: '' }))))
      .toMatchObject({ status: 400, code: 'COMMON_PARAM_INVALID' })
    expect(apiError(() => buildCreateMcpServerPayload(draft({ name: '' })))).toBeInstanceOf(ApiError)
  })

  it('omits unchanged auth on edit so the backend keeps the persisted secret ref', () => {
    const bearer = server({ authType: 'BEARER_TOKEN', hasSecretRef: true })
    const unchanged = buildUpdateMcpServerPayload(draft({ serverCode: bearer.serverCode,
      name: ' Updated ', authType: 'BEARER_TOKEN', secretRef: '' }), bearer)
    expect(unchanged).toEqual({ serverCode: 'demo_pay', name: 'Updated', description: '',
      transportType: 'STREAMABLE_HTTP', endpointUrl: 'http://127.0.0.1:9090/mcp',
      timeoutMs: 5000, maxTools: 32 })
    expect(unchanged).not.toHaveProperty('authType')
    expect(unchanged).not.toHaveProperty('authHeaderName')
    expect(unchanged).not.toHaveProperty('secretRef')

    const apiKey = server({ authType: 'API_KEY_HEADER', authHeaderName: 'X-Api-Key', hasSecretRef: true })
    const unchangedHeader = buildUpdateMcpServerPayload(draft({ serverCode: apiKey.serverCode,
      authType: 'API_KEY_HEADER', authHeaderName: ' X-Api-Key ', secretRef: '' }), apiKey)
    expect(unchangedHeader).not.toHaveProperty('authType')
    expect(unchangedHeader).not.toHaveProperty('authHeaderName')
    expect(unchangedHeader).not.toHaveProperty('secretRef')

    const changedHeader = buildUpdateMcpServerPayload(draft({ serverCode: apiKey.serverCode,
      authType: 'API_KEY_HEADER', authHeaderName: ' X-New-Key ', secretRef: '' }), apiKey)
    expect(changedHeader).toMatchObject({ authHeaderName: 'X-New-Key' })
    expect(changedHeader).not.toHaveProperty('authType')
    expect(changedHeader).not.toHaveProperty('secretRef')
  })

  it('sends explicit auth when switching types or supplying a new secret ref', () => {
    const bearer = server({ authType: 'BEARER_TOKEN', hasSecretRef: true })
    const toNone = buildUpdateMcpServerPayload(draft({ serverCode: bearer.serverCode, authType: 'NONE' }), bearer)
    expect(toNone).toMatchObject({ authType: 'NONE', authHeaderName: null, secretRef: null })

    const toApiKey = buildUpdateMcpServerPayload(draft({ serverCode: bearer.serverCode,
      authType: 'API_KEY_HEADER', authHeaderName: ' X-Token ', secretRef: ' agentflow.mcp.secrets.new ' }), bearer)
    expect(toApiKey).toMatchObject({ authType: 'API_KEY_HEADER', authHeaderName: 'X-Token',
      secretRef: 'agentflow.mcp.secrets.new' })

    const newBearer = buildUpdateMcpServerPayload(draft({ serverCode: bearer.serverCode,
      authType: 'BEARER_TOKEN', authHeaderName: 'ignored', secretRef: 'AGENTFLOW_MCP_SECRET_NEW' }), bearer)
    expect(newBearer).toMatchObject({ authType: 'BEARER_TOKEN', authHeaderName: null,
      secretRef: 'AGENTFLOW_MCP_SECRET_NEW' })
  })

  it('rejects an edit that changes the server code or drops a required secret', () => {
    const existing = server({ authType: 'BEARER_TOKEN', hasSecretRef: false })
    expect(apiError(() => buildUpdateMcpServerPayload(draft({ serverCode: 'other_code',
      authType: 'BEARER_TOKEN', secretRef: 'agentflow.mcp.secrets.demo' }), existing)))
      .toMatchObject({ status: 400, code: 'COMMON_PARAM_INVALID' })
    expect(apiError(() => buildUpdateMcpServerPayload(draft({ serverCode: existing.serverCode,
      authType: 'BEARER_TOKEN', secretRef: '' }), existing)))
      .toMatchObject({ status: 400, code: 'COMMON_PARAM_INVALID' })
  })
})

describe('MCP API wire contract', () => {
  it('calls all eleven endpoints with lossless IDs and page metadata', async () => {
    login()
    const bigServer = '9223372036854775806'
    const bigTool = '9007199254740995'
    const send = vi.spyOn(http, 'request').mockResolvedValue(reply({}))

    send.mockResolvedValueOnce(reply({ items: [server({ id: bigServer })], page: 2, pageSize: 10,
      total: '9007199254740997', hasNext: true }))
    const page = await mcpApi.listServers({ page: 2, pageSize: 10, status: 'ACTIVE', keyword: 'pay & go' })
    expect(page.items[0]!.id).toBe(bigServer)
    expect(send.mock.calls.at(-1)![0]).toMatchObject({ method: 'GET',
      url: `/mcp-servers?page=2&pageSize=10&status=ACTIVE&keyword=${encodeURIComponent('pay & go')}` })

    send.mockResolvedValueOnce(reply(server({ id: bigServer })))
    expect((await mcpApi.getServer(bigServer)).id).toBe(bigServer)
    expect(send.mock.calls.at(-1)![0].url).toBe(`/mcp-servers/${bigServer}`)

    const created = server({ id: '7', serverCode: 'new_code' })
    send.mockResolvedValueOnce(reply(created, 201))
    expect((await mcpApi.registerServer(buildCreateMcpServerPayload(draft({ serverCode: 'new_code' })))).id).toBe('7')
    expect(send.mock.calls.at(-1)![0]).toMatchObject({ method: 'POST', url: '/mcp-servers',
      headers: { Authorization: 'Bearer token' } })

    send.mockResolvedValueOnce(reply({ ...created, name: 'Renamed' }))
    await mcpApi.updateServer('7', { name: 'Renamed', description: '',
      transportType: 'STREAMABLE_HTTP', endpointUrl: 'http://127.0.0.1:9090/mcp', timeoutMs: 5000, maxTools: 32 })
    expect(send.mock.calls.at(-1)![0]).toMatchObject({ method: 'PUT', url: '/mcp-servers/7' })

    send.mockResolvedValueOnce(reply(server({ id: '7', status: 'ACTIVE' })))
    await mcpApi.enableServer('7')
    expect(send.mock.calls.at(-1)![0]).toMatchObject({ method: 'POST', url: '/mcp-servers/7/enable' })

    send.mockResolvedValueOnce(reply(server({ id: '7', status: 'DISABLED' })))
    await mcpApi.disableServer('7')
    expect(send.mock.calls.at(-1)![0]).toMatchObject({ method: 'POST', url: '/mcp-servers/7/disable' })

    send.mockResolvedValueOnce(reply(syncResult()))
    expect((await mcpApi.syncServer('7')).items[0]!.toolId).toBe(bigTool)
    expect(send.mock.calls.at(-1)![0]).toMatchObject({ method: 'POST', url: '/mcp-servers/7/sync' })

    send.mockResolvedValueOnce(reply([tool({ id: bigTool, mcpServerId: '7' })]))
    expect((await mcpApi.listServerTools('7'))[0]!.id).toBe(bigTool)
    expect(send.mock.calls.at(-1)![0]).toMatchObject({ method: 'GET', url: '/mcp-servers/7/tools' })

    send.mockResolvedValueOnce(reply(tool({ id: bigTool, mcpServerId: '7', status: 'ACTIVE' })))
    await mcpApi.enableTool(bigTool)
    expect(send.mock.calls.at(-1)![0]).toMatchObject({ method: 'POST', url: `/tools/${bigTool}/enable` })

    send.mockResolvedValueOnce(reply(tool({ id: bigTool, mcpServerId: '7', status: 'DISABLED' })))
    await mcpApi.disableTool(bigTool)
    expect(send.mock.calls.at(-1)![0]).toMatchObject({ method: 'POST', url: `/tools/${bigTool}/disable` })

    send.mockResolvedValueOnce(reply(tool({ id: bigTool, mcpServerId: '7', status: 'DISABLED', schemaDrifted: false })))
    await mcpApi.acceptToolDrift(bigTool)
    expect(send.mock.calls.at(-1)![0]).toMatchObject({ method: 'POST', url: `/tools/${bigTool}/accept-drift` })

    expect(send).toHaveBeenCalledTimes(11)
  })

  it('uses default paging and omits empty filters', async () => {
    login()
    const send = vi.spyOn(http, 'request').mockResolvedValue(reply({ items: [], page: 1, pageSize: 20,
      total: 0, hasNext: false }))
    await mcpApi.listServers()
    expect(send.mock.calls[0]![0].url).toBe('/mcp-servers?page=1&pageSize=20')
  })

  it('normalizes Jackson NON_NULL omissions instead of rejecting them', async () => {
    login()
    const send = vi.spyOn(http, 'request')
    const { description: _description, authHeaderName: _authHeaderName, lastSyncedAt: _lastSyncedAt,
      lastSyncStatus: _lastSyncStatus, lastSyncError: _lastSyncError, toolCounts: _toolCounts,
      ...omittedServer } = server({ id: '7' })
    send.mockResolvedValueOnce(reply(omittedServer))
    const registered = await mcpApi.registerServer({ serverCode: 'demo_pay', name: 'Demo Pay', description: '',
      transportType: 'STREAMABLE_HTTP', endpointUrl: 'http://127.0.0.1:9090/mcp', authType: 'NONE',
      authHeaderName: null, secretRef: null, timeoutMs: 5000, maxTools: 32 })
    expect(registered.description).toBe('')
    expect(registered.authHeaderName).toBeNull()
    expect(registered.lastSyncedAt).toBeNull()
    expect(registered.lastSyncStatus).toBeNull()
    expect(registered.lastSyncError).toBeNull()
    expect(registered.toolCounts).toEqual({ total: 0, active: 0, disabled: 0, drifted: 0, missing: 0 })

    const rawTool = { id: '9007199254740995', mcpServerId: '7', toolCode: 'mcp__demo_pay__status',
      name: 'Status', type: 'MCP', status: 'DISABLED', readonly: true, schemaDrifted: false,
      remoteMissing: false, timeoutMs: 5000, retryCount: 0,
      createdAt: '2026-09-12T00:00:00+08:00', updatedAt: '2026-09-12T00:00:00+08:00' }
    send.mockResolvedValueOnce(reply([rawTool]))
    const restoredTool = (await mcpApi.listServerTools('7'))[0]!
    expect(restoredTool.description).toBe('')
    expect(restoredTool.remoteToolName).toBeNull()
    expect(restoredTool.implementationVersion).toBeNull()
    expect(restoredTool.remoteSchemaHash).toBeNull()
    expect(restoredTool.pendingRemoteSchemaHash).toBeNull()
    expect(restoredTool.inputSchema).toBeNull()
    expect(restoredTool.pendingRemoteSchema).toBeNull()
    expect(restoredTool.pendingRemoteDescription).toBeNull()
    expect(restoredTool.lastSyncedAt).toBeNull()

    send.mockResolvedValueOnce(reply({ ...syncResult(), items: [{ remoteToolName: 'status', action: 'UNCHANGED' }] }))
    const sync = await mcpApi.syncServer('7')
    expect(sync.items[0]).toMatchObject({ toolId: null, toolCode: null, status: null,
      readonly: null, schemaDrifted: null, reason: null })

    send.mockResolvedValueOnce(reply({ ...syncResult(), items: undefined }))
    expect((await mcpApi.syncServer('7')).items).toEqual([])
  })

  it('classifies 403 and 5xx failures and never confirms an invalid write response', async () => {
    login()
    const send = vi.spyOn(http, 'request')
    send.mockResolvedValue(failure(403, 'AUTH_ACCESS_DENIED', 'forbidden'))
    await expect(mcpApi.registerServer(buildCreateMcpServerPayload(draft())))
      .rejects.toMatchObject({ status: 403, code: 'AUTH_ACCESS_DENIED', outcomeUnknown: false })
    send.mockResolvedValue(failure(503, 'DEPENDENCY_UNAVAILABLE', 'down'))
    await expect(mcpApi.enableServer('7')).rejects.toMatchObject({ status: 503, outcomeUnknown: true })
    send.mockResolvedValue(failure(503, 'DEPENDENCY_UNAVAILABLE', 'down'))
    await expect(mcpApi.getServer('7')).rejects.toMatchObject({ status: 503, outcomeUnknown: false })

    send.mockResolvedValue(reply({ ...server({ id: '7' }), id: 7 }))
    await expect(mcpApi.updateServer('7', { name: 'Demo Pay', description: '',
      transportType: 'STREAMABLE_HTTP', endpointUrl: 'http://127.0.0.1:9090/mcp', timeoutMs: 5000, maxTools: 32 }))
      .rejects.toMatchObject({ code: 'INVALID_RESPONSE', outcomeUnknown: true })
    send.mockResolvedValue(reply({ ...server({ id: '7' }), id: 7 }))
    await expect(mcpApi.getServer('7')).rejects.toMatchObject({ code: 'INVALID_RESPONSE', outcomeUnknown: false })
    send.mockResolvedValue(reply(server({ id: '8' })))
    await expect(mcpApi.getServer('7')).rejects.toMatchObject({ code: 'INVALID_RESPONSE', outcomeUnknown: false })
    send.mockResolvedValue(reply(tool({ id: '8', mcpServerId: '7', status: 'ACTIVE' })))
    await expect(mcpApi.enableTool('9007199254740995')).rejects.toMatchObject({ code: 'INVALID_RESPONSE', outcomeUnknown: true })
  })

  it('aborts active MCP requests on logout and rejects a late response', async () => {
    login()
    const controller = new AbortController()
    let resolve!: (value: unknown) => void
    const send = vi.spyOn(http, 'request').mockImplementation(() => new Promise(done => { resolve = done }))
    const reading = mcpApi.listServerTools('7', controller.signal)
    const requestSignal = send.mock.calls[0]![0].signal!
    controller.abort()
    expect(requestSignal.aborted).toBe(true)
    clearSession()
    resolve(reply([]))
    await expect(reading).rejects.toMatchObject({ code: 'SESSION_CHANGED' })
  })
})
