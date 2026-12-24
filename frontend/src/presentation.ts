import type { Task } from './lib/types'

export const statuses: Record<string, string> = {
  QUEUED: '等待执行', RUNNING: '执行中', WAITING_APPROVAL: '等待人工确认', COMPLETED: '已完成', FAILED: '执行失败', CANCELLED: '已取消', TIMED_OUT: '已超时',
}
export const approvalStatuses: Record<string, string> = {
  PENDING: '待审批', APPROVED: '已批准', REJECTED: '已拒绝', EXPIRED: '已过期', CANCELLED: '已取消',
}
export const policyDecisions: Record<string, string> = {
  ALLOW: '允许执行', ALLOW_WITH_WARNING: '告警放行', BLOCK: '策略拦截', REQUIRE_APPROVAL: '需要人工审批',
}
export const sideEffectLabels: Record<string, string> = {
  READ_ONLY: '只读', IDEMPOTENT_WRITE: '需人工确认（写操作）', NON_IDEMPOTENT_WRITE: '不可重试写操作（受限）',
}
export const retrievalModeLabels: Record<string, string> = {
  VECTOR_ONLY: '仅向量 (VECTOR_ONLY)',
  HYBRID_RRF: 'Hybrid RRF (HYBRID_RRF)',
  HYBRID_RRF_RERANK: 'Hybrid + Rerank (HYBRID_RRF_RERANK)',
}
export const phases: Record<string, string> = {
  PREPARING: '准备执行配置', RETRIEVING: '检索知识库', DECIDING: '判断下一步动作', EXECUTING_TOOL: '查询业务数据', GENERATING: '生成最终答案',
}
export const connections: Record<string, string> = {
  idle: '尚未连接', loading: '恢复历史记录', connecting: '正在连接', connected: '已连接', reconnecting: '正在重连', offline: '连接中断', stopped: '已停止连接', closed: '连接已结束',
}
export const eventNames: Record<string, string> = {
  TASK_CREATED: '任务已创建', TASK_STARTED: '开始执行', PHASE_CHANGED: '阶段变化', RAG_FINISHED: '知识检索完成', DECISION_FINISHED: '决策完成', TOOL_STARTED: '工具开始执行', TOOL_FINISHED: '工具执行结束', APPROVAL_REQUIRED: '等待人工审批', APPROVAL_RESOLVED: '审批已处理', FINAL_GENERATION_STARTED: '开始生成答案', ANSWER_CHUNK: '答案已持久化', TASK_COMPLETED: '任务完成', TASK_FAILED: '任务失败', TASK_CANCELLED: '任务已取消', TASK_TIMED_OUT: '任务超时',
}
export function timestamp(value: unknown) {
  if (typeof value !== 'string' || !value) return '—'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN', { hour12: false })
}
export function pretty(value: unknown) { return JSON.stringify(value, (_, v) => typeof v === 'bigint' ? v.toString() : v, 2) }
export function message(error: unknown) { return error instanceof Error ? error.message : '请求失败，请稍后重试。' }

const modelFailures: Record<string, string> = {
  TASK_RESTART_INTERRUPTED: '本地执行进程中断，外部结果未确认。',
  TASK_RESTART_DISPATCH_LOST: '调度随执行进程退出丢失，任务已收尾。',
  AGENT_LLM_OUTPUT_LIMIT: '模型达到输出上限，未生成完整有效内容。请在 Agent 高级设置中检查对应的决策或最终回答输出上限，并核对任务总预算与超时。',
  AGENT_LLM_EMPTY_RESPONSE: '模型未返回有效内容。请检查模型兼容性、思考策略和输出上限。',
  AGENT_LLM_TIMEOUT: '模型调用超时。请检查单次模型调用超时、任务总超时及模型服务状态。',
  AGENT_LLM_REJECTED: '模型服务拒绝了请求。请检查模型名称、输出格式和思考策略是否受支持，并查看 Trace 中的诊断。',
  AGENT_INVALID_DECISION: '模型返回的决策不符合要求。请检查决策输出格式与模型兼容性，并查看 Trace 中的响应。',
  DECISION_PROTOCOL_UNSUPPORTED: '当前所选模型未开放或不支持该决策协议模式，请切换回严格 JSON 或继承部署默认。',
  RETRIEVAL_MODE_UNSUPPORTED: '当前部署不支持所选 RAG 检索模式（例如未启用 Rerank 提供方），请切换为仅向量或 Hybrid RRF。',
  RERANK_PROVIDER_FAILED: 'Rerank 服务重排失败或响应异常，请检查 Rerank 提供方配置与状态。',
  LLM_STREAM_INTERRUPTED: '模型流式生成中途中断，未认证草稿已丢弃，请重试任务。',
  CONVERSATION_NOT_FOUND: '会话不存在或无权访问。',
  CONVERSATION_ARCHIVED: '该会话已归档，无法继续提交新轮次。',
  CONVERSATION_TASK_IN_PROGRESS: '当前会话已有任务正在执行，请等待本轮结束后再提交下一轮。',
  MCP_SERVER_DISABLED: '所属 MCP Server 已禁用，工具调用已被立即熔断阻断。',
  MCP_TOOL_SCHEMA_DRIFT: '该 MCP 工具存在未确认的 Schema 漂移，已被降级阻断。',
  TOOL_DEFINITION_CHANGED: '任务运行期检测到工具定义与冻结快照不一致，已拒绝执行。',
  MCP_TOOL_EXECUTION_FAILED: '远端 MCP 工具执行返回错误或失败，请查看 Trace 详情。',
  MCP_RESULT_TOO_LARGE: '远端 MCP 工具响应体超过安全大小上限，已被拒绝。',
  MCP_ENDPOINT_NOT_ALLOWED: 'MCP 端点未通过安全白名单或 SSRF/重定向校验，已拦截。',
  MCP_PROTOCOL_ERROR: '远端 MCP Server 返回了不符合协议规范的响应。',
  MCP_SERVER_UNREACHABLE: '无法连接到远端 MCP Server，请检查服务状态与网络边界。',
  TOOL_TIMEOUT: '工具调用超过安全超时上限，已中止执行。',
  TOOL_POLICY_BLOCKED: '工具调用未通过 ToolPolicy 安全策略校验，已被阻断。',
  TOOL_APPROVAL_REJECTED: '人工审批已拒绝该写工具调用，未执行任何写入操作。',
  APPROVAL_NOT_FOUND: '审批单不存在或无权访问。',
  APPROVAL_ALREADY_DECIDED: '该审批单已被处理，无法重复做出冲突决定。',
  APPROVAL_EXPIRED: '该审批单已超过有效等待窗口并自动失效，任务已超时结束。',
  TOOL_OUTCOME_UNKNOWN: '写工具执行超时或被中断，外部写入结果未知；平台已禁止自动重试，请先人工核实后再决定。',
  OUTCOME_UNKNOWN: '写工具执行超时或被中断，外部写入结果未知；平台已禁止自动重试，请先人工核实后再决定。',
}

export const mcpSyncStatuses: Record<string, string> = {
  SUCCESS: '同步成功', PARTIAL: '部分同步', FAILED: '同步失败',
}

export const mcpSyncActions: Record<string, string> = {
  CREATED: '新增', UPDATED: '更新', DRIFTED: '漂移降级', SKIPPED: '已跳过', MISSING: '远端缺失', UNCHANGED: '无变更',
}
/** Present actionable guidance without altering the stored public error code or evidence. */
export function taskFailureMessage(code: string, original?: string | null): string {
  return modelFailures[code] || original || '任务执行失败，请查看 Trace。'
}

export function taskStatusLabel(task: Pick<Task, 'status' | 'recovery'>): string {
  if (!task.recovery) return statuses[task.status] || task.status
  const interrupted = task.recovery.previousStatus === 'RUNNING' ? '执行' : '调度'
  return task.status === 'CANCELLED' ? `已取消，${interrupted}曾中断` : `${interrupted}中断`
}

export function recoveryUsageMessage(task: Pick<Task, 'recovery'>): string {
  const recovery = task.recovery
  if (!recovery) return ''
  const total = recovery.recordedUsage.totalTokens
  if (recovery.recordCompleteness === 'UNCONFIRMED' || recovery.counterCompleteness === 'UNCONFIRMED') {
    return total === 0 ? '当前无已记录用量，完整性未确认。' : `已记录 ${total} tokens，可能不完整。`
  }
  return `本地未开始执行，已记录用量为 ${total} tokens。`
}
