import { defineConfig } from '@playwright/test'
import { resolveBrowserPort } from './browser-test-config'

const browserPort = resolveBrowserPort()

/**
 * 各 Playwright project 使用独立的匹配规则与报告配置，共用预构建的静态 harness。
 */
export default defineConfig({
  testDir: './browser-tests',
  outputDir: '../reports/browser',
  use: {
    baseURL: `http://127.0.0.1:${browserPort}`,
    browserName: 'chromium',
    headless: true,
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
  },
  webServer: {
    command: 'npm run preview:browser',
    url: `http://127.0.0.1:${browserPort}/browser-tests/workspace-thread-harness.html`,
    reuseExistingServer: false,
    timeout: 30000,
  },
  projects: [
    {
      name: 'layout',
      testMatch: '**/*.pw.ts',
      testIgnore: [
        '**/environment-install.pw.ts',
        '**/tool-card.pw.ts',
        '**/plugin-*.pw.ts',
        '**/mutation-review.pw.ts',
        '**/account-settings.pw.ts',
        '**/workspace-thread.pw.ts',
      ],
      grepInvert: /@workspace-pane/,
      outputDir: '../reports/layout',
      use: {
        screenshot: 'only-on-failure',
      },
    },
    {
      name: 'pane',
      testMatch: ['**/workspace-thread.pw.ts', '**/ide-pane.pw.ts'],
      // The IDE membership test drives the actual workspace route; other IDE tests cover layout.
      grep: /workspace-thread\.pw\.ts|@workspace-pane/,
      outputDir: '../reports/pane',
      timeout: 60000,
      use: {
        screenshot: 'only-on-failure',
      },
    },
    {
      name: 'install',
      testMatch: '**/environment-install.pw.ts',
      outputDir: '../reports/install-browser',
      use: {
        permissions: ['clipboard-read', 'clipboard-write'],
        screenshot: 'only-on-failure',
      },
    },
    {
      name: 'plugin',
      testMatch: ['**/plugin-connect.pw.ts', '**/plugin-workflow-config.pw.ts'],
      outputDir: '../reports/browser/plugins',
      use: {
        screenshot: 'on',
      },
    },
    {
      name: 'composer-editor',
      testMatch: '**/composer-editor-editing.browser.ts',
      outputDir: '../reports/composer-editor',
      use: {
        screenshot: 'only-on-failure',
      },
    },
    {
      name: 'compaction',
      testMatch: ['**/compaction-card.browser.ts', '**/compaction-lifecycle.browser.ts'],
      outputDir: '../reports/compaction',
      use: {
        screenshot: 'only-on-failure',
      },
    },
    {
      name: 'subagent-tree',
      testMatch: '**/subagent-tree.browser.ts',
      outputDir: '../reports/subagent-tree',
      use: {
        screenshot: 'only-on-failure',
      },
    },
    {
      name: 'mutation-review',
      testMatch: '**/mutation-review.pw.ts',
      outputDir: '../reports/mutation-review',
      use: {
        screenshot: 'only-on-failure',
      },
    },
    {
      name: 'account-settings',
      testMatch: '**/account-settings.pw.ts',
      outputDir: '../reports/browser/account-settings',
      use: { screenshot: 'on' },
    },
    {
      name: 'tool-card',
      testMatch: '**/tool-card.pw.ts',
      outputDir: '../reports/tool-card',
      timeout: 120000,
      use: {
        screenshot: 'only-on-failure',
      },
    },
  ],
})
