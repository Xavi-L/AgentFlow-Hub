import { test, expect } from '@playwright/test'
import { execFileSync } from 'node:child_process'
import { writeFile } from 'node:fs/promises'
import path from 'node:path'
import { parseJson } from '../src/lib/sequence'

test.skip(!process.env.V12C_REAL_BROWSER, 'Requires scripts/v12c-real-provider-acceptance.sh')

const PG_BIN = process.env.V12C_REAL_PG_BIN!
const PG_PORT = process.env.V12C_REAL_PG_PORT!
const PG_USER = process.env.V12C_REAL_PG_USER || 'v12c_real'
const PG_DB = process.env.V12C_REAL_PG_DB || 'agentflow_v12c_real'
const USERNAME = process.env.V12C_REAL_USERNAME!
const PASSWORD = process.env.V12C_REAL_PASSWORD!
const DEMO_FILE = process.env.V47_DEMO_FILE!
const CHAT_MODEL = process.env.OPENAI_CHAT_MODEL || 'glm-5.2'
const TASK_TIMEOUT_MS = Number(process.env.V47_TASK_TIMEOUT_SECONDS || 300) * 1000

function psqlScalar(sql: string): string {
  return execFileSync(`${PG_BIN}/psql`, [
    '-h', '127.0.0.1', '-p', PG_PORT, '-U', PG_USER, '-d', PG_DB, '-v', 'ON_ERROR_STOP=1', '-tAc', sql,
  ], { encoding: 'utf8' }).trim()
}

test('Real browser + real glm-5.2 + DashScope + Qdrant: read-only evidence -> write tool -> human approve -> single ticket -> final answer & Trace/Episode audit', async ({ page }, info) => {
  // 1. Register user via public API (fresh DB has no pre-seeded user) and sign in via real browser login page
  const regResp = await page.request.post('/api/v1/auth/register', {
    data: { username: USERNAME, password: PASSWORD, displayName: 'V12C Real Reviewer' },
  })
  expect(regResp.status()).toBe(201)

  await page.goto('/knowledge-bases')
  await expect(page).toHaveURL(/\/login/)
  await page.getByLabel('用户名').fill(USERNAME)
  await page.getByLabel('密码', { exact: true }).fill(PASSWORD)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page).toHaveURL(url => url.pathname === '/knowledge-bases')
  const token = await page.evaluate(() => JSON.parse(sessionStorage.getItem('agentflow.session.v1')!).token as string)
  expect(token.length > 0).toBe(true)

  // 2. Create Knowledge Base, upload SOP markdown, parse & vectorize via real DashScope + Qdrant to READY
  const kbName = `V12C 真实支付审批手册 ${Date.now()}`
  await page.getByLabel('名称', { exact: true }).fill(kbName)
  await page.getByLabel('描述（选填）').fill('Real-provider HITL ticket SOP')
  await page.getByRole('button', { name: '创建知识库 →', exact: true }).click()
  await expect(page).toHaveURL(/\/knowledge-bases\/\d+$/)
  const kbId = page.url().split('/').at(-1)!

  await page.getByLabel('TXT / MD 单文件').setInputFiles(DEMO_FILE)
  await page.getByRole('button', { name: '上传文档', exact: true }).click()
  const documentRow = page.locator('[data-document-id]')
  await expect(documentRow).toHaveCount(1)
  await expect(documentRow).toContainText(path.basename(DEMO_FILE))
  const documentId = (await documentRow.getAttribute('data-document-id'))!

  await page.getByRole('button', { name: '解析待处理文档', exact: true }).click()
  await expect(documentRow.locator('[data-readiness]')).toHaveAttribute('data-readiness', 'INDEXING', { timeout: 30_000 })

  await page.getByRole('button', { name: '向量化待处理分块', exact: true }).click()
  await expect.poll(async () => {
    const resp = await page.request.get(`/api/v1/documents/${documentId}`, {
      headers: { Authorization: `Bearer ${token}` },
    })
    const doc = (parseJson(await resp.text()) as any).data
    return doc.retrievalReadiness
  }, { timeout: 90_000, intervals: [1000, 3000, 3000] }).toBe('READY')
  await page.getByRole('button', { name: '刷新状态', exact: true }).click()
  await expect(documentRow.locator('[data-readiness]')).toHaveAttribute('data-readiness', 'READY')

  // 3. Create Agent configured with real glm-5.2, bind KB + order_query + payment_log_query + payment_issue_ticket_create
  await page.getByRole('link', { name: 'Agent', exact: true }).click()
  await expect(page).toHaveURL(url => url.pathname === '/agents')
  for (const [label, value] of Object.entries({
    '名称': 'V12C Real HITL Agent',
    '描述': 'Real-model read-only diagnosis + governed write ticket with human approval',
    systemPrompt: '你是支付异常排查助手。收到订单支付失败排查并建单请求时，必须先分别调用 order_query 和 payment_log_query 核查订单 order_1024 的真实数据，再调用 payment_issue_ticket_create 为 order_1024 创建支付异常工单（issueType 使用 PAYMENT_TIMEOUT）；收到建单成功结果后选择 FINISH，并在最终中文回答中明确写出订单号 order_1024、错误码 E_PAY_TIMEOUT、已创建的工单号，并引用知识库依据 [S1]。',
    modelName: CHAT_MODEL,
    temperature: '0.1',
    topP: '0.8',
    maxSteps: '8',
    maxToolCalls: '5',
    maxTokens: '50000',
    timeoutSeconds: '300',
  })) {
    await page.getByLabel(label, { exact: true }).fill(value)
  }
  await page.getByRole('button', { name: '创建 Agent →', exact: true }).click()
  await expect(page).toHaveURL(/\/agents\/\d+$/)
  const agentId = page.url().split('/').at(-1)!

  const kbSection = page.getByTestId('knowledge-bindings')
  await kbSection.getByRole('checkbox', { name: kbName, exact: true }).check()
  await kbSection.getByRole('button', { name: '保存知识库绑定', exact: true }).click()
  await expect(kbSection).toContainText('与已读绑定一致', { timeout: 15_000 })

  const toolSection = page.getByTestId('tool-bindings')
  const writeOption = toolSection.locator('label.binding-option', { hasText: 'payment_issue_ticket_create' })
  await expect(writeOption.getByTestId('tool-side-effect-badge')).toHaveText('需人工确认（写操作）')
  await toolSection.getByRole('checkbox', { name: 'order_query', exact: true }).check()
  await toolSection.getByRole('checkbox', { name: 'payment_log_query', exact: true }).check()
  await toolSection.getByRole('checkbox', { name: 'payment_issue_ticket_create', exact: true }).check()
  await toolSection.getByRole('button', { name: '保存工具绑定', exact: true }).click()
  await expect(toolSection).toContainText('与已读绑定一致', { timeout: 15_000 })

  await page.getByRole('link', { name: '运行 Agent', exact: true }).click()
  await expect(page).toHaveURL(new RegExp(`/agents/${agentId}/run$`))

  // 4. Submit real task in browser -> real glm-5.2 queries read-only tools -> calls write tool -> WAITING_APPROVAL!
  await page.getByLabel('任务输入', { exact: true }).fill(
    '请先查询订单 order_1024 的订单信息和支付失败日志，核实 E_PAY_TIMEOUT 证据后调用 payment_issue_ticket_create 为 order_1024 创建支付异常排查工单，最后结合操作手册依据 [S1] 给出最终排查结论和工单编号。',
  )
  await page.getByRole('button', { name: '创建任务 →', exact: true }).click()
  await expect(page).toHaveURL(/\/tasks\/\d+$/)
  const taskId = page.url().split('/').at(-1)!

  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'WAITING_APPROVAL', { timeout: TASK_TIMEOUT_MS })
  await expect(page.getByTestId('approval-card')).toBeVisible()
  await expect(page.getByTestId('approval-arguments')).toContainText('order_1024')
  const approvalId = await page.getByTestId('approval-card').getAttribute('data-approval-id')
  expect(approvalId).toBeTruthy()
  await page.screenshot({ path: info.outputPath('real-01-waiting-approval.png'), fullPage: true })

  // Verify 0 tickets exist BEFORE human approval!
  expect(Number(psqlScalar(`SELECT count(*) FROM demo_support_ticket WHERE task_id = ${taskId}`))).toBe(0)

  // 5. Reload browser page while WAITING_APPROVAL to prove durable state recovery
  await page.reload()
  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'WAITING_APPROVAL')
  await expect(page.getByTestId('approval-card')).toHaveAttribute('data-approval-id', approvalId!)

  // 6. Approve in real browser -> real glm-5.2 resumes, executes write tool, and writes final answer
  await page.getByTestId('approval-comment').fill('真实模型联调人工审核通过，批准为 order_1024 建单')
  await page.getByTestId('approval-approve-btn').click()

  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'COMPLETED', { timeout: TASK_TIMEOUT_MS })
  await expect(page.getByTestId('approval-card')).toHaveCount(0)
  const answerText = (await page.getByTestId('answer').textContent()) || ''
  expect(answerText).toContain('order_1024')
  await page.screenshot({ path: info.outputPath('real-02-completed.png'), fullPage: true })

  // 7. Verify PostgreSQL persisted state: exactly 1 ticket, approved request, ALLOW + REQUIRE_APPROVAL policy checks
  const ticketCount = Number(psqlScalar(`SELECT count(*) FROM demo_support_ticket WHERE task_id = ${taskId}`))
  expect(ticketCount).toBe(1)
  const ticketId = psqlScalar(`SELECT id FROM demo_support_ticket WHERE task_id = ${taskId}`)
  const ticketIdempotencyKey = psqlScalar(`SELECT idempotency_key FROM demo_support_ticket WHERE task_id = ${taskId}`)
  const ticketOrderNo = psqlScalar(`SELECT order_no FROM demo_support_ticket WHERE task_id = ${taskId}`)
  expect(ticketId).toMatch(/^\d+$/)
  expect(ticketIdempotencyKey).toMatch(new RegExp(`^task:${taskId}:step:\\d+$`))
  expect(ticketOrderNo).toBe('order_1024')
  expect(psqlScalar(`SELECT status FROM approval_request WHERE id = ${approvalId}`)).toBe('APPROVED')

  // 8. Verify Trace UI shows Policy Audit + Human Approval tabs cleanly
  await page.getByRole('link', { name: '查看 Trace ↗' }).click()
  await expect(page).toHaveURL(new RegExp(`/tasks/${taskId}/trace$`))
  await page.getByRole('tab', { name: /策略审计/ }).click()
  await expect(page.getByTestId('trace-policy-checks')).toContainText('REQUIRE_APPROVAL')
  await expect(page.getByTestId('trace-policy-checks')).toContainText('ALLOW')
  await page.getByRole('tab', { name: /人工审批/ }).click()
  await expect(page.getByTestId('trace-approvals')).toContainText('已批准')
  await expect(page.getByTestId('trace-approvals')).toContainText('真实模型联调人工审核通过')
  await page.screenshot({ path: info.outputPath('real-03-trace-audit.png'), fullPage: true })

  // 9. Verify Trace + Episode APIs for complete audit record
  const traceResp = await page.request.get(`/api/v1/tasks/${taskId}/trace`, {
    headers: { Authorization: `Bearer ${token}` },
  })
  expect(traceResp.status()).toBe(200)
  const trace = (parseJson(await traceResp.text()) as any).data

  const epResp = await page.request.get(`/api/v1/tasks/${taskId}/episode`, {
    headers: { Authorization: `Bearer ${token}` },
  })
  expect(epResp.status()).toBe(200)
  const episode = (parseJson(await epResp.text()) as any).data
  expect(episode.completeness.status).toBe('COMPLETE')
  expect(episode.completeness.counts.approvals).toBe(1)
  expect(episode.completeness.counts.policyChecks).toBeGreaterThanOrEqual(2)

  await writeFile(info.outputPath('real-hitl-evidence.json'), JSON.stringify({
    providerBoundary: 'REAL external glm-5.2 + REAL DashScope text-embedding-v4 + REAL Qdrant + REAL PG18 + REAL Chromium browser; production classpath only',
    chatModel: CHAT_MODEL,
    kbId,
    documentId,
    agentId,
    taskId,
    approvalId,
    ticketId,
    ticketIdempotencyKey,
    ticketOrderNo,
    ticketCount,
    policyCheckCount: trace.policyChecks.length,
    approvalCount: trace.approvals.length,
    toolCalls: trace.steps.flatMap((s: any) => s.toolCalls).map((t: any) => ({ toolCode: t.toolCode, status: t.status })),
    citations: trace.task.citations,
    episodeCompleteness: episode.completeness,
  }, null, 2))
})
