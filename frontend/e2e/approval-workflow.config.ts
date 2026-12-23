import { defineConfig } from '@playwright/test'

export default defineConfig({
  testDir: '.',
  testMatch: 'approval-workflow.spec.ts',
  fullyParallel: false,
  workers: 1,
  retries: 0,
  timeout: 120_000,
  expect: { timeout: 20_000 },
  outputDir: process.env.V12C_BROWSER_ARTIFACTS || 'test-results/v12c',
  reporter: [['list']],
  use: {
    baseURL: process.env.V12C_FRONTEND_URL || 'http://127.0.0.1:5192',
    browserName: 'chromium',
    channel: process.env.V12C_BROWSER_CHANNEL || (process.platform === 'darwin' ? 'chrome' : undefined),
    headless: true,
    viewport: { width: 1440, height: 1000 },
    screenshot: 'only-on-failure',
    trace: 'retain-on-failure',
  },
})
