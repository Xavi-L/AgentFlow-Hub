export type Decimal = string
export type Json = null | boolean | number | string | Json[] | { [key: string]: Json }
export type TaskStatus = 'QUEUED' | 'RUNNING' | 'WAITING_APPROVAL' | 'COMPLETED' | 'FAILED' | 'CANCELLED' | 'TIMED_OUT'
export type ApprovalStatus = 'PENDING' | 'APPROVED' | 'REJECTED' | 'EXPIRED' | 'CANCELLED'
export interface PendingApprovalSummary {
  approvalId: Decimal
  stepId: Decimal
  toolId?: Decimal | null
  toolCode: string
  toolName: string
  sideEffectClass: string
  argumentsSnapshot: Json
  status: ApprovalStatus
  expiresAt: string
  createdAt: string
}
export interface ApprovalRecord {
  approvalId: Decimal
  taskId: Decimal
  stepId: Decimal
  toolId: Decimal
  toolCode: string
  toolName: string
  sideEffectClass: string
  argumentsSnapshot: Json
  argumentsHash: string
  policyCheckLogId?: Decimal | null
  status: ApprovalStatus
  decisionBy?: Decimal | null
  decisionComment?: string | null
  decidedAt?: string | null
  expiresAt: string
  createdAt: string
  updatedAt: string
}
export interface User { id: Decimal; username: string; displayName: string; role: string }
export interface LoginResponse { accessToken: string; tokenType: string; expiresIn: number; user: User }
export interface Page<T> { items: T[]; page: number; pageSize: number; total: number | Decimal; hasNext: boolean }
export interface Agent { id: Decimal; name: string; description: string | null; status: string; modelProvider: string; modelName: string }
export interface TaskConversation {
  conversationId: Decimal
  turnIndex: number
}
export type ConversationStatus = 'ACTIVE' | 'ARCHIVED'
export interface ConversationSummary {
  conversationId: Decimal
  agentId: Decimal
  title: string
  status: ConversationStatus
  turnCount: number
  lastTaskId?: Decimal | null
  hasActiveTask: boolean
  activeTaskId?: Decimal | null
  createdAt: string
  updatedAt: string
}
export interface ConversationTurn {
  taskId: Decimal
  turnIndex: number
  status: TaskStatus
  phase?: string | null
  terminationReason?: string | null
  userInput: string
  finalAnswer?: string | null
  citations: Json[]
  errorCode?: string | null
  errorMessage?: string | null
  createdAt: string
  completedAt?: string | null
}
export interface ConversationDetail extends ConversationSummary {
  turns: ConversationTurn[]
}
export interface TaskSummary {
  taskId: Decimal; agentId: Decimal; status: TaskStatus; phase: string | null
  terminationReason: string | null; userInput: string; createdAt: string; updatedAt: string; completedAt: string | null
  conversation?: TaskConversation | null
}
export type TaskRecoveryUsage = {
  inputTokens: number; outputTokens: number; totalTokens: number; tokenUsageQuality: string
}
export type TaskRecovery = {
  schemaVersion: 'task-recovery-v1'; mode: 'CONTROLLED_SINGLE_HOST'; recoveryRunId: string; recoveredAt: string
  previousStatus: 'QUEUED' | 'RUNNING'; reasonCode: 'TASK_RESTART_INTERRUPTED' | 'TASK_RESTART_DISPATCH_LOST'
  executionOutcome: 'NOT_STARTED' | 'UNKNOWN'; recordCompleteness: 'COMPLETE' | 'UNCONFIRMED'
  counterCompleteness: 'COMPLETE' | 'UNCONFIRMED'; recordedUsage: TaskRecoveryUsage
  recordedLlmCalls: number; recordedToolCalls: number; previousTaskUsage: TaskRecoveryUsage
  queuedCancellationAnomaly?: boolean
}
/** Persisted identity of new tasks; historical v1/v2 tasks can have no association. */
export interface TaskConfiguration {
  configVersionId: Decimal; configHash: string; effectiveConfigHash: string; hashAlgorithmVersion: string
}
export interface Task extends TaskSummary {
  maxDecisionTurns: number; maxToolCalls: number; maxTotalTokens: number; reservedFinalTokens: number
  decisionTurnsUsed: number; toolCallsUsed: number; inputTokens: number; outputTokens: number; totalTokens: number
  tokenUsageQuality: string; finalAnswer: string | null; citations: Json[]
  errorCode: string | null; errorMessage: string | null; cancelRequestedAt: string | null
  startedAt: string | null; lastEventSequence: Decimal
  recovery?: TaskRecovery | null
  configuration?: TaskConfiguration | null
  pendingApproval?: PendingApprovalSummary | null
}
export const EVENT_TYPES = [
  'TASK_CREATED', 'TASK_STARTED', 'PHASE_CHANGED', 'RAG_FINISHED', 'DECISION_FINISHED',
  'TOOL_STARTED', 'TOOL_FINISHED', 'APPROVAL_REQUIRED', 'APPROVAL_RESOLVED',
  'FINAL_GENERATION_STARTED', 'ANSWER_CHUNK',
  'TASK_COMPLETED', 'TASK_FAILED', 'TASK_CANCELLED', 'TASK_TIMED_OUT',
] as const
export type EventType = typeof EVENT_TYPES[number]
export interface TaskEvent {
  id?: Decimal; taskId: Decimal; sequenceNo: Decimal; eventType: EventType
  createdAt: string; payload: Record<string, Json>
}
export interface TraceLlmCall {
  id: Decimal; callType: string; provider: string; requestedModel: string; resolvedModel: string | null
  requestSnapshot: Json; responseText: string | null; finishReason: string | null; providerRequestId: string | null
  inputTokens: number | null; outputTokens: number | null; totalTokens: number | null; usageQuality: string
  latencyMs: number | Decimal; status: string; errorCode: string | null; errorMessage: string | null; createdAt: string
  firstTokenLatencyMs?: number | Decimal | null; streamingApplied?: boolean | null
}
export interface TraceRagHit {
  id: Decimal; rankNo: number; citationId: string; chunkIdSnapshot: Decimal; documentIdSnapshot: Decimal
  knowledgeBaseIdSnapshot: Decimal; vectorGeneration: number | Decimal; score: number
  contentSnapshot: string; metadataSnapshot: Json; createdAt: string
}
export interface TraceRagRetrieval {
  id: Decimal; query: string; embeddingProfileCode: string; corpusSnapshot: Json; topK: number
  similarityThreshold: number; candidateCount: number; validHitCount: number; staleHitCount: number
  latencyMs: number | Decimal; status: string; errorCode: string | null; errorMessage: string | null
  createdAt: string; hits: TraceRagHit[]
  retrievalMode?: string | null; vectorCandidateCount?: number | null; lexicalCandidateCount?: number | null
  rerankApplied?: boolean | null; rerankModel?: string | null
  vectorLatencyMs?: number | Decimal | null; lexicalLatencyMs?: number | Decimal | null; rerankLatencyMs?: number | Decimal | null
}
export interface TraceToolCall {
  id: Decimal; toolId: Decimal; toolCode: string; toolName: string; arguments: Json; result: Json
  status: string; retryCount: number; latencyMs: number | null; errorCode: string | null; errorMessage: string | null
  startedAt: string | null; finishedAt: string | null; createdAt: string
  toolType?: string; mcpServerCode?: string | null
}
export interface TraceStep {
  id: Decimal; stepIndex: number; stepType: string; status: string; title: string; summary: Json
  errorCode: string | null; errorMessage: string | null; startedAt: string | null; endedAt: string | null
  latencyMs: number | Decimal | null; createdAt: string
  llmCalls: TraceLlmCall[]; ragRetrievals: TraceRagRetrieval[]; toolCalls: TraceToolCall[]
}
export interface TracePolicyCheck {
  id: Decimal
  stepId: Decimal
  toolId: Decimal
  toolCode: string
  policyVersion: string
  decision: string
  policyCodes: string[]
  safeReason: string
  inputFingerprint: string
  createdAt: string
}
export interface TraceApproval {
  id: Decimal
  stepId: Decimal
  toolId: Decimal
  toolCode: string
  toolName: string
  sideEffectClass: string
  argumentsSnapshot: Json
  argumentsHash: string
  policyCheckLogId?: Decimal | null
  status: ApprovalStatus
  decisionBy?: Decimal | null
  decisionComment?: string | null
  decidedAt?: string | null
  expiresAt: string
  createdAt: string
  updatedAt: string
}
export interface TaskTrace {
  task: Task; executionSnapshot: Json; steps: TraceStep[]; events: TaskEvent[]
  policyChecks?: TracePolicyCheck[]; approvals?: TraceApproval[]
}
export const isTerminal = (status?: string): boolean => ['COMPLETED', 'FAILED', 'CANCELLED', 'TIMED_OUT'].includes(status ?? '')
