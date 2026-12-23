import { defineConfig } from '@playwright/test'

const seconds = Number(process.env.V47_TASK_TIMEOUT_SECONDS || 300)
export default defineConfig({
  testDir: '.',
  testMatch: 'v12c-real-approval.spec.ts',
  fullyParallel: false,
  workers: 1,
  retries: 0,
  repeatEach: 1,
  timeout: (seconds + 240) * 1000,
  globalTimeout: (seconds + 300) * 1000,
  expect: { timeout: 25_000 },
  outputDir: process.env.V12C_REAL_BROWSER_ARTIFACTS || 'test-results/v12c-real',
  reporter: [['list']],
  use: {
    baseURL: process.env.V12C_REAL_FRONTEND_URL || 'http://127.0.0.1:5193',
    browserName: 'chromium',
    channel: process.env.V12C_BROWSER_CHANNEL || (process.platform === 'darwin' ? 'chrome' : undefined),
    headless: true,
    viewport: { width: 1440, height: 1000 },
    actionTimeout: 20_000,
    navigationTimeout: 30_000,
    // Login/password/JWT must never enter a Playwright trace, HAR or video bundle.
    trace: 'off',
    video: 'off',
    screenshot: 'off',
  },
})
