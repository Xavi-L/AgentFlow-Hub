import { describe, expect, it } from 'vitest'
import type { Json } from './types'
import {
  decisionProtocolLabel,
  extractConversationContext,
  extractDecisionProtocolMode,
  extractSnapshotTools,
  resolveToolSource,
  toolSourceLabel,
  type SnapshotToolMetadata,
} from './trace-tools'

describe('extractSnapshotTools', () => {
  it('extracts BUILTIN and MCP tools from a mixed snapshot', () => {
    const snapshot: Json = {
      tools: [
        {
          toolId: '11',
          toolCode: 'lookup_order',
          name: '查询订单',
          toolType: 'BUILTIN',
          implementationVersion: '1.0.0',
        },
        {
          toolId: '22',
          toolCode: 'remote_search',
          name: '远端检索',
          toolType: 'MCP',
          mcpServerId: '7',
          mcpServerCode: 'search-server',
          implementationVersion: '2.1.0',
        },
      ],
    }

    expect(extractSnapshotTools(snapshot)).toEqual<SnapshotToolMetadata[]>([
      {
        toolId: '11',
        toolCode: 'lookup_order',
        name: '查询订单',
        toolType: 'BUILTIN',
        mcpServerId: null,
        mcpServerCode: null,
        implementationVersion: '1.0.0',
        sideEffectClass: 'READ_ONLY',
        requiresConfirmation: false,
      },
      {
        toolId: '22',
        toolCode: 'remote_search',
        name: '远端检索',
        toolType: 'MCP',
        mcpServerId: '7',
        mcpServerCode: 'search-server',
        implementationVersion: '2.1.0',
        sideEffectClass: 'READ_ONLY',
        requiresConfirmation: false,
      },
    ])
  })

  it('defaults toolType to BUILTIN for historical snapshots without toolType', () => {
    const snapshot: Json = {
      tools: [{ toolId: '1', toolCode: 'legacy_tool', name: '历史工具' }],
    }

    expect(extractSnapshotTools(snapshot)).toEqual<SnapshotToolMetadata[]>([
      {
        toolId: '1',
        toolCode: 'legacy_tool',
        name: '历史工具',
        toolType: 'BUILTIN',
        mcpServerId: null,
        mcpServerCode: null,
        implementationVersion: null,
        sideEffectClass: 'READ_ONLY',
        requiresConfirmation: false,
      },
    ])
  })

  it('filters out sensitive fields and invalid entries', () => {
    const snapshot: Json = {
      tools: [
        {
          toolId: '5',
          toolCode: 'safe_tool',
          name: '安全工具',
          toolType: 'MCP',
          mcpServerCode: 'safe-server',
          endpointUrl: 'https://internal.example/secret',
          authType: 'BEARER',
          authHeaderName: 'Authorization',
          secretRef: 'secret://prod/token',
        },
        { toolId: '6', toolCode: '   ' },
        { toolId: '7' },
        'not-an-object',
        null,
      ],
    }

    const tools = extractSnapshotTools(snapshot)

    expect(tools).toHaveLength(1)
    expect(tools[0].toolCode).toBe('safe_tool')
    expect(Object.keys(tools[0]).sort()).toEqual([
      'implementationVersion',
      'mcpServerCode',
      'mcpServerId',
      'name',
      'requiresConfirmation',
      'sideEffectClass',
      'toolCode',
      'toolId',
      'toolType',
    ])
    expect(JSON.stringify(tools)).not.toContain('internal.example')
    expect(JSON.stringify(tools)).not.toContain('secret://prod/token')
    expect(JSON.stringify(tools)).not.toContain('Authorization')
  })

  it('returns an empty array for non-object or tool-less snapshots', () => {
    expect(extractSnapshotTools(null)).toEqual([])
    expect(extractSnapshotTools(undefined)).toEqual([])
    expect(extractSnapshotTools('text')).toEqual([])
    expect(extractSnapshotTools([])).toEqual([])
    expect(extractSnapshotTools({})).toEqual([])
    expect(extractSnapshotTools({ tools: 'nope' })).toEqual([])
  })
})

describe('resolveToolSource', () => {
  const snapshotTools: SnapshotToolMetadata[] = [
    {
      toolId: '22',
      toolCode: 'remote_search',
      name: '远端检索',
      toolType: 'MCP',
      mcpServerId: '7',
      mcpServerCode: 'search-server',
      implementationVersion: '2.1.0',
      sideEffectClass: 'READ_ONLY',
      requiresConfirmation: false,
    },
    {
      toolId: '11',
      toolCode: 'lookup_order',
      name: '查询订单',
      toolType: 'BUILTIN',
      mcpServerId: null,
      mcpServerCode: null,
      implementationVersion: '1.0.0',
      sideEffectClass: 'READ_ONLY',
      requiresConfirmation: false,
    },
  ]

  it('prefers directly provided fields', () => {
    expect(
      resolveToolSource(
        { toolId: '99', toolCode: 'missing', toolType: 'MCP', mcpServerCode: 'direct-server' },
        snapshotTools,
      ),
    ).toEqual({ toolType: 'MCP', mcpServerCode: 'direct-server' })
  })

  it('fills toolType and MCP server code by toolId from the snapshot', () => {
    expect(resolveToolSource({ toolId: '22' }, snapshotTools)).toEqual({
      toolType: 'MCP',
      mcpServerCode: 'search-server',
    })
  })

  it('falls back to toolCode when toolId does not match', () => {
    expect(resolveToolSource({ toolId: '404', toolCode: 'lookup_order' }, snapshotTools)).toEqual({
      toolType: 'BUILTIN',
      mcpServerCode: null,
    })
  })

  it('falls back to BUILTIN when nothing matches', () => {
    expect(resolveToolSource({ toolId: '1', toolCode: 'unknown' }, snapshotTools)).toEqual({
      toolType: 'BUILTIN',
      mcpServerCode: null,
    })
    expect(resolveToolSource({}, [])).toEqual({ toolType: 'BUILTIN', mcpServerCode: null })
  })

  it('nulls the MCP server code when the resolved type is not MCP', () => {
    expect(
      resolveToolSource({ toolType: 'BUILTIN', mcpServerCode: 'should-be-cleared' }, snapshotTools),
    ).toEqual({ toolType: 'BUILTIN', mcpServerCode: null })
  })
})

describe('toolSourceLabel', () => {
  it('labels MCP tools with and without a server code', () => {
    expect(toolSourceLabel({ toolType: 'MCP', mcpServerCode: 'search-server' })).toBe('MCP · search-server')
    expect(toolSourceLabel({ toolType: 'MCP', mcpServerCode: null })).toBe('MCP')
  })

  it('labels everything else as BUILTIN', () => {
    expect(toolSourceLabel({ toolType: 'BUILTIN', mcpServerCode: null })).toBe('BUILTIN')
    expect(toolSourceLabel({ toolType: 'unknown', mcpServerCode: null })).toBe('BUILTIN')
  })
})

describe('extractDecisionProtocolMode', () => {
  it('defaults legacy or missing snapshots to STRICT_JSON and reads NATIVE_TOOL_CALL', () => {
    expect(extractDecisionProtocolMode(null)).toBe('STRICT_JSON')
    expect(extractDecisionProtocolMode({ executionSettings: {} })).toBe('STRICT_JSON')
    expect(extractDecisionProtocolMode({ executionSettings: { decisionProtocolMode: 'STRICT_JSON' } })).toBe('STRICT_JSON')
    expect(extractDecisionProtocolMode({ executionSettings: { decisionProtocolMode: 'NATIVE_TOOL_CALL' } })).toBe('NATIVE_TOOL_CALL')
    expect(decisionProtocolLabel('NATIVE_TOOL_CALL')).toContain('NATIVE_TOOL_CALL')
    expect(decisionProtocolLabel('STRICT_JSON')).toContain('STRICT_JSON')
  })
})

describe('extractConversationContext', () => {
  it('returns null when conversationContext is absent and parses valid frozen context', () => {
    expect(extractConversationContext(null)).toBeNull()
    expect(extractConversationContext({})).toBeNull()
    expect(extractConversationContext({
      conversationContext: {
        conversationId: '9007199254740993',
        turnIndex: 2,
        windowPolicyVersion: 'conversation-window-v1',
        maxHistoryTurns: 6,
        maxHistoryTokens: 1500,
        omittedTurnCount: 1,
        historyTurns: [{ taskId: '9007199254740994', turnIndex: 1, userInput: 'q', finalAnswer: 'a' }],
      },
    })).toEqual({
      conversationId: '9007199254740993',
      turnIndex: 2,
      windowPolicyVersion: 'conversation-window-v1',
      maxHistoryTurns: 6,
      maxHistoryTokens: 1500,
      omittedTurnCount: 1,
      historyTurnCount: 1,
    })
  })
})
