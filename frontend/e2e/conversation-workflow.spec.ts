import fs from 'node:fs'
import path from 'node:path'
import { expect, test } from '@playwright/test'

const AGENT_ID = '520000000000000030'
const CONTROL_DIR = process.env.V11B_CONTROL_DIR || ''

test.describe('V1.1-B multi-turn conversation clarification workflow', () => {
  test.skip(process.env.V11B_BROWSER !== '1', 'Run through scripts/v11b-browser-acceptance.sh')

  test('completes two-turn clarification -> order_1024 -> tool call -> refresh recovery -> Trace -> archive guard', async ({ page }) => {
    const pageErrors: string[] = []
    page.on('pageerror', (err) => pageErrors.push(err.message))

    // Login
    await page.goto('/login')
    await page.getByLabel('用户名').fill('v11b-user')
    await page.getByLabel('密码').fill('V11b-user-test!')
    await page.getByRole('button', { name: '登录' }).click()
    await page.waitForURL('**/tasks')

    // Open Agent run page and create a new conversation
    await page.goto(`/agents/${AGENT_ID}/run`)
    await expect(page.getByTestId('conversation-sidebar')).toBeVisible()
    await page.getByTestId('new-conversation-btn').click()
    await page.waitForURL(/conversationId=[1-9][0-9]*/)
    const conversationUrl = new URL(page.url())
    const conversationId = conversationUrl.searchParams.get('conversationId')!
    expect(conversationId).toMatch(/^[1-9][0-9]*$/)
    await expect(page.getByTestId('conversation-workspace')).toBeVisible()

    // Turn 1: ask without order number -> Agent clarifies
    await page.getByTestId('conversation-input').fill('帮我分析支付失败原因')
    await page.getByTestId('conversation-submit-btn').click()

    const turn1 = page.locator('[data-testid="conversation-turn"][data-turn-index="1"]')
    await expect(turn1).toBeVisible()
    await expect(turn1.getByTestId('turn-status')).toHaveText('已完成')
    await expect(turn1.getByTestId('turn-answer')).toContainText('缺少订单号')
    await expect(page.getByTestId('conversation-title')).toHaveText('帮我分析支付失败原因')

    // Turn 2: supply order_1024 -> verify active-turn busy lock before releasing fixture gate
    await page.getByTestId('conversation-input').fill('order_1024')
    await page.getByTestId('conversation-submit-btn').click()

    const turn2 = page.locator('[data-testid="conversation-turn"][data-turn-index="2"]')
    await expect(turn2).toBeVisible()

    // Wait for backend fixture gate file so Turn 2 is actively RUNNING
    const waitingFile = path.join(CONTROL_DIR, 'turn2-waiting')
    await expect.poll(() => fs.existsSync(waitingFile), { timeout: 20_000 }).toBe(true)
    await expect(page.getByTestId('conversation-busy-notice')).toBeVisible()
    await expect(page.getByTestId('conversation-input')).toBeDisabled()
    await expect(page.getByTestId('conversation-submit-btn')).toBeDisabled()

    // Release Turn 2 -> executes order_query and settles via SSE
    fs.writeFileSync(path.join(CONTROL_DIR, 'release-turn2'), 'go')
    await expect(turn2.getByTestId('turn-status')).toHaveText('已完成')
    await expect(turn2.getByTestId('turn-answer')).toContainText('order_1024')
    await expect(turn2.getByTestId('turn-answer')).toContainText('[S1]')
    await expect(turn2.getByTestId('turn-citations')).toContainText('[S1]')
    await expect(page.getByTestId('conversation-input')).toBeEnabled()

    // Browser refresh recovery: reload and verify both turns remain intact
    await page.reload()
    await expect(page).toHaveURL(new RegExp(`conversationId=${conversationId}`))
    await expect(page.getByTestId('conversation-title')).toHaveText('帮我分析支付失败原因')
    await expect(page.locator('[data-testid="conversation-turn"]')).toHaveCount(2)
    await expect(turn1.getByTestId('turn-user-input')).toHaveText('帮我分析支付失败原因')
    await expect(turn1.getByTestId('turn-answer')).toContainText('缺少订单号')
    await expect(turn2.getByTestId('turn-user-input')).toHaveText('order_1024')
    await expect(turn2.getByTestId('turn-answer')).toContainText('order_1024')

    // Inspect Turn 2 Trace: decisionProtocolMode + conversationId/turnIndex/history + order_query tool call
    await turn2.getByTestId('turn-trace-link').click()
    await page.waitForURL(/\/tasks\/[1-9][0-9]*\/trace$/)
    await expect(page.getByTestId('trace-decision-protocol')).toContainText('STRICT_JSON')
    await expect(page.getByTestId('trace-conversation-summary')).toContainText(`#${conversationId}`)
    await expect(page.getByTestId('trace-conversation-summary')).toContainText('第 2 轮')
    await expect(page.getByTestId('trace-conversation-summary')).toContainText('冻结历史 1 轮')
    await page.getByRole('tab', { name: /工具 \(1\)/ }).click()
    await expect(page.getByTestId('trace-tool-calls')).toContainText('order_query')
    await expect(page.getByTestId('trace-tool-badge')).toHaveText('BUILTIN')

    // Return to conversation via Task page back-link & verify archive disables composer
    await page.getByRole('link', { name: '← 返回任务' }).click()
    await page.waitForURL(/\/tasks\/[1-9][0-9]*$/)
    await expect(page.getByTestId('task-conversation-link')).toContainText('第 2 轮')
    await page.getByTestId('task-conversation-link').click()
    await page.waitForURL(new RegExp(`conversationId=${conversationId}`))

    await page.getByTestId('conversation-archive-btn').click()
    await expect(page.getByTestId('conversation-archived-notice')).toBeVisible()
    await expect(page.getByTestId('conversation-input')).toBeDisabled()
    await expect(page.getByTestId('conversation-submit-btn')).toBeDisabled()

    expect(pageErrors).toEqual([])
  })
})
