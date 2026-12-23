import type { Json } from './types'

export interface SnapshotToolMetadata {
  toolId: string | null
  toolCode: string
  name: string | null
  toolType: string
  mcpServerId: string | null
  mcpServerCode: string | null
  implementationVersion: string | null
  sideEffectClass: string
  requiresConfirmation: boolean
}

export interface ToolSourceInfo {
  toolType: string
  mcpServerCode: string | null
}

/** Return the value when it is a string with non-whitespace content, otherwise null. */
function nonEmptyString(value: unknown): string | null {
  return typeof value === 'string' && value.trim() ? value : null
}

/**
 * Extract only the safe, whitelisted tool metadata from an execution snapshot.
 * Sensitive fields such as endpointUrl, authType, authHeaderName and secretRef
 * are never read or surfaced.
 */
export function extractSnapshotTools(executionSnapshot: Json | null | undefined): SnapshotToolMetadata[] {
  if (executionSnapshot === null || typeof executionSnapshot !== 'object' || Array.isArray(executionSnapshot)) {
    return []
  }
  const tools = (executionSnapshot as { [key: string]: Json }).tools
  if (!Array.isArray(tools)) return []

  const result: SnapshotToolMetadata[] = []
  for (const item of tools) {
    if (item === null || typeof item !== 'object' || Array.isArray(item)) continue
    const record = item as { [key: string]: Json }
    const toolCode = nonEmptyString(record.toolCode)?.trim()
    if (!toolCode) continue
    result.push({
      toolId: nonEmptyString(record.toolId),
      toolCode,
      name: nonEmptyString(record.name),
      toolType: nonEmptyString(record.toolType) ?? 'BUILTIN',
      mcpServerId: nonEmptyString(record.mcpServerId),
      mcpServerCode: nonEmptyString(record.mcpServerCode),
      implementationVersion: nonEmptyString(record.implementationVersion),
      sideEffectClass: nonEmptyString(record.sideEffectClass) ?? 'READ_ONLY',
      requiresConfirmation: record.requiresConfirmation === true,
    })
  }
  return result
}

/**
 * Resolve the display source of a tool call. Direct trace fields win; when the
 * tool type is missing (or MCP server code is missing for an MCP tool), the
 * frozen execution snapshot is consulted by toolId first and then toolCode.
 */
export function resolveToolSource(
  input: { toolId?: unknown; toolCode?: unknown; toolType?: unknown; mcpServerCode?: unknown },
  snapshotTools: readonly SnapshotToolMetadata[] = [],
): ToolSourceInfo {
  let toolType = nonEmptyString(input.toolType)
  let mcpServerCode = nonEmptyString(input.mcpServerCode)

  if (!toolType || (toolType === 'MCP' && !mcpServerCode)) {
    const toolId = nonEmptyString(input.toolId)
    const toolCode = nonEmptyString(input.toolCode)
    let match: SnapshotToolMetadata | undefined
    if (toolId !== null) match = snapshotTools.find((tool) => tool.toolId === toolId)
    if (!match && toolCode !== null) match = snapshotTools.find((tool) => tool.toolCode === toolCode)

    if (match) {
      if (!toolType) toolType = match.toolType
      if (toolType === 'MCP' && !mcpServerCode) mcpServerCode = match.mcpServerCode
    }
  }

  if (!toolType) toolType = 'BUILTIN'
  if (toolType !== 'MCP') mcpServerCode = null
  return { toolType, mcpServerCode }
}

export function toolSourceLabel(source: ToolSourceInfo): string {
  if (source.toolType === 'MCP') {
    return source.mcpServerCode ? `MCP · ${source.mcpServerCode}` : 'MCP'
  }
  return 'BUILTIN'
}

export function extractDecisionProtocolMode(executionSnapshot: Json | null | undefined): string {
  if (executionSnapshot === null || typeof executionSnapshot !== 'object' || Array.isArray(executionSnapshot)) {
    return 'STRICT_JSON'
  }
  const settings = (executionSnapshot as { [key: string]: Json }).executionSettings
  if (settings === null || typeof settings !== 'object' || Array.isArray(settings)) {
    return 'STRICT_JSON'
  }
  const mode = nonEmptyString((settings as { [key: string]: Json }).decisionProtocolMode)
  return mode === 'NATIVE_TOOL_CALL' ? 'NATIVE_TOOL_CALL' : 'STRICT_JSON'
}

export function decisionProtocolLabel(mode: string): string {
  return mode === 'NATIVE_TOOL_CALL' ? '原生 Tool Calling (NATIVE_TOOL_CALL)' : '严格 JSON (STRICT_JSON)'
}

export interface SnapshotConversationContext {
  conversationId: string
  turnIndex: number
  windowPolicyVersion: string | null
  maxHistoryTurns: number | null
  maxHistoryTokens: number | null
  omittedTurnCount: number
  historyTurnCount: number
}

export function extractConversationContext(executionSnapshot: Json | null | undefined): SnapshotConversationContext | null {
  if (executionSnapshot === null || typeof executionSnapshot !== 'object' || Array.isArray(executionSnapshot)) {
    return null
  }
  const raw = (executionSnapshot as { [key: string]: Json }).conversationContext
  if (raw === null || typeof raw !== 'object' || Array.isArray(raw)) {
    return null
  }
  const record = raw as { [key: string]: Json }
  const conversationId = nonEmptyString(record.conversationId)
  const turnIndex = typeof record.turnIndex === 'number' && Number.isInteger(record.turnIndex) && record.turnIndex >= 1
    ? record.turnIndex
    : null
  if (!conversationId || turnIndex === null) return null
  const historyTurns = Array.isArray(record.historyTurns) ? record.historyTurns : []
  return {
    conversationId,
    turnIndex,
    windowPolicyVersion: nonEmptyString(record.windowPolicyVersion),
    maxHistoryTurns: typeof record.maxHistoryTurns === 'number' ? record.maxHistoryTurns : null,
    maxHistoryTokens: typeof record.maxHistoryTokens === 'number' ? record.maxHistoryTokens : null,
    omittedTurnCount: typeof record.omittedTurnCount === 'number' && record.omittedTurnCount >= 0 ? record.omittedTurnCount : 0,
    historyTurnCount: historyTurns.length,
  }
}
