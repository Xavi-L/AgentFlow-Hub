import { test, expect, type Page } from '@playwright/test'
import { execFileSync } from 'node:child_process'
import { writeFile } from 'node:fs/promises'
import { parseJson } from '../src/lib/sequence'

test.skip(!process.env.V12C_BROWSER, 'Requires scripts/v12c-browser-acceptance.sh')

const PG_BIN = process.env.V12C_PG_BIN!
const PG_PORT = process.env.V12C_PG_PORT!
const PG_USER = process.env.V12C_PG_USER || 'v12c_fixture'
const PG_DB = process.env.V12C_PG_DB || 'agentflow_v12c_browser'
const RESTART_SCRIPT = process.env.V12C_RESTART_SCRIPT!
const USERNAME = process.env.V12C_USERNAME || 'v12c_browser'
const PASSWORD = process.env.V12C_PASSWORD || 'V12C-browser-test!'
const AGENT_ID = process.env.V12C_AGENT_ID!

function psqlScalar(sql: string): string {
  return execFileSync(`${PG_BIN}/psql`, [
    '-h', '127.0.0.1', '-p', PG_PORT, '-U', PG_USER, '-d', PG_DB, '-v', 'ON_ERROR_STOP=1', '-tAc', sql,
  ], { encoding: 'utf8' }).trim()
}

async function login(page: Page, target = '/tasks'): Promise<string> {
  await page.goto(target)
  await expect(page).toHaveURL(/\/login/)
  await page.getByLabel('用户名').fill(USERNAME)
  await page.getByLabel('密码', { exact: true }).fill(PASSWORD)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page).toHaveURL(url => url.pathname === target)
  return page.evaluate(() => JSON.parse(sessionStorage.getItem('agentflow.session.v1')!).token as string)
}

async function submitTaskInUi(page: Page, userInput: string): Promise<string> {
  await page.goto(`/agents/${AGENT_ID}/run`)
  await expect(page.getByLabel('Agent', { exact: true })).toHaveValue(AGENT_ID)
  await page.getByLabel('任务输入', { exact: true }).fill(userInput)
  await page.getByRole('button', { name: '创建任务 →', exact: true }).click()
  await expect(page).toHaveURL(/\/tasks\/\d+$/)
  return page.url().split('/').at(-1)!
}

test('1. Agent badges, SSE approval card, page reload recovery, /approvals list, approve -> 1 ticket & Trace audit', async ({ page }, info) => {
  const token = await login(page, `/agents/${AGENT_ID}`)

  // Verify explicit read-only vs requires-confirmation write tool badges on Agent config page
  const toolSection = page.getByTestId('tool-bindings')
  await expect(toolSection.getByRole('checkbox', { name: 'order_query', exact: true })).toBeVisible()
  await expect(toolSection.getByRole('checkbox', { name: 'payment_issue_ticket_create', exact: true })).toBeVisible()
  const writeOption = toolSection.locator('label.binding-option', { hasText: 'payment_issue_ticket_create' })
  await expect(writeOption.getByTestId('tool-side-effect-badge')).toHaveText('需人工确认（写操作）')
  const readOption = toolSection.locator('label.binding-option', { hasText: 'order_query' })
  await expect(readOption.getByTestId('tool-side-effect-badge')).toHaveText('只读')

  // Submit task -> live SSE delivers APPROVAL_REQUIRED -> WAITING_APPROVAL card appears
  const taskId = await submitTaskInUi(page, '排查 order_1024 支付失败原因并创建工单')
  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'WAITING_APPROVAL')
  await expect(page.getByTestId('approval-card')).toBeVisible()
  await expect(page.getByTestId('approval-tool-name')).toContainText('Payment Issue Ticket Create')
  await expect(page.getByTestId('approval-arguments')).toContainText('order_1024')
  await expect(page.getByTestId('approval-countdown')).toContainText(':')
  await expect(page.getByTestId('nav-approvals-badge')).toHaveText('1')
  await page.screenshot({ path: info.outputPath('01-waiting-approval.png'), fullPage: true })

  const approvalId = await page.getByTestId('approval-card').getAttribute('data-approval-id')
  expect(approvalId).toBeTruthy()

  // Browser page reload must cleanly reconstruct the ApprovalCard from durable GET /trace
  await page.reload()
  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'WAITING_APPROVAL')
  await expect(page.getByTestId('approval-card')).toHaveAttribute('data-approval-id', approvalId!)
  await expect(page.getByTestId('approval-arguments')).toContainText('order_1024')

  // Verify /approvals page shows the pending item and links back to /tasks/:taskId
  await page.getByTestId('nav-approvals').click()
  await expect(page).toHaveURL(/\/approvals$/)
  const row = page.locator(`[data-testid="approval-row"][data-approval-id="${approvalId}"]`)
  await expect(row).toBeVisible()
  await page.screenshot({ path: info.outputPath('02-approvals-list.png'), fullPage: true })
  await row.getByTestId('approval-task-link').click()
  await expect(page).toHaveURL(new RegExp(`/tasks/${taskId}$`))
  await expect(page.getByTestId('approval-card')).toBeVisible()

  // Approve with comment -> SSE continues seamlessly to COMPLETED
  await page.getByTestId('approval-comment').fill('核实超时证据，同意建单')
  await page.getByTestId('approval-approve-btn').click()
  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'COMPLETED')
  await expect(page.getByTestId('approval-card')).toHaveCount(0)
  await expect(page.getByTestId('answer')).toContainText('order_1024')
  await expect(page.getByTestId('nav-approvals-badge')).toHaveCount(0)

  // Verify exactly 1 demo_support_ticket persisted
  expect(Number(psqlScalar(`SELECT count(*) FROM demo_support_ticket WHERE task_id = ${taskId}`))).toBe(1)

  // Open Trace page and verify Policy Audit + Human Approval tabs
  await page.getByRole('link', { name: '查看 Trace ↗' }).click()
  await expect(page).toHaveURL(new RegExp(`/tasks/${taskId}/trace$`))
  await expect(page.getByTestId('trace-governance-counts')).toHaveText('2 / 1')

  await page.getByRole('tab', { name: /策略审计/ }).click()
  await expect(page.getByTestId('trace-policy-checks')).toContainText('order_query')
  await expect(page.getByTestId('trace-policy-checks')).toContainText('ALLOW')
  await expect(page.getByTestId('trace-policy-checks')).toContainText('payment_issue_ticket_create')
  await expect(page.getByTestId('trace-policy-checks')).toContainText('REQUIRE_APPROVAL')

  await page.getByRole('tab', { name: /人工审批/ }).click()
  await expect(page.getByTestId('trace-approvals')).toContainText('payment_issue_ticket_create')
  await expect(page.getByTestId('trace-approvals')).toContainText('已批准')
  await expect(page.getByTestId('trace-approvals')).toContainText('核实超时证据，同意建单')
  await page.screenshot({ path: info.outputPath('03-trace-policy-approval.png'), fullPage: true })

  // Verify Episode completeness via authenticated public API
  const epResp = await page.request.get(`/api/v1/tasks/${taskId}/episode`, {
    headers: { Authorization: `Bearer ${token}` },
  })
  expect(epResp.status()).toBe(200)
  const ep = (parseJson(await epResp.text()) as any).data
  expect(ep.completeness.status).toBe('COMPLETE')
  expect(ep.completeness.counts.approvals).toBe(1)
  expect(ep.completeness.counts.policyChecks).toBe(2)

  await writeFile(info.outputPath('scenario1-approve-evidence.json'), JSON.stringify({
    taskId, approvalId, tickets: 1, episodeStatus: ep.completeness.status,
  }, null, 2))
})

test('2. Reject approval + stubborn model retry converges to COMPLETED with 0 tickets', async ({ page }) => {
  await login(page, '/tasks')
  const taskId = await submitTaskInUi(page, '[DIRECT_TICKET] [STUBBORN_RETRY] 申请创建工单')
  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'WAITING_APPROVAL')
  await expect(page.getByTestId('approval-card')).toBeVisible()

  await page.getByTestId('approval-comment').fill('暂不需要创建工单')
  await page.getByTestId('approval-reject-btn').click()

  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'COMPLETED')
  await expect(page.getByTestId('answer')).toContainText('未创建支付异常工单')
  expect(Number(psqlScalar(`SELECT count(*) FROM demo_support_ticket WHERE task_id = ${taskId}`))).toBe(0)
  expect(Number(psqlScalar(`SELECT count(*) FROM approval_request WHERE task_id = ${taskId}`))).toBe(1)

  await page.getByRole('link', { name: '查看 Trace ↗' }).click()
  await page.getByRole('tab', { name: /人工审批/ }).click()
  await expect(page.getByTestId('trace-approvals')).toContainText('已拒绝')
  await expect(page.getByTestId('trace-approvals')).toContainText('暂不需要创建工单')
})

test('3. Cancel task while WAITING_APPROVAL transitions cleanly to CANCELLED with 0 tickets', async ({ page }) => {
  await login(page, '/tasks')
  const taskId = await submitTaskInUi(page, '[DIRECT_TICKET] cancel during approval')
  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'WAITING_APPROVAL')
  await expect(page.getByTestId('approval-card')).toBeVisible()

  await page.getByRole('button', { name: '取消任务', exact: true }).click()
  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'CANCELLED')
  await expect(page.getByTestId('approval-card')).toHaveCount(0)

  expect(psqlScalar(`SELECT status FROM approval_request WHERE task_id = ${taskId}`)).toBe('CANCELLED')
  expect(Number(psqlScalar(`SELECT count(*) FROM demo_support_ticket WHERE task_id = ${taskId}`))).toBe(0)
})

test('4. Expire pending approval updates live browser page to TIMED_OUT / APPROVAL_EXPIRED', async ({ page }) => {
  await login(page, '/tasks')
  const taskId = await submitTaskInUi(page, '[DIRECT_TICKET] expire during approval')
  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'WAITING_APPROVAL')
  await expect(page.getByTestId('approval-card')).toBeVisible()

  // Backdate created_at & expires_at (preserving ck_approval_request_times: expires_at > created_at)
  psqlScalar(`UPDATE approval_request SET created_at = NOW() - INTERVAL '10 seconds', updated_at = NOW() - INTERVAL '10 seconds', expires_at = NOW() - INTERVAL '2 seconds' WHERE task_id = ${taskId}`)

  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'TIMED_OUT')
  await expect(page.getByTestId('approval-card')).toHaveCount(0)
  await expect(page.locator('main')).toContainText('APPROVAL_EXPIRED')
  expect(psqlScalar(`SELECT status FROM approval_request WHERE task_id = ${taskId}`)).toBe('EXPIRED')
  expect(Number(psqlScalar(`SELECT count(*) FROM demo_support_ticket WHERE task_id = ${taskId}`))).toBe(0)
})

test('5. Backend JVM kill -9 + CONTROLLED_SINGLE_HOST restart preserves WAITING_APPROVAL in browser and approves cleanly', async ({ page }, info) => {
  await login(page, '/tasks')
  const taskId = await submitTaskInUi(page, '[DIRECT_TICKET] survive jvm kill and restart')
  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'WAITING_APPROVAL')
  await expect(page.getByTestId('approval-card')).toBeVisible()
  const approvalId = await page.getByTestId('approval-card').getAttribute('data-approval-id')
  expect(approvalId).toBeTruthy()

  // Trigger real SIGKILL + restart of backend JVM with CONTROLLED_SINGLE_HOST recovery
  execFileSync('bash', [RESTART_SCRIPT], { stdio: 'inherit' })

  // Reload browser against JVM #2 -> WAITING_APPROVAL & exact approval card must survive untouched
  await page.reload()
  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'WAITING_APPROVAL')
  await expect(page.getByTestId('approval-card')).toHaveAttribute('data-approval-id', approvalId!)

  await page.getByTestId('approval-comment').fill('重启后人工批准执行')
  await page.getByTestId('approval-approve-btn').click()

  await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'COMPLETED')
  await expect(page.getByTestId('answer')).toContainText('order_1024')
  expect(Number(psqlScalar(`SELECT count(*) FROM demo_support_ticket WHERE task_id = ${taskId}`))).toBe(1)
  await page.screenshot({ path: info.outputPath('05-after-jvm-restart-approved.png'), fullPage: true })
})
