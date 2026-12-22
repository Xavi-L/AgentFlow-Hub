import { afterEach, describe, expect, it, vi } from 'vitest'
import { http } from './api'
import { conversationApi } from './conversation-api'
import { clearSession, setSession } from './session'

const login = () => setSession({
  accessToken: 'jwt-token',
  tokenType: 'Bearer',
  expiresIn: 3600,
  user: { id: '1', username: 'owner', displayName: 'Owner', role: 'USER' },
})

afterEach(() => {
  clearSession()
  vi.restoreAllMocks()
})

describe('conversationApi', () => {
  it('lists, creates, gets, updates and deletes owner-scoped conversations preserving large IDs as strings', async () => {
    login()
    const spy = vi.spyOn(http, 'request')
      .mockResolvedValueOnce({
        status: 201,
        data: JSON.stringify({
          code: 'OK',
          message: 'Conversation created',
          data: {
            conversationId: '9007199254740993',
            agentId: '301',
            title: '新会话',
            status: 'ACTIVE',
            turnCount: 0,
            hasActiveTask: false,
            createdAt: '2026-12-22T10:00:00Z',
            updatedAt: '2026-12-22T10:00:00Z',
          },
        }),
      } as never)
      .mockResolvedValueOnce({
        status: 200,
        data: JSON.stringify({
          code: 'OK',
          message: 'success',
          data: {
            items: [{
              conversationId: '9007199254740993',
              agentId: '301',
              title: '帮我分析支付失败原因',
              status: 'ACTIVE',
              turnCount: 2,
              lastTaskId: '9007199254740999',
              hasActiveTask: false,
              createdAt: '2026-12-22T10:00:00Z',
              updatedAt: '2026-12-22T10:05:00Z',
            }],
            page: 1,
            pageSize: 20,
            total: 1,
            hasNext: false,
          },
        }),
      } as never)
      .mockResolvedValueOnce({
        status: 200,
        data: JSON.stringify({
          code: 'OK',
          message: 'Conversation retrieved',
          data: {
            conversationId: '9007199254740993',
            agentId: '301',
            title: '帮我分析支付失败原因',
            status: 'ACTIVE',
            turnCount: 1,
            lastTaskId: '9007199254740994',
            hasActiveTask: false,
            createdAt: '2026-12-22T10:00:00Z',
            updatedAt: '2026-12-22T10:01:00Z',
            turns: [{
              taskId: '9007199254740994',
              turnIndex: 1,
              status: 'COMPLETED',
              userInput: '帮我分析支付失败原因',
              finalAnswer: '请提供订单号',
              citations: [],
              createdAt: '2026-12-22T10:00:10Z',
              completedAt: '2026-12-22T10:00:20Z',
            }],
          },
        }),
      } as never)
      .mockResolvedValueOnce({
        status: 200,
        data: JSON.stringify({
          code: 'OK',
          message: 'Conversation updated',
          data: {
            conversationId: '9007199254740993',
            agentId: '301',
            title: '支付归档',
            status: 'ARCHIVED',
            turnCount: 1,
            hasActiveTask: false,
            createdAt: '2026-12-22T10:00:00Z',
            updatedAt: '2026-12-22T10:06:00Z',
          },
        }),
      } as never)
      .mockResolvedValueOnce({
        status: 200,
        data: JSON.stringify({ code: 'OK', message: 'Conversation deleted', data: null }),
      } as never)

    const created = await conversationApi.create('301')
    expect(created.conversationId).toBe('9007199254740993')

    const listed = await conversationApi.listByAgent('301')
    expect(listed.items).toHaveLength(1)
    expect(listed.items[0].lastTaskId).toBe('9007199254740999')

    const detail = await conversationApi.get('9007199254740993')
    expect(detail.turns[0].taskId).toBe('9007199254740994')
    expect(detail.turns[0].turnIndex).toBe(1)

    const updated = await conversationApi.update('9007199254740993', { title: '支付归档', status: 'ARCHIVED' })
    expect(updated.status).toBe('ARCHIVED')

    await conversationApi.remove('9007199254740993')
    expect(spy).toHaveBeenCalledTimes(5)
    expect(spy.mock.calls[4][0]).toMatchObject({ method: 'DELETE', url: '/conversations/9007199254740993' })
  })
})
