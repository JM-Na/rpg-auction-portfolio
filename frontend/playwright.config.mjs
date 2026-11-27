import { defineConfig } from '@playwright/test';

const baseURL = 'http://127.0.0.1:4177';

export default defineConfig({
  testDir: './test/ui',
  reporter: [['list'], ['./test/ui-failure-reporter.mjs']],
  use: { baseURL, browserName: 'chromium', screenshot: process.env.CI ? 'off' : 'only-on-failure' },
  webServer: {
    command: 'npm run dev -- --port 4177',
    url: baseURL,
  },
});
