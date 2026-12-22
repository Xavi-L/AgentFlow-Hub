import { ApiError, request } from './api'
import { resourceId } from './sequence'
import type { ConversationDetail, ConversationStatus, ConversationSummary, Page } from './types'

function normalizeSummary(item: ConversationSummary): ConversationSummary {
  resourceId(item.conversationId)
  resourceId(item.agentId)
  if (item.lastTaskId != null) resourceId(item.lastTaskId)
  if (item.activeTaskId != null) resourceId(item.activeTaskId)
  if (typeof item.title !== 'string' || !item.title.trim()) {
    throw new ApiError('会话标题格式错误', 0, 'INVALID_RESPONSE')
  }
  if (item.status !== 'ACTIVE' && item.status !== 'ARCHIVED') {
    throw new ApiError('会话状态格式错误', 0, 'INVALID_RESPONSE')
  }
  return item
}

function normalizeDetail(detail: ConversationDetail): ConversationDetail {
  normalizeSummary(detail)
  if (!Array.isArray(detail.turns)) {
    throw new ApiError('会话轮次格式错误', 0, 'INVALID_RESPONSE')
  }
  detail.turns.forEach((turn) => {
    resourceId(turn.taskId)
    if (!Number.isInteger(turn.turnIndex) || turn.turnIndex < 1) {
      throw new ApiError('会话轮次序号格式错误', 0, 'INVALID_RESPONSE')
    }
    if (!Array.isArray(turn.citations)) {
      throw new ApiError('会话引用格式错误', 0, 'INVALID_RESPONSE')
    }
  })
  return detail
}

export const conversationApi = {
  async listByAgent(agentId: string, page = 1, signal?: AbortSignal): Promise<Page<ConversationSummary>> {
    const result = await request<Page<ConversationSummary>>(
      'GET',
      `/agents/${resourceId(agentId)}/conversations?page=${page}&pageSize=20`,
      undefined,
      { signal },
    )
    result.items.forEach(normalizeSummary)
    return result
  },

  async create(agentId: string, title?: string, signal?: AbortSignal): Promise<ConversationSummary> {
    const body = title && title.trim() ? { title: title.trim() } : {}
    const created = await request<ConversationSummary>(
      'POST',
      `/agents/${resourceId(agentId)}/conversations`,
      body,
      { signal },
    )
    return normalizeSummary(created)
  },

  async get(conversationId: string, signal?: AbortSignal): Promise<ConversationDetail> {
    const detail = await request<ConversationDetail>(
      'GET',
      `/conversations/${resourceId(conversationId)}`,
      undefined,
      { signal },
    )
    return normalizeDetail(detail)
  },

  async update(
    conversationId: string,
    patch: { title?: string; status?: ConversationStatus },
    signal?: AbortSignal,
  ): Promise<ConversationSummary> {
    const body: { title?: string; status?: ConversationStatus } = {}
    if (patch.title !== undefined) body.title = patch.title
    if (patch.status !== undefined) body.status = patch.status
    const updated = await request<ConversationSummary>(
      'PATCH',
      `/conversations/${resourceId(conversationId)}`,
      body,
      { signal },
    )
    return normalizeSummary(updated)
  },

  async remove(conversationId: string, signal?: AbortSignal): Promise<void> {
    await request<null>('DELETE', `/conversations/${resourceId(conversationId)}`, undefined, { signal })
  },
}
