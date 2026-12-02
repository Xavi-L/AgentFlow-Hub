import { test, expect, type Page } from '@playwright/test'
import { existsSync } from 'node:fs'
import { rm, writeFile } from 'node:fs/promises'
import path from 'node:path'

/**
 * V1.0-C controlled browser acceptance. The real HTTP/JWT/MCP sync/audit/Agent
 * binding/ToolRuntime/SSE/Trace flow runs against the disposable PostgreSQL 18
 * and loopback demo-mcp-server launched by scripts/v10c-browser-acceptance.sh.
 * Only the LLM and vector boundaries are controlled by V10CMcpBrowserFixture.
 */
test.skip(process.env.V10C_BROWSER !== '1', 'Requires scripts/v10c-browser-acceptance.sh (V10C_BROWSER=1)')

const ADMIN = { username: 'v10c-admin', password: 'V10c-admin-test!' }
const USER = { username: 'v10c-user', password: 'V10c-user-test!' }
const ANSWER = '订单 order_1024 支付超时，已通过 BUILTIN order_query 与外部 MCP payment_channel_status_query（ALIPAY：DEGRADED）核实。[S1]'
const PAYMENT_TOOL = 'mcp__demo_pay__payment_channel_status_query'
const MERCHANT_TOOL = 'mcp__demo_pay__merchant_risk_policy_query'
const PAYMENT_DOCUMENT = '510000000000000021'

let serverId = ''
let agentId = ''
let taskId = ''

function env(name: string): string {
  const value = process.env[name]
  if (!value) throw new Error(`Missing required environment variable ${name}`)
  return value
}

async function login(page: Page, account: { username: string; password: string }): Promise<void> {
  await page.goto('/login')
  await page.getByLabel('用户名').fill(account.username)
  await page.getByLabel('密码', { exact: true }).fill(account.password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page).toHaveURL(/\/tasks$/)
}

async function tokenOf(page: Page): Promise<string> {
  return page.evaluate(() => (JSON.parse(sessionStorage.getItem('agentflow.session.v1') as string) as { token: string }).token)
}

async function logout(page: Page): Promise<void> {
  await page.getByRole('button', { name: '退出登录', exact: true }).click()
  await expect(page).toHaveURL(/\/login$/)
}

async function apiGet(page: Page, endpoint: string, token: string): Promise<{ status: number; text: string }> {
  const response = await page.request.get(`/api/v1${endpoint}`, { headers: { Authorization: `Bearer ${token}` } })
  return { status: response.status(), text: await response.text() }
}

test.afterAll(async () => {
  if (process.env.V10C_BROWSER !== '1') return
  const controlDir = process.env.V10C_CONTROL_DIR
  if (controlDir) {
    try {
      await writeFile(path.join(controlDir, 'release-model'), 'released after browser workflow')
    } catch { /* Best effort: the run is already over. */ }
  }
  const faultUrl = process.env.V10C_MCP_FAULT_URL
  if (faultUrl) {
    try { await fetch(`${faultUrl}/_test/reset`, { method: 'POST' }) } catch { /* Best effort cleanup. */ }
  }
})

test.describe.serial('V1.0-C controlled MCP browser workflow', () => {
  test('C02 non-ADMIN users see the controlled permission boundary', async ({ page }) => {
    await login(page, USER)
    await page.goto('/mcp-servers')
    await expect(page.getByTestId('mcp-admin-only')).toBeVisible()
    await expect(page.getByRole('button', { name: '注册 Server', exact: true })).toHaveCount(0)

    await page.goto('/mcp-servers/510000000000000099')
    await expect(page.getByTestId('mcp-admin-only')).toBeVisible()

    const token = await tokenOf(page)
    const forbidden = await apiGet(page, '/mcp-servers', token)
    expect(forbidden.status).toBe(403)
    expect((JSON.parse(forbidden.text) as { code: string }).code).toBe('AUTH_ACCESS_DENIED')
    await logout(page)
  })

  test('C03 ADMIN registers, keeps secretRef on edit, syncs disabled tools and approves one', async ({ page }, testInfo) => {
    const mcpToken = env('V10C_MCP_TOKEN')
    const mcpUrl = env('V10C_MCP_URL')
    const secretRef = env('V10C_MCP_SECRET_REF')

    await login(page, ADMIN)
    await page.getByRole('link', { name: 'MCP 工具', exact: true }).click()
    await expect(page).toHaveURL(/\/mcp-servers$/)
    const token = await tokenOf(page)

    await page.getByRole('button', { name: '注册 Server', exact: true }).click()
    const dialog = page.getByTestId('register-mcp-server-dialog')
    await expect(dialog).toBeVisible()
    await dialog.getByLabel('serverCode', { exact: true }).fill('demo_pay')
    await dialog.getByLabel('名称', { exact: true }).fill('Demo Payment MCP')
    await dialog.getByLabel('endpointUrl', { exact: true }).fill(mcpUrl)
    await dialog.getByLabel('鉴权方式', { exact: true }).selectOption('BEARER_TOKEN')
    await dialog.getByLabel('密钥引用 (secretRef)', { exact: true }).fill(secretRef)
    await dialog.getByRole('button', { name: '确认注册', exact: true }).click()
    await expect(dialog).toHaveCount(0)

    const row = page.locator('[data-server-code="demo_pay"]')
    await expect(row).toBeVisible()
    serverId = (await row.getAttribute('data-mcp-server-id'))!
    expect(BigInt(serverId) > 0n).toBe(true)

    expect(await page.locator('body').innerText()).not.toContain(mcpToken)
    const listResponse = await apiGet(page, '/mcp-servers', token)
    expect(listResponse.status).toBe(200)
    expect(listResponse.text).not.toContain(mcpToken)

    await row.getByRole('link', { name: '详情 →', exact: true }).click()
    await expect(page).toHaveURL(new RegExp(`/mcp-servers/${serverId}$`))
    const overview = page.getByTestId('mcp-server-overview')
    await expect(overview).toContainText('已配置服务端密钥引用（不回显值）')
    expect(await page.locator('body').innerText()).not.toContain(mcpToken)

    await page.getByRole('button', { name: '编辑配置', exact: true }).click()
    const editForm = page.getByTestId('edit-mcp-server-form')
    await expect(editForm).toBeVisible()
    await expect(editForm.getByLabel('鉴权方式', { exact: true })).toHaveValue('BEARER_TOKEN')
    await expect(editForm.getByLabel('密钥引用 (secretRef)', { exact: true })).toHaveValue('')
    await editForm.getByLabel('名称', { exact: true }).fill('Demo Payment MCP Updated')
    await editForm.getByRole('button', { name: '保存配置', exact: true }).click()
    await expect(editForm).toHaveCount(0)
    await expect(overview).toContainText('Demo Payment MCP Updated')
    await expect(overview).toContainText('已配置服务端密钥引用（不回显值）')

    const detailResponse = await apiGet(page, `/mcp-servers/${serverId}`, token)
    expect(detailResponse.status).toBe(200)
    const detail = (JSON.parse(detailResponse.text) as {
      data: { name: string; hasSecretRef: boolean }
    }).data
    expect(detail.name).toBe('Demo Payment MCP Updated')
    expect(detail.hasSecretRef).toBe(true)
    expect(detailResponse.text).not.toContain(mcpToken)

    await page.getByRole('button', { name: '同步工具', exact: true }).click()
    const report = page.getByTestId('mcp-sync-report')
    await expect(report).toContainText('发现 2 · 新增 2')

    const toolsSection = page.getByTestId('mcp-server-tools')
    const payment = toolsSection.locator(`[data-tool-code="${PAYMENT_TOOL}"]`)
    const merchant = toolsSection.locator(`[data-tool-code="${MERCHANT_TOOL}"]`)
    await expect(payment).toHaveCount(1)
    await expect(merchant).toHaveCount(1)
    await expect(payment.locator('.status')).toHaveText('已禁用')
    await expect(merchant.locator('.status')).toHaveText('已禁用')
    await expect(payment).toContainText('READ_ONLY')
    await expect(merchant).toContainText('READ_ONLY')

    await payment.getByText('查看当前 inputSchema', { exact: true }).click()
    await expect(payment.locator('details pre').first()).toContainText('channelCode')

    await payment.getByTestId('enable-tool-btn').click()
    await expect(payment.locator('.status')).toHaveText('已启用')
    await expect(merchant.locator('.status')).toHaveText('已禁用')

    await page.screenshot({ path: testInfo.outputPath('admin-mcp-detail.png'), fullPage: true })
    await logout(page)
  })

  test('C04/C05 USER binds BUILTIN + MCP tools, runs a task, recovers on refresh and verifies Trace/Episode', async ({ page }, testInfo) => {
    const controlDir = env('V10C_CONTROL_DIR')
    const mcpToken = env('V10C_MCP_TOKEN')
    const mcpUrl = env('V10C_MCP_URL')
    const mcpHost = new URL(mcpUrl).host
    await rm(path.join(controlDir, 'release-model'), { force: true })
    await rm(path.join(controlDir, 'model-waiting'), { force: true })

    await login(page, USER)
    await page.goto('/agents')
    await page.getByLabel('名称', { exact: true }).fill('V10C Hybrid Agent')
    await page.getByLabel('systemPrompt', { exact: true }).fill('Diagnose payment failures using order_query and MCP channel status.')
    await page.getByLabel('modelName', { exact: true }).fill('v10c-controlled-model')
    await page.getByLabel('maxSteps', { exact: true }).fill('6')
    await page.getByLabel('maxToolCalls', { exact: true }).fill('4')
    await page.getByLabel('maxTokens', { exact: true }).fill('24000')
    await page.getByLabel('timeoutSeconds', { exact: true }).fill('180')
    await page.getByRole('button', { name: '创建 Agent →', exact: true }).click()
    await expect(page).toHaveURL(/\/agents\/\d+$/)
    agentId = page.url().split('/').at(-1)!

    const knowledge = page.getByTestId('knowledge-bindings')
    const kbCheckbox = knowledge.getByRole('checkbox', { name: 'Payment MCP knowledge', exact: true })
    await expect(kbCheckbox).toBeVisible()
    await kbCheckbox.check()
    await knowledge.getByRole('button', { name: '保存知识库绑定', exact: true }).click()
    await expect(knowledge).toContainText('保存知识库绑定已确认')

    const tools = page.getByTestId('tool-bindings')
    await expect(tools.getByRole('checkbox', { name: 'order_query', exact: true })).toBeVisible()
    await expect(tools.locator('label.binding-option', { hasText: 'order_query' })).toContainText('BUILTIN')
    await expect(tools.locator('label.binding-option', { hasText: 'payment_log_query' })).toContainText('BUILTIN')
    const mcpLabel = tools.locator('label.binding-option', { hasText: PAYMENT_TOOL })
    await expect(mcpLabel).toContainText('MCP · demo_pay')
    await expect(mcpLabel).toContainText('READ_ONLY')
    await expect(tools.getByRole('checkbox', { name: MERCHANT_TOOL, exact: true })).toHaveCount(0)
    await expect(tools.getByRole('checkbox', { name: 'report_generate', exact: true })).toHaveCount(0)

    await tools.getByRole('checkbox', { name: 'order_query', exact: true }).check()
    await tools.getByRole('checkbox', { name: PAYMENT_TOOL, exact: true }).check()
    await tools.getByRole('button', { name: '保存工具绑定', exact: true }).click()
    await expect(tools).toContainText('保存工具绑定已确认')

    await page.reload()
    const reloadedTools = page.getByTestId('tool-bindings')
    await expect(reloadedTools.getByRole('checkbox', { name: 'order_query', exact: true })).toBeChecked()
    await expect(reloadedTools.getByRole('checkbox', { name: PAYMENT_TOOL, exact: true })).toBeChecked()
    await page.screenshot({ path: testInfo.outputPath('user-agent-hybrid-bindings.png'), fullPage: true })

    await page.getByRole('link', { name: /运行 Agent/ }).click()
    await expect(page).toHaveURL(new RegExp(`/agents/${agentId}/run$`))
    await expect(page.getByLabel('Agent', { exact: true })).toHaveValue(agentId)
    await page.getByLabel('任务输入', { exact: true }).fill('Investigate order_1024 payment timeout and check ALIPAY channel status.')
    await page.getByRole('button', { name: '创建任务 →', exact: true }).click()
    await expect(page).toHaveURL(/\/tasks\/\d+$/)
    taskId = page.url().split('/').at(-1)!

    await expect.poll(() => existsSync(path.join(controlDir, 'model-waiting')), { timeout: 60_000 }).toBe(true)

    const timeline = page.getByTestId('timeline')
    await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'RUNNING')
    await expect(page.getByTestId('connection')).toHaveText('已连接')
    await expect(timeline).toContainText('order_query')
    await expect(timeline).toContainText(PAYMENT_TOOL)
    await expect(timeline.getByTestId('timeline-tool-badge').filter({ hasText: 'BUILTIN' }).first()).toBeVisible()
    await expect(timeline.getByTestId('timeline-tool-badge').filter({ hasText: 'MCP · demo_pay' }).first()).toBeVisible()
    // The model gate sits at the third DECISION, right before FINISH is returned, so the
    // task has not entered FINAL_GENERATION yet and '开始生成答案' is not persisted.
    // Both tool runs (order_query and the MCP payment tool) have already finished when the
    // gate is hit, so waiting for their TOOL_FINISHED events makes the event prefix stable
    // across a live refresh.
    await expect(timeline.locator('li', { hasText: 'order_query' }).filter({ hasText: '工具执行结束' })).toHaveCount(1)
    await expect(timeline.locator('li', { hasText: PAYMENT_TOOL }).filter({ hasText: '工具执行结束' })).toHaveCount(1)
    const sequences = await timeline.locator('[data-sequence]').evaluateAll(nodes => nodes.map(node => node.getAttribute('data-sequence')))

    await page.reload()
    await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'RUNNING')
    await expect(page.getByTestId('connection')).toHaveText('已连接')
    const refreshedTimeline = page.getByTestId('timeline')
    await expect(refreshedTimeline.locator('[data-sequence]')).toHaveCount(sequences.length)
    expect(await refreshedTimeline.locator('[data-sequence]').evaluateAll(nodes => nodes.map(node => node.getAttribute('data-sequence'))))
      .toEqual(sequences)

    await writeFile(path.join(controlDir, 'release-model'), 'release controlled provider after live refresh')
    await expect(page.getByTestId('task-status')).toHaveAttribute('data-status', 'COMPLETED', { timeout: 60_000 })
    await expect(page.getByTestId('answer')).toHaveText(ANSWER)
    await expect(page.getByTestId('citations')).toContainText(PAYMENT_DOCUMENT)
    await page.screenshot({ path: testInfo.outputPath('task-completed-runtime.png'), fullPage: true })

    await page.getByRole('link', { name: '查看 Trace ↗', exact: true }).click()
    await expect(page).toHaveURL(new RegExp(`/tasks/${taskId}/trace$`))

    const snapshotTools = page.getByTestId('trace-snapshot-tools')
    await expect(snapshotTools).toContainText('order_query')
    await expect(snapshotTools).toContainText('BUILTIN')
    await expect(snapshotTools).toContainText(PAYMENT_TOOL)
    await expect(snapshotTools).toContainText('MCP · demo_pay')

    await page.getByRole('tab', { name: /工具 \(2\)/ }).click()
    const toolCalls = page.getByTestId('trace-tool-calls')
    await expect(toolCalls.locator('article')).toHaveCount(2)
    const badges = toolCalls.getByTestId('trace-tool-badge')
    await expect(badges).toHaveCount(2)
    await expect(badges.filter({ hasText: 'BUILTIN' })).toHaveCount(1)
    await expect(badges.filter({ hasText: 'MCP · demo_pay' })).toHaveCount(1)

    await page.getByRole('tab', { name: /^事件/ }).click()
    await expect(page.getByTestId('timeline')).toContainText('MCP · demo_pay')
    await page.screenshot({ path: testInfo.outputPath('task-hybrid-trace.png'), fullPage: true })

    const tracePageText = await page.locator('body').innerText()
    for (const secret of [mcpToken, mcpUrl, mcpHost]) expect(tracePageText).not.toContain(secret)

    const token = await tokenOf(page)
    const taskResponse = await apiGet(page, `/tasks/${taskId}`, token)
    const traceResponse = await apiGet(page, `/tasks/${taskId}/trace`, token)
    const episodeResponse = await apiGet(page, `/tasks/${taskId}/episode`, token)
    for (const response of [taskResponse, traceResponse, episodeResponse]) {
      expect(response.status).toBe(200)
      for (const secret of [mcpToken, mcpUrl, mcpHost]) expect(response.text).not.toContain(secret)
    }
    expect((JSON.parse(episodeResponse.text) as { data: { completeness: { status: string } } }).data.completeness.status)
      .toBe('COMPLETE')
    await logout(page)
  })

  test('C06 schema drift degrades the tool, accept-drift keeps it disabled, then re-enable and server circuit break', async ({ page }, testInfo) => {
    const faultUrl = env('V10C_MCP_FAULT_URL')
    const controlDir = env('V10C_CONTROL_DIR')

    await login(page, ADMIN)
    await page.goto(`/mcp-servers/${serverId}`)
    await expect(page.getByTestId('mcp-server-overview')).toBeVisible()

    const injected = await page.request.post(`${faultUrl}/_test/faults`, { data: { schemaDrift: true } })
    expect(injected.status()).toBe(200)

    await page.getByRole('button', { name: '同步工具', exact: true }).click()
    const report = page.getByTestId('mcp-sync-report')
    await expect(report).toContainText('漂移 1')

    const card = page.getByTestId('mcp-server-tools').locator(`[data-tool-code="${PAYMENT_TOOL}"]`)
    await expect(card.locator('.status')).toHaveText('已禁用')
    await expect(card.getByTestId('tool-drift-badge')).toHaveText('Schema 已漂移')
    await expect(card.getByTestId('enable-tool-btn')).toBeDisabled()
    const accept = card.getByTestId('accept-drift-btn')
    await expect(accept).toHaveText('采纳漂移')

    await accept.click()
    await expect(card.getByTestId('tool-drift-badge')).toHaveCount(0)
    await expect(card.locator('.status')).toHaveText('已禁用')
    await expect(card.getByTestId('enable-tool-btn')).toBeEnabled()

    await card.getByTestId('enable-tool-btn').click()
    await expect(card.locator('.status')).toHaveText('已启用')

    const reset = await page.request.post(`${faultUrl}/_test/reset`)
    expect(reset.status()).toBe(200)

    const overview = page.getByTestId('mcp-server-overview')
    const merchantCard = page.getByTestId('mcp-server-tools').locator(`[data-tool-code="${MERCHANT_TOOL}"]`)
    await page.getByRole('button', { name: '禁用 Server', exact: true }).click()
    await expect(overview.locator('.status')).toHaveAttribute('data-status', 'DISABLED')
    await expect(merchantCard.locator('.status')).toHaveText('已禁用')
    await expect(merchantCard.getByTestId('enable-tool-btn')).toBeDisabled()
    await expect(merchantCard).toContainText('Server 已禁用')

    await card.getByTestId('disable-tool-btn').click()
    await expect(card.locator('.status')).toHaveText('已禁用')
    await expect(card.getByTestId('enable-tool-btn')).toBeDisabled()
    await expect(card).toContainText('Server 已禁用')

    await page.getByRole('button', { name: '启用 Server', exact: true }).click()
    await expect(overview.locator('.status')).toHaveAttribute('data-status', 'ACTIVE')
    await expect(card.getByTestId('enable-tool-btn')).toBeEnabled()

    await page.screenshot({ path: testInfo.outputPath('admin-mcp-drift-resolved.png'), fullPage: true })

    const evidence = {
      schemaVersion: 'v10c-browser-evidence-v1',
      caseIds: ['C02', 'C03', 'C04', 'C05', 'C06'],
      serverId,
      serverCode: 'demo_pay',
      agentId,
      taskId,
      expectedAnswer: ANSWER,
      hybridTools: ['order_query', PAYMENT_TOOL],
      mcpToolCreatedDisabled: true,
      secretRefPreservedOnEdit: true,
      driftDegradedThenAccepted: true,
      episodeCompleteness: 'COMPLETE',
      tokenOrEndpointUrlLeaked: false,
      boundary: 'Controlled browser E2E: real disposable PostgreSQL 18, real loopback demo-mcp-server with fault controls, production HTTP/JWT/MCP sync/audit/Agent binding/ToolRuntime/SSE/Trace; controlled LLM and vector edges.',
      secrets: 'redacted',
    }
    await writeFile(path.join(controlDir, 'v10c-browser-evidence.json'), JSON.stringify(evidence, null, 2) + '\n')
  })
})
