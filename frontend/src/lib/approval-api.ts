import { ApiError, request } from './api'
import { resourceId, sequence } from './sequence'
import type { ApprovalRecord, ApprovalStatus, Page } from './types'

const APPROVAL_STATUSES: readonly ApprovalStatus[] = ['PENDING', 'APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED']
const approvalListeners = new Set<() => void>()

export function onApprovalsChanged(listener: () => void): () => void {
  approvalListeners.add(listener)
  return () => { approvalListeners.delete(listener) }
}

export function notifyApprovalsChanged(): void {
  approvalListeners.forEach((listener) => {
    try { listener() } catch { /* ignore listener errors */ }
  })
}

function normalizeApproval(value: ApprovalRecord): ApprovalRecord {
  if (!value || typeof value !== 'object') throw new Error('Invalid approval')
  resourceId(value.approvalId)
  resourceId(value.taskId)
  resourceId(value.stepId)
  resourceId(value.toolId)
  if (typeof value.toolCode !== 'string' || !value.toolCode
    || typeof value.toolName !== 'string' || !value.toolName
    || typeof value.sideEffectClass !== 'string' || !value.sideEffectClass
    || !APPROVAL_STATUSES.includes(value.status)
    || typeof value.expiresAt !== 'string' || typeof value.createdAt !== 'string' || typeof value.updatedAt !== 'string') {
    throw new Error('Invalid approval fields')
  }
  if (value.policyCheckLogId === undefined) value.policyCheckLogId = null
  if (value.decisionBy === undefined) value.decisionBy = null
  if (value.decisionComment === undefined) value.decisionComment = null
  if (value.decidedAt === undefined) value.decidedAt = null
  return value
}

function checked<T>(value: T, validate: (v: T) => void, write = false): T {
  try { validate(value); return value } catch {
    throw new ApiError('审批响应格式异常，请刷新页面核对最新状态', 0, 'INVALID_RESPONSE', write)
  }
}

export const approvalApi = {
  async list(status?: ApprovalStatus | '', page = 1, pageSize = 20, signal?: AbortSignal): Promise<Page<ApprovalRecord>> {
    const params = new URLSearchParams({ page: String(page), pageSize: String(pageSize) })
    if (status) params.set('status', status)
    return checked(
      await request<Page<ApprovalRecord>>('GET', `/approvals?${params.toString()}`, undefined, { signal }),
      (result) => {
        if (!Array.isArray(result.items) || typeof result.hasNext !== 'boolean') throw new Error('Invalid approval page')
        sequence(result.total)
        result.items.forEach(normalizeApproval)
      },
    )
  },

  async get(approvalId: string, signal?: AbortSignal): Promise<ApprovalRecord> {
    return checked(
      await request<ApprovalRecord>('GET', `/approvals/${resourceId(approvalId)}`, undefined, { signal }),
      normalizeApproval,
    )
  },

  async approve(approvalId: string, comment?: string, signal?: AbortSignal): Promise<ApprovalRecord> {
    const trimmed = comment?.trim()
    const body = trimmed ? { comment: trimmed } : {}
    const record = checked(
      await request<ApprovalRecord>('POST', `/approvals/${resourceId(approvalId)}/approve`, body, { signal }),
      normalizeApproval,
      true,
    )
    notifyApprovalsChanged()
    return record
  },

  async reject(approvalId: string, comment?: string, signal?: AbortSignal): Promise<ApprovalRecord> {
    const trimmed = comment?.trim()
    const body = trimmed ? { comment: trimmed } : {}
    const record = checked(
      await request<ApprovalRecord>('POST', `/approvals/${resourceId(approvalId)}/reject`, body, { signal }),
      normalizeApproval,
      true,
    )
    notifyApprovalsChanged()
    return record
  },
}
