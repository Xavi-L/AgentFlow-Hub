import { afterEach, describe, expect, it, vi } from 'vitest'
import { http } from './api'
import { approvalApi, onApprovalsChanged } from './approval-api'
import { clearSession, setSession } from './session'
import type { ApprovalRecord } from './types'

const login = () => setSession({
  accessToken: 'token',
  tokenType: 'Bearer',
  expiresIn: 3600,
  user: { id: '1', username: 'alice', displayName: 'Alice', role: 'USER' },
})

const sample = (patch: Partial<ApprovalRecord> = {}): ApprovalRecord => ({
  approvalId: '9007199254740993',
  taskId: '9007199254740994',
  stepId: '9007199254740995',
  toolId: '300000000000000001',
  toolCode: 'payment_issue_ticket_create',
  toolName: '支付异常排查工单创建',
  sideEffectClass: 'IDEMPOTENT_WRITE',
  argumentsSnapshot: { orderNo: 'order_1024', issueType: 'PAYMENT_TIMEOUT', summary: 'timeout' },
  argumentsHash: 'a'.repeat(64),
  policyCheckLogId: '9007199254740996',
  status: 'PENDING',
  decisionBy: null,
  decisionComment: null,
  decidedAt: null,
  expiresAt: '2026-12-24T02:00:00Z',
  createdAt: '2026-12-24T01:50:00Z',
  updatedAt: '2026-12-24T01:50:00Z',
  ...patch,
})

const reply = (data: unknown, status = 200) => ({ status, data: JSON.stringify({ code: 'OK', data }) })

afterEach(() => { clearSession(); vi.restoreAllMocks() })

describe('approvalApi wire contract', () => {
  it('lists pending approvals, inspects one, and approves/rejects with trimmed comment while notifying listeners', async () => {
    login()
    const notified = vi.fn()
    const off = onApprovalsChanged(notified)
    const send = vi.spyOn(http, 'request')
      .mockResolvedValueOnce(reply({ items: [sample()], page: 1, pageSize: 20, total: '1', hasNext: false }))
      .mockResolvedValueOnce(reply(sample()))
      .mockResolvedValueOnce(reply(sample({ status: 'APPROVED', decisionBy: '1', decisionComment: 'ok' })))
      .mockResolvedValueOnce(reply(sample({ status: 'REJECTED', decisionBy: '1', decisionComment: null })))

    const page = await approvalApi.list('PENDING', 1, 20)
    expect(page.items).toHaveLength(1)
    expect(page.items[0]!.approvalId).toBe('9007199254740993')

    const single = await approvalApi.get('9007199254740993')
    expect(single.toolCode).toBe('payment_issue_ticket_create')

    const approved = await approvalApi.approve('9007199254740993', '  ok  ')
    expect(approved.status).toBe('APPROVED')
    expect(send).toHaveBeenCalledWith(expect.objectContaining({
      method: 'POST',
      url: '/approvals/9007199254740993/approve',
      data: { comment: 'ok' },
    }))

    const rejected = await approvalApi.reject('9007199254740993', '   ')
    expect(rejected.status).toBe('REJECTED')
    expect(send).toHaveBeenCalledWith(expect.objectContaining({
      method: 'POST',
      url: '/approvals/9007199254740993/reject',
      data: {},
    }))
    expect(notified).toHaveBeenCalledTimes(2)
    off()
  })

  it('rejects invalid approval payloads and malformed IDs fail-closed', async () => {
    login()
    vi.spyOn(http, 'request').mockResolvedValueOnce(reply({ approvalId: '1', status: 'UNKNOWN' }))
    await expect(approvalApi.get('1')).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
    await expect(approvalApi.approve('0')).rejects.toThrow()
  })
})
