import { defineConfig } from '@playwright/test'

export default defineConfig({
  testDir: '.',
  testMatch: 'streaming-workflow.spec.ts',
  fullyParallel: false,
  workers: 1,
  retries: 0,
  timeout: 120_000,
  expect: { timeout: 25_000 },
  outputDir: process.env.V13B_BROWSER_ARTIFACTS || 'test-results/v13b',
  reporter: [['list']],
  use: {
    baseURL: process.env.V13B_FRONTEND_URL || 'http://127.0.0.1:5194',
    browserName: 'chromium',
    channel: process.env.V13B_BROWSER_CHANNEL || (process.platform === 'darwin' ? 'chrome' : undefined),
    headless: true,
    viewport: { width: 1440, height: 1000 },
    screenshot: 'only-on-failure',
    trace: 'retain-on-failure',
  },
})
