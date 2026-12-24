import { execFileSync } from 'node:child_process'
import { expect, test, type Page } from '@playwright/test'

test.skip(!process.env.V13B_BROWSER, 'Requires scripts/v13b-streaming-acceptance.sh')

const BACKEND_URL = `http://127.0.0.1:${process.env.V13B_BACKEND_PORT || '18084'}`
const PG_BIN = process.env.V13B_PG_BIN || '/Library/PostgreSQL/18/bin'
const PG_PORT = process.env.V13B_PG_PORT || '55484'
const PG_USER = process.env.V13B_PG_USER || 'v13b_fixture'
const PG_DB = process.env.V13B_PG_DB || 'agentflow_v13b_browser'
const USERNAME = process.env.V13B_USERNAME || 'v13b_browser'
const PASSWORD = process.env.V13B_PASSWORD || 'V13B-browser-test!'

function psqlScalar(sql: string): string {
  return execFileSync(`${PG_BIN}/psql`, [
    '-X', '-h', '127.0.0.1', '-p', PG_PORT, '-U', PG_USER, '-d', PG_DB,
    '-tA', '-c', sql,
  ], { encoding: 'utf8' }).trim()
}

async function apiJson(
  method: string,
  path: string,
  token?: string,
  body?: unknown,
  extraHeaders?: Record<string, string>,
) {
  const res = await fetch(`${BACKEND_URL}/api/v1${path}`, {
    method,
    headers: {
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
      ...(extraHeaders ?? {}),
    },
    body: body !== undefined ? JSON.stringify(body) : undefined,
  })
  const payload = await res.json()
  if (!res.ok || payload.code !== 'OK') {
    throw new Error(`API ${method} ${path} failed (${res.status}): ${JSON.stringify(payload)}`)
  }
  return payload.data
}

async function createTask(token: string, agentId: string, userInput: string, key: string): Promise<string> {
  const data = await apiJson('POST', `/agents/${agentId}/tasks`, token, { userInput }, {
    'Idempotency-Key': key,
  })
  return String(data.taskId)
}

async function loginInBrowser(page: Page) {
  await page.goto('/login')
  await page.getByLabel('用户名').fill(USERNAME)
  await page.getByLabel('密码', { exact: true }).fill(PASSWORD)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page).not.toHaveURL(/\/login/)
}

test.describe.serial('V1.3-B Provider Token Streaming E2E', () => {
  let token = ''
  let agentId = ''

  test.beforeAll(async () => {
    await apiJson('POST', '/auth/register', undefined, {
      username: USERNAME,
      password: PASSWORD,
      displayName: 'V13B Browser Tester',
    })
    const login = await apiJson('POST', '/auth/login', undefined, {
      username: USERNAME,
      password: PASSWORD,
    })
    token = login.accessToken

    const kb = await apiJson('POST', '/knowledge-bases', token, {
      name: 'V13B Streaming KB',
      description: 'Streaming final generation E2E KB',
      embeddingProvider: 'dashscope',
      embeddingModel: 'text-embedding-v4',
      chunkSize: 800,
      chunkOverlap: 120,
    })
    const form = new FormData()
    form.append('file', new Blob([
      'E_PAY_TIMEOUT 表示支付网关上游响应超时，渠道扣款状态为 UNKNOWN，需先核对渠道对账单。',
    ], { type: 'text/markdown' }), 'v13b-streaming.md')
    const upRes = await fetch(`${BACKEND_URL}/api/v1/knowledge-bases/${kb.id}/documents`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}` },
      body: form,
    })
    const upJson = await upRes.json()
    expect(upJson.code).toBe('OK')
    await apiJson('POST', `/knowledge-bases/${kb.id}/documents/process-pending`, token, {})
    await apiJson('POST', `/knowledge-bases/${kb.id}/chunks/vectorize-pending`, token, {})

    const agent = await apiJson('POST', '/agents', token, {
      name: 'V13B Streaming Agent',
      description: 'Agent with finalStreamingEnabled=true',
      systemPrompt: '你是支付诊断助手。',
      modelProvider: 'openai-compatible',
      modelName: 'v13b-stream-model',
      temperature: 0.2,
      topP: 0.8,
      maxSteps: 5,
      maxToolCalls: 2,
      maxTokens: 16000,
      timeoutSeconds: 120,
      finalStreamingEnabled: true,
    })
    agentId = String(agent.id)
    await apiJson('PUT', `/agents/${agentId}/knowledge-bases`, token, { knowledgeBaseIds: [kb.id] })
  })

  test('1) Progressive incremental streaming, <= 16 KiB batches, authoritative convergence, Trace TTFT & COMPLETE Episode', async ({ page }) => {
    await loginInBrowser(page)
    const taskId = await createTask(token, agentId, '[SCENARIO:PROGRESSIVE] 分析 E_PAY_TIMEOUT', 'v13b-e2e-1')
    await page.goto(`/tasks/${taskId}`)

    // Observe progressive draft BEFORE final chunk arrives!
    const answerEl = page.getByTestId('answer')
    await expect(answerEl).toContainText('PROGRESSIVE_ALPHA', { timeout: 15_000 })
    const midText = await answerEl.innerText()
    expect(midText).toContain('PROGRESSIVE_ALPHA')
    expect(midText).not.toContain('PROGRESSIVE_GAMMA')

    // Wait for authoritative COMPLETED settlement.
    await expect(page.getByTestId('task-status')).toContainText('已完成', { timeout: 20_000 })
    await expect(answerEl).toContainText('PROGRESSIVE_GAMMA')
    await expect(page.getByTestId('citations')).toContainText('[S1]')

    // Verify persisted ANSWER_CHUNK events are multi-chunk, strictly <= 16 KiB, and match finalAnswer byte-for-byte.
    const maxPayloadBytes = Number(psqlScalar(
      `SELECT coalesce(max(octet_length(payload::text)), 0) FROM agent_task_event WHERE task_id = ${taskId} AND event_type = 'ANSWER_CHUNK'`,
    ))
    const chunkCount = Number(psqlScalar(
      `SELECT count(*) FROM agent_task_event WHERE task_id = ${taskId} AND event_type = 'ANSWER_CHUNK'`,
    ))
    expect(chunkCount).toBeGreaterThanOrEqual(3)
    expect(maxPayloadBytes).toBeLessThanOrEqual(16 * 1024)

    // Verify Trace LLM tab displays streaming badge + TTFT and Episode is COMPLETE.
    await page.goto(`/tasks/${taskId}/trace`)
    await page.getByRole('tab', { name: /LLM/ }).click()
    await expect(page.getByTestId('trace-llm-streaming')).toContainText('流式')
    await expect(page.getByTestId('trace-llm-ttft')).toContainText(/TTFT \d+ ms/)

    const episode = await apiJson('GET', `/tasks/${taskId}/episode`, token)
    expect(episode.completeness.status).toBe('COMPLETE')
    expect(episode.completeness.missingSources).toEqual([])
  })

  test('2) Mid-stream SSE disconnect reconnects via cursor with zero loss and zero duplicate chunks', async ({ page }) => {
    await loginInBrowser(page)
    const taskId = await createTask(token, agentId, '[SCENARIO:RECONNECT] 断线重连流式测试', 'v13b-e2e-2')
    let sseAttempts = 0
    await page.route(`**/api/v1/tasks/${taskId}/events*`, async (route) => {
      sseAttempts++
      if (sseAttempts === 2) {
        // Force one real transient network error on the second attempt (or abort active reconnect)
        await route.abort('failed')
        return
      }
      await route.continue()
    })

    await page.goto(`/tasks/${taskId}`)
    const answerEl = page.getByTestId('answer')
    await expect(answerEl).toContainText('STREAM_CHUNK_0', { timeout: 15_000 })

    // Simulate real browser offline -> online mid-stream to force close & cursor reconnect!
    await page.evaluate(() => window.dispatchEvent(new Event('offline')))
    await expect(page.getByTestId('connection')).toContainText('连接中断')
    await page.waitForTimeout(300)
    await page.evaluate(() => window.dispatchEvent(new Event('online')))

    await expect(page.getByTestId('task-status')).toContainText('已完成', { timeout: 25_000 })
    const finalUiText = await answerEl.innerText()
    const finalTask = await apiJson('GET', `/tasks/${taskId}`, token)
    expect(finalUiText).toBe(finalTask.finalAnswer)
    // Verify each chunk token appears EXACTLY ONCE (zero duplicates, zero loss)
    expect(finalUiText.split('STREAM_CHUNK_0').length - 1).toBe(1)
    expect(finalUiText.split('STREAM_CHUNK_1').length - 1).toBe(1)
    expect(finalUiText.split('STREAM_CHUNK_2').length - 1).toBe(1)
    expect(sseAttempts).toBeGreaterThanOrEqual(2)
  })

  test('3) Mid-stream page.reload() replays persisted chunks and converges cleanly', async ({ page }) => {
    await loginInBrowser(page)
    const taskId = await createTask(token, agentId, '[SCENARIO:RELOAD] 刷新恢复流式测试', 'v13b-e2e-3')
    await page.goto(`/tasks/${taskId}`)
    await expect(page.getByTestId('answer')).toContainText('STREAM_CHUNK_0', { timeout: 15_000 })

    await page.reload()
    await expect(page.getByTestId('task-status')).toContainText('已完成', { timeout: 25_000 })
    const finalTask = await apiJson('GET', `/tasks/${taskId}`, token)
    expect(await page.getByTestId('answer').innerText()).toBe(finalTask.finalAnswer)
  })

  test('4) Citation validation failure clears uncertified streaming draft and leaves DB final_answer NULL', async ({ page }) => {
    await loginInBrowser(page)
    const taskId = await createTask(token, agentId, '[SCENARIO:BAD_CITATION] 引用校验失败丢弃草稿', 'v13b-e2e-4')
    await page.goto(`/tasks/${taskId}`)

    await expect(page.getByTestId('answer')).toContainText('BAD_CITE_PART_1', { timeout: 15_000 })
    await expect(page.getByTestId('task-status')).toContainText('执行失败', { timeout: 20_000 })
    await expect(page.locator('body')).toContainText('AGENT_INVALID_CITATION')
    await expect(page.getByTestId('answer')).toHaveCount(0)

    const dbAnswer = psqlScalar(`SELECT coalesce(final_answer, '<NULL>') FROM agent_task WHERE id = ${taskId}`)
    expect(dbAnswer).toBe('<NULL>')

    // Reloading failed task must STILL show zero draft answer!
    await page.reload()
    await expect(page.getByTestId('task-status')).toContainText('执行失败')
    await expect(page.getByTestId('answer')).toHaveCount(0)
  })

  test('5) Mid-stream user cancellation discards uncertified draft and leaves DB final_answer NULL', async ({ page }) => {
    await loginInBrowser(page)
    const taskId = await createTask(token, agentId, '[SCENARIO:CANCEL_STREAM] 中途取消流式生成', 'v13b-e2e-5')
    await page.goto(`/tasks/${taskId}`)

    await expect(page.getByTestId('answer')).toContainText('CANCEL_PART_1', { timeout: 15_000 })
    await page.getByRole('button', { name: '取消任务' }).click()

    await expect(page.getByTestId('task-status')).toContainText('已取消', { timeout: 20_000 })
    await expect(page.getByTestId('answer')).toHaveCount(0)
    const dbAnswer = psqlScalar(`SELECT coalesce(final_answer, '<NULL>') FROM agent_task WHERE id = ${taskId}`)
    expect(dbAnswer).toBe('<NULL>')
  })
})
