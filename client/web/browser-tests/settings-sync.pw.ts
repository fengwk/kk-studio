import type { Locator } from '@playwright/test'
import { test, expect } from './fixture'

const HARNESS = '/browser-tests/settings-sync-harness.html'

test('sync tab exposes only the import and export actions', async ({ page }) => {
  await page.goto(HARNESS)
  await expect(page.getByRole('button', { name: '导入' })).toBeVisible()
  const exportButton = page.getByRole('button', { name: '导出' })
  await expect(exportButton).toBeEnabled()
  await expect(page.getByRole('button', { name: '保存' })).toHaveCount(0)
})

test('sync inventory error and its retry action fit together at 360px', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 })
  await page.goto(`${HARNESS}?failInventory`)
  const alert = page.getByRole('alert').filter({ hasText: '配置加载失败。' })
  const retry = alert.getByRole('button', { name: '重试' })
  await expect(alert).toBeInViewport({ ratio: 1 })
  await expect(retry).toBeInViewport({ ratio: 1 })
  await retry.click()
  await expect(alert).toHaveCount(0)
  await expect(page.getByRole('button', { name: '导出' })).toBeEnabled()
})

test('export modal groups agents/models/providers together and defaults to the full selection', async ({
  page,
}) => {
  await page.goto(HARNESS)
  await page.getByRole('button', { name: '导出' }).click()
  const dialog = page.getByRole('dialog', { name: '导出配置' })

  await expect(dialog.getByText('Agent、模型与提供商')).toBeVisible()
  await expect(dialog.getByText('环境、MCP 服务与技能包')).toBeVisible()
  // 7 个有库存的种类开关 + 10 个条目：不存在额外凭据开关。
  await expect(dialog.getByRole('checkbox')).toHaveCount(17)
  await expect(dialog.getByRole('checkbox', { name: /凭据|credential/i })).toHaveCount(0)
  for (const label of [
    'Agent: reviewer',
    'Agent: planner',
    '模型: openai/gpt-4o',
    '模型: anthropic/claude',
    '提供商: openai',
    '提供商: anthropic',
    '环境: dev-env',
    'MCP 服务: docs',
    '技能包: docs',
    '插件配置: offline-alpha',
  ]) {
    await expect(dialog.getByRole('checkbox', { name: label, exact: true })).toBeChecked()
  }
  await expect(dialog.getByText('7 类 · 10 项')).toBeVisible()
})

/** 共享 Checkbox 的 input 视觉隐藏；真实用户点击目标是与它同属一个 label 的方框与文案。 */
function checkableTarget(checkbox: Locator) {
  return checkbox.locator('..')
}

test('dependencies follow the selected source and cannot be removed on their own', async ({ page }) => {
  await page.goto(HARNESS)
  await page.getByRole('button', { name: '导出' }).click()
  const dialog = page.getByRole('dialog', { name: '导出配置' })
  const model = dialog.getByRole('checkbox', { name: '模型: openai/gpt-4o', exact: true })

  // 取消勾选 Model，但它仍被选中的 Agent 依赖，必须保持勾选且锁定。
  await checkableTarget(model).click()
  await expect(model).toBeChecked()
  await expect(model).toBeDisabled()
  await expect(dialog.getByText('自动加入').first()).toBeVisible()

  // 取消唯一来源后，依赖随之释放。
  await checkableTarget(dialog.getByRole('checkbox', { name: 'Agent: reviewer', exact: true })).click()
  await checkableTarget(dialog.getByRole('checkbox', { name: 'Agent: planner', exact: true })).click()
  await expect(model).not.toBeChecked()
})

test('export downloads the returned YAML as kk-studio-config.yaml', async ({ page }) => {
  await page.goto(HARNESS)
  await page.getByRole('button', { name: '导出' }).click()
  const dialog = page.getByRole('dialog', { name: '导出配置' })

  const [download] = await Promise.all([
    page.waitForEvent('download'),
    dialog.getByRole('button', { name: '导出' }).click(),
  ])
  expect(download.suggestedFilename()).toBe('kk-studio-config.yaml')
  await expect(page.getByText('已导出 kk-studio-config.yaml')).toBeVisible()
  await expect(page.getByRole('dialog')).toHaveCount(0)
})

test('export sends only directly selected roots while the UI shows the full scope', async ({ page }) => {
  await page.goto(HARNESS)
  await page.getByRole('button', { name: '导出' }).click()
  const dialog = page.getByRole('dialog', { name: '导出配置' })

  for (const kind of ['Agent', '模型', '提供商', '环境', 'MCP 服务', '技能包', '插件配置']) {
    await checkableTarget(dialog.getByRole('checkbox', { name: kind, exact: true })).click()
  }
  await checkableTarget(dialog.getByRole('checkbox', { name: 'Agent: reviewer', exact: true })).click()
  // UI 展示完整闭包（Agent + model + provider）。
  await expect(dialog.getByText('3 类 · 3 项')).toBeVisible()

  const [download] = await Promise.all([
    page.waitForEvent('download'),
    dialog.getByRole('button', { name: '导出' }).click(),
  ])
  expect(download.suggestedFilename()).toBe('kk-studio-config.yaml')
  // 提交的只有直接勾选的 root，依赖由后端补齐。
  expect(await page.evaluate(() => window.__syncExportRequest)).toEqual([
    { kind: 'agents', name: 'reviewer' },
  ])
})

test('import prechecks the file and requires explicit partial confirmation', async ({ page }) => {
  await page.goto(HARNESS)
  await page.locator('.settings-sync-file-input').setInputFiles({
    name: 'kk-studio-config.yaml',
    mimeType: 'application/yaml',
    buffer: Buffer.from('providers: []\n'),
  })
  const dialog = page.getByRole('dialog', { name: '导入配置' })
  // 选择文件只做预检查，确认前不执行导入。
  await expect(dialog.getByText('导入前请确认以下变更计划。')).toBeVisible()
  await expect(dialog.getByText('文件：kk-studio-config.yaml')).toBeVisible()
  await expect(dialog.getByText('将新增')).toBeVisible()
  await expect(dialog.getByText('同名冲突')).toBeVisible()
  const keepExisting = dialog.getByRole('checkbox', { name: /保留这些冲突项/ })
  await expect(dialog.getByRole('button', { name: '仅导入可用配置' })).toBeDisabled()
  await checkableTarget(keepExisting).click()
  await expect(dialog.getByRole('button', { name: '仅导入可用配置' })).toBeEnabled()
  await expect(dialog.getByText('将跳过')).toBeVisible()
  await expect(dialog.getByText('Agent: broken — unsupported tool')).toBeVisible()
  await expect(dialog.getByRole('button', { name: '确认导入' })).toHaveCount(0)
  expect(await page.evaluate(() => window.__syncImportYaml)).toBeUndefined()

  await dialog.getByRole('button', { name: '仅导入可用配置' }).click()
  await expect(dialog.getByText('已导入')).toBeVisible()
  await expect(dialog.getByText('已跳过')).toBeVisible()
  // YAML 内容提交给后端，但绝不渲染到页面。
  expect(await page.evaluate(() => window.__syncImportYaml)).toBe('providers: []\n')
  expect(await page.evaluate(() => window.__syncImportAllowPartial)).toBe(true)
  expect(await page.evaluate(() => window.__syncImportKeepExisting)).toBe(true)
  expect(await page.evaluate(() => window.__syncImportConflicts)).toEqual([
    { kind: 'models', name: 'openai/gpt-4o' },
  ])
  await expect(dialog.getByText('providers: []')).toHaveCount(0)
})

test('import shows credentials that must be configured without treating them as local resets at 360px', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 })
  await page.goto(HARNESS)
  await page.locator('#preview-mode').selectOption('credential')
  await page.locator('.settings-sync-file-input').setInputFiles({
    name: 'kk.yaml',
    mimeType: 'application/yaml',
    buffer: Buffer.from('providers: []\n'),
  })

  const dialog = page.getByRole('dialog', { name: '导入配置' })
  await expect(dialog.getByText('待配置凭据')).toBeVisible()
  const credentialSection = dialog.getByRole('heading', { name: '待配置凭据' }).locator('..')
  await expect(credentialSection.getByText('MCP 服务: docs')).toBeVisible()
  await expect(credentialSection.getByText('技能包: docs')).toBeVisible()
  await expect(credentialSection.getByText('插件配置: offline-alpha')).toBeVisible()
  await expect(credentialSection.getByText('插件配置: offline-beta')).toBeVisible()
  const confirm = dialog.getByRole('button', { name: '仅导入可用配置' })
  await expect(confirm).toBeEnabled()
  expect(await dialog.evaluate((el) => el.scrollWidth <= el.clientWidth + 1)).toBe(true)
  expect(await page.evaluate(() => window.__syncImportYaml)).toBeUndefined()

  await confirm.click()
  await expect(dialog.getByText('已导入')).toBeVisible()
  await expect(dialog.getByText('待配置凭据')).toBeVisible()
  expect(await page.evaluate(() => window.__syncImportYaml)).toBe('providers: []\n')
  expect(await page.evaluate(() => window.__syncImportAllowPartial)).toBe(true)
  await expect(credentialSection.getByText('MCP 服务: docs')).toBeVisible()
  await expect(credentialSection.getByText('技能包: docs')).toBeVisible()
  expect(await page.evaluate(() => window.__syncImportConflicts)).toEqual([])
})

test('import confirms a fully importable plan without partial authorization', async ({ page }) => {
  await page.goto(HARNESS)
  await page.locator('#preview-mode').selectOption('full')
  await page.locator('.settings-sync-file-input').setInputFiles({
    name: 'kk.yaml',
    mimeType: 'application/yaml',
    buffer: Buffer.from('providers: []\n'),
  })
  const dialog = page.getByRole('dialog', { name: '导入配置' })
  await expect(dialog.getByRole('button', { name: '仅导入可用配置' })).toHaveCount(0)
  await dialog.getByRole('button', { name: '确认导入' }).click()

  await expect(dialog.getByText('已导入')).toBeVisible()
  expect(await page.evaluate(() => window.__syncImportAllowPartial)).toBe(false)
})

test('import with no usable items offers no execute action', async ({ page }) => {
  await page.goto(HARNESS)
  await page.locator('#preview-mode').selectOption('empty')
  await page.locator('.settings-sync-file-input').setInputFiles({
    name: 'kk.yaml',
    mimeType: 'application/yaml',
    buffer: Buffer.from('agents: []\n'),
  })
  const dialog = page.getByRole('dialog', { name: '导入配置' })
  await expect(dialog.getByText('此文件没有可导入的配置。')).toBeVisible()
  await expect(dialog.getByRole('button', { name: '确认导入' })).toHaveCount(0)
  await expect(dialog.getByRole('button', { name: '仅导入可用配置' })).toHaveCount(0)
  await expect(dialog.getByRole('button', { name: '取消' })).toBeVisible()

  await dialog.getByRole('button', { name: '取消' }).click()
  await expect(page.getByRole('dialog')).toHaveCount(0)
  expect(await page.evaluate(() => window.__syncImportYaml)).toBeUndefined()
})

test('import check failure rejects with the settings alert and no confirm dialog', async ({ page }) => {
  await page.goto(HARNESS)
  await page.locator('#preview-mode').selectOption('fail')
  await page.locator('.settings-sync-file-input').setInputFiles({
    name: 'kk.yaml',
    mimeType: 'application/yaml',
    buffer: Buffer.from('providers: []\n'),
  })

  await expect(page.getByRole('alert')).toContainText('unsupported file structure')
  await expect(page.getByRole('dialog')).toHaveCount(0)
  expect(await page.evaluate(() => window.__syncImportYaml)).toBeUndefined()
})

test('import dialog closes on Escape from the preview', async ({ page }) => {
  await page.goto(HARNESS)
  await page.locator('.settings-sync-file-input').setInputFiles({
    name: 'kk.yaml',
    mimeType: 'application/yaml',
    buffer: Buffer.from('providers: []\n'),
  })
  const dialog = page.getByRole('dialog', { name: '导入配置' })
  await expect(dialog).toBeVisible()
  await page.keyboard.press('Escape')

  await expect(page.getByRole('dialog')).toHaveCount(0)
  expect(await page.evaluate(() => window.__syncImportYaml)).toBeUndefined()
})

for (const width of [1100, 360]) {
  test(`sync import dialog stays within the viewport at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 640 })
    await page.goto(HARNESS)
    await page.locator('.settings-sync-file-input').setInputFiles({
      name: 'kk.yaml',
      mimeType: 'application/yaml',
      buffer: Buffer.from('providers: []\n'),
    })
    const dialog = page.getByRole('dialog', { name: '导入配置' })
    const box = (await dialog.boundingBox())!

    expect(box.x).toBeGreaterThanOrEqual(0)
    expect(box.x + box.width).toBeLessThanOrEqual(width + 1)
    // 长清单在弹窗内滚动，底部操作始终可达。
    await expect(dialog.getByRole('button', { name: '仅导入可用配置' })).toBeVisible()
    const scrollWidth = await page.evaluate(() => document.documentElement.scrollWidth)
    expect(scrollWidth).toBeLessThanOrEqual(width + 1)
  })
}

for (const width of [1100, 360]) {
  test(`sync export dialog stays within the viewport at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 640 })
    await page.goto(HARNESS)
    await page.getByRole('button', { name: '导出' }).click()
    const dialog = page.getByRole('dialog', { name: '导出配置' })
    const box = (await dialog.boundingBox())!

    expect(box.x).toBeGreaterThanOrEqual(0)
    expect(box.x + box.width).toBeLessThanOrEqual(width + 1)
    // 长列表在弹窗内滚动，底部操作始终可达。
    await expect(dialog.getByRole('button', { name: '导出', exact: true })).toBeVisible()
    if (width === 360) {
      // Checkbox 的可点击区域是 label，而不是视觉上隐藏的 input。
      const checkbox = (await dialog.locator('label.ui-checkbox').first().boundingBox())!
      expect(checkbox.width).toBeGreaterThanOrEqual(44)
      expect(checkbox.height).toBeGreaterThanOrEqual(44)
    }
    const scrollWidth = await page.evaluate(() => document.documentElement.scrollWidth)
    expect(scrollWidth).toBeLessThanOrEqual(width + 1)
  })
}

test('renders the English copy consistently when the locale switches', async ({ page }) => {
  await page.goto(HARNESS)
  await page.getByRole('button', { name: /Locale: zh-CN/ }).click()
  await expect(page.getByRole('button', { name: 'Import' })).toBeVisible()
  await page.getByRole('button', { name: 'Export' }).click()
  const dialog = page.getByRole('dialog', { name: 'Export configuration' })
  await expect(dialog.getByText('Agents, Models & Providers')).toBeVisible()
  await checkableTarget(dialog.getByRole('checkbox', { name: 'Models: openai/gpt-4o', exact: true })).click()
  await expect(dialog.getByText('Auto-added').first()).toBeVisible()
})

test('renders the English import preview, partial confirmation and result', async ({ page }) => {
  await page.goto(HARNESS)
  await page.getByRole('button', { name: /Locale: zh-CN/ }).click()
  await expect(page.getByRole('button', { name: 'Import' })).toBeVisible()

  // partial：预览三段与显式部分导入文案。
  await page.locator('#preview-mode').selectOption('partial')
  await page.locator('.settings-sync-file-input').setInputFiles({
    name: 'kk.yaml',
    mimeType: 'application/yaml',
    buffer: Buffer.from('providers: []\n'),
  })
  let dialog = page.getByRole('dialog', { name: 'Import configuration' })
  await expect(dialog.getByText('Review the planned changes before importing.')).toBeVisible()
  await expect(dialog.getByText('File: kk.yaml')).toBeVisible()
  await expect(dialog.getByText('Will be added')).toBeVisible()
  await expect(dialog.getByText('Name conflicts')).toBeVisible()
  const keepExisting = dialog.getByRole('checkbox', { name: /Keep existing items/ })
  await keepExisting.locator('..').click()
  await expect(dialog.getByText('Will be skipped')).toBeVisible()
  await expect(dialog.getByText('Agents: broken — unsupported tool')).toBeVisible()
  await expect(dialog.getByRole('button', { name: 'Import available only' })).toBeVisible()

  await dialog.getByRole('button', { name: 'Import available only' }).click()
  await expect(dialog.getByText('Imported')).toBeVisible()
  await expect(dialog.getByText('Skipped')).toBeVisible()
  await dialog.locator('.modal-footer .btn-primary').click()

  // full：同一个执行按钮改用全量确认文案。
  await page.locator('#preview-mode').selectOption('full')
  await page.locator('.settings-sync-file-input').setInputFiles({
    name: 'kk.yaml',
    mimeType: 'application/yaml',
    buffer: Buffer.from('providers: []\n'),
  })
  dialog = page.getByRole('dialog', { name: 'Import configuration' })
  await expect(dialog.getByText('Will be added')).toBeVisible()
  await expect(dialog.getByRole('button', { name: 'Confirm import' })).toBeVisible()
})
