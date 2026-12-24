import { test, expect, type Page } from './fixture'
import type { PluginDTO } from '@/shared/api/generated/contracts'

// 使用真实页面与本地权威 fixture，不访问上游目录。
test('retry backoff strategy options save and clear dirty state', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 900 })
  // 只读目录端点（如 /api/platform/models）直接返回数组；模型选择字段按数组消费。
  await page.route('**/api/**', (route) => route.fulfill({ json: [] }))
  await page.goto('/browser-tests/settings-catalog-harness.html')
  await page.getByRole('link', { name: 'AI 运行时' }).click()
  const select = page.getByRole('button', { name: '退避策略', exact: true })
  await expect(select).toContainText('指数')
  await select.click()
  await expect(page.getByRole('option', { name: '指数', exact: true })).toBeVisible()
  await page.screenshot({ path: '../../reports/layout/settings-catalog-options.png' })
  await page.getByRole('option', { name: '固定', exact: true }).click()
  await expect(page.getByText('有未保存的更改')).toBeVisible()
  await page.getByRole('button', { name: '保存', exact: true }).click()
  await expect(page.locator('body')).toHaveAttribute('data-saved-strategy', 'FIXED')
  await expect(page.getByRole('button', { name: '保存', exact: true })).toBeDisabled()
  await expect(page.getByText('所有更改已保存')).toBeVisible()
  await page.screenshot({ path: '../../reports/layout/settings-catalog-saved.png' })
})

/** en-US 页签文案最长，作为页签栏宽度的回归基准。 */
const EN_TAB_LABELS = [
  'Preferences', 'Agent', 'Models', 'Providers', 'Skills',
  'Environments', 'Plugins', 'Sync',
  'General', 'Users',
  'AI Runtime',
  'Tools & Permissions',
  'Environment defaults',
  'Backend Network',
  'Storage & Media',
  'Network traversal',
  'Advanced',
]

const EN_SETTINGS_URL = '/browser-tests/settings-catalog-harness.html?locale=en-US'
const WIDE = { width: 1440, height: 900 }
const NARROW = { width: 390, height: 844 }

async function openEnSettingsTabs(page: Page, viewport: { width: number; height: number }) {
  await page.setViewportSize(viewport)
  // 只读目录端点（如 /api/platform/models）直接返回数组；模型选择字段按数组消费。
  await page.route('**/api/**', (route) => route.fulfill({ json: [] }))
  await page.goto(EN_SETTINGS_URL)
  // server 页签来自 settings schema，等全部页签渲染后再量宽度。
  await expect(page.getByRole('navigation').getByRole('link')).toHaveCount(EN_TAB_LABELS.length)
  return page.getByRole('navigation')
}

/** 页签自身的横向内容不溢出，即文案既没被省略号截断也没被折行裁切。 */
async function expectTabLabelsIntact(page: Page) {
  const clipped = await page
    .getByRole('link')
    .evaluateAll((tabs) =>
      tabs.filter((tab) => tab.scrollWidth > tab.clientWidth + 1).map((tab) => tab.textContent),
    )
  expect(clipped).toEqual([])
}

test('en-US settings tabs show without horizontal scrolling at 1440', async ({ page }) => {
  const tablist = await openEnSettingsTabs(page, WIDE)

  // 宽屏下每个页签都完整落在视口内，页签栏本身不产生横向溢出。
  expect(await tablist.getByRole('link').allInnerTexts()).toEqual(EN_TAB_LABELS)
  for (const label of EN_TAB_LABELS) {
    await expect(page.getByRole('link', { name: label, exact: true })).toBeInViewport({ ratio: 1 })
  }
  expect(await tablist.evaluate((el) => el.scrollWidth <= el.clientWidth + 1)).toBe(true)
  await expectTabLabelsIntact(page)
  await page.screenshot({ path: '../../reports/layout/settings-tabs-1440-en.png' })
})

test('en-US settings categories can be selected without horizontal scrolling at 390', async ({ page }) => {
  await page.setViewportSize(NARROW)
  await page.route('**/api/**', (route) => route.fulfill({ json: [] }))
  await page.goto(EN_SETTINGS_URL)
  const categories = page.getByRole('button', { name: 'Settings categories' })
  await categories.click()
  await expect(page.getByRole('listbox')).toBeVisible()
  await expect(page.getByRole('option', { name: 'Users', exact: true })).toBeVisible()
  await page.getByRole('option', { name: 'Sync', exact: true }).click()
  await expect(categories).toHaveText('Sync')
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(NARROW.width)
})

test('keeps the last preference reachable without scrolling either navigation layout', async ({ page }) => {
  await page.route('**/api/**', route => route.fulfill({ json: [] }))
  await page.goto(EN_SETTINGS_URL)
  const content = page.getByRole('region', { name: 'Settings content' })
  const lastShortcut = content.locator('.shortcut-row').last()
  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: 520 })
    const navigation = width === 390
      ? page.getByRole('button', { name: 'Settings categories' })
      : page.getByRole('navigation')
    await expect(lastShortcut).toBeAttached()
    const top = (await navigation.boundingBox())!.y
    const scroll = await content.evaluate(element => {
      element.scrollTop = element.scrollHeight
      return { offset: element.scrollTop, overflow: getComputedStyle(element).overflowY }
    })
    expect(scroll.overflow).toBe('auto')
    expect(scroll.offset).toBeGreaterThan(0)
    await expect(lastShortcut).toBeInViewport({ ratio: 1 })
    expect((await navigation.boundingBox())!.y).toBe(top)
  }
})

/**
 * 插件卡夹具：三枚徽标（版本 / 已生效 / 未连接）同时出现的最宽形态。
 * 文案与徽标数量取自真实 Plugins 页签，名称和 id 是卡片唯一可识别的文本。
 */
function pluginFixture(pluginId: string, name: string): PluginDTO {
  return {
    pluginId,
    name,
    pluginVersion: '1.0.0',
    authKind: { type: 'DEEP_LINK', regionCandidates: ['CN', 'EN'] },
    status: 'NOT_CONNECTED',
    region: null,
    expiresAt: null,
    nextRefreshAt: null,
    lastRefreshedAt: null,
    lastRefreshError: null,
    configuration: {
      version: '1',
      valuesJson: '{}',
      valuesSchema: { type: 'object', properties: {}, additionalProperties: false },
      defaults: {},
      secrets: {},
      credentialContextFields: [],
    },
    appliedVersion: '1',
    connectionCheckSupported: false,
    pluginToolNames: ['mavis_asr', 'mavis_extract_web'],
    canvasFunctionNames: [],
    applicationError: null,
  }
}

const PLUGINS_TAB_LABEL = { 'zh-CN': '插件', 'en-US': 'Plugins' } as const

function simplePluginFixture(pluginId: string, name: string): PluginDTO {
  return {
    ...pluginFixture(pluginId, name),
    authKind: null,
    status: null,
    pluginToolNames: ['single_tool'],
  }
}

function tallPendingPluginFixture(pluginId: string, name: string): PluginDTO {
  return {
    ...pluginFixture(pluginId, name),
    status: 'REAUTH_REQUIRED',
    region: 'CN',
    appliedVersion: '0',
    connectionCheckSupported: true,
    applicationError: 'Failed to connect upstream plugin worker during initialization check',
  }
}

async function openPluginsTab(
  page: Page,
  locale: keyof typeof PLUGINS_TAB_LABEL,
  viewport: { width: number; height: number },
  plugins: PluginDTO[] = [
    pluginFixture('comfyui', 'ComfyUI'),
    pluginFixture('minimax-mavis', 'MiniMax Mavis'),
  ],
) {
  await page.setViewportSize(viewport)
  // 兜底只读端点返回空数组；插件列表返回真实形状的卡片数据。
  await page.route('**/api/**', (route) => route.fulfill({ json: [] }))
  await page.route('**/api/me/plugins', (route) => route.fulfill({ json: plugins }))
  await page.goto(
    `/browser-tests/settings-catalog-harness.html${locale === 'en-US' ? '?locale=en-US' : ''}`,
  )
  if (viewport.width <= 640) {
    await page.getByRole('button', { name: locale === 'en-US' ? 'Settings categories' : '设置分类' }).click()
    await page.getByRole('option', { name: PLUGINS_TAB_LABEL[locale], exact: true }).click()
  } else {
    await page.getByRole('link', { name: PLUGINS_TAB_LABEL[locale], exact: true }).click()
  }
  await expect(page.locator('.plugin-card')).toHaveCount(plugins.length, { timeout: 15000 })
  return page.locator('.plugin-card').first()
}

test('preferences tab keeps keyboard shortcut list and heading without read-only description', async ({
  page,
}, info) => {
  await page.setViewportSize(WIDE)
  await page.route('**/api/**', (route) => route.fulfill({ json: [] }))

  await page.goto('/browser-tests/settings-catalog-harness.html')
  await expect(page.getByRole('heading', { name: '键盘快捷键' })).toBeVisible()
  await expect(page.getByText('Shift+Enter')).toBeVisible()
  await expect(page.getByText('本版本支持的键盘快捷键只读目录。')).toHaveCount(0)
  await page.getByRole('region', { name: '键盘快捷键' }).screenshot({ path: info.outputPath('settings-preferences-zh-CN.png') })

  await page.goto(EN_SETTINGS_URL)
  await expect(page.getByRole('heading', { name: 'Keyboard shortcuts' })).toBeVisible()
  await expect(page.getByText('Shift+Enter')).toBeVisible()
  await expect(page.getByText('Read-only catalog of the keyboard shortcuts supported by this version.')).toHaveCount(0)
})

test('plugin cards equalize cross-row heights in multi-column settings and stay natural in single-column', async ({
  page,
}, info) => {
  const plugins = [
    simplePluginFixture('simple-a', 'Simple Plugin A'),
    simplePluginFixture('simple-b', 'Simple Plugin B'),
    tallPendingPluginFixture('tall-pending', 'Tall Pending Plugin'),
  ]

  // 1440px 设置内容区为 2 列：第 1 行两张简卡必须与第 2 行高卡等高，且动作底对齐。
  await openPluginsTab(page, 'en-US', WIDE, plugins)
  const wideMetrics = await page.locator('.plugin-card').evaluateAll((cards) =>
    cards.map((card) => {
      const rect = card.getBoundingClientRect()
      const actionsRect = card.querySelector('.resource-card-actions')!.getBoundingClientRect()
      return {
        x: Math.round(rect.x),
        y: Math.round(rect.y),
        height: rect.height,
        bottomInset: rect.bottom - actionsRect.bottom,
      }
    }),
  )
  expect(new Set(wideMetrics.map((m) => m.x)).size).toBe(2)
  expect(new Set(wideMetrics.map((m) => m.y)).size).toBe(2)
  const wideHeights = wideMetrics.map((m) => m.height)
  expect(Math.max(...wideHeights) - Math.min(...wideHeights)).toBeLessThanOrEqual(1.5)
  for (const metric of wideMetrics) {
    expect(Math.abs(metric.bottomInset - 16)).toBeLessThanOrEqual(1.5)
  }
  await page.locator('.resource-grid').screenshot({ path: info.outputPath('settings-plugins-equal-1440.png') })

  // 900px 在有左侧导航栏的设置页内只余 1 列（< 776px 容器宽度）：保持单列自然高度。
  await openPluginsTab(page, 'en-US', { width: 900, height: 900 }, plugins)
  const mediumMetrics = await page.locator('.plugin-card').evaluateAll((cards) =>
    cards.map((card) => ({
      x: Math.round(card.getBoundingClientRect().x),
      height: card.getBoundingClientRect().height,
    })),
  )
  expect(new Set(mediumMetrics.map((m) => m.x)).size).toBe(1)
  expect(mediumMetrics[2]!.height).toBeGreaterThan(mediumMetrics[0]!.height + 40)

  // 390px 窄屏：单列自然高度、三枚动作按钮换行不截断且无横向溢出。
  await openPluginsTab(page, 'en-US', NARROW, plugins)
  const narrowMetrics = await page.locator('.plugin-card').evaluateAll((cards) =>
    cards.map((card) => {
      const rect = card.getBoundingClientRect()
      const buttons = Array.from(card.querySelectorAll('.resource-card-actions button')).map((btn) =>
        btn.getBoundingClientRect(),
      )
      return {
        height: rect.height,
        scrollOverflowY: card.scrollHeight - card.clientHeight,
        scrollOverflowX: card.scrollWidth - card.clientWidth,
        buttonsClipped: buttons.some((b) => b.right > rect.right - 16 + 1 || b.bottom > rect.bottom - 16 + 1),
      }
    }),
  )
  expect(narrowMetrics[2]!.height).toBeGreaterThan(narrowMetrics[0]!.height + 40)
  for (const metric of narrowMetrics) {
    expect(metric.scrollOverflowY).toBeLessThanOrEqual(1)
    expect(metric.scrollOverflowX).toBeLessThanOrEqual(1)
    expect(metric.buttonsClipped).toBe(false)
  }
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(NARROW.width)
  await page.locator('.resource-grid').screenshot({ path: info.outputPath('settings-plugins-mobile-390.png') })
})

for (const locale of ['zh-CN', 'en-US'] as const) {
  for (const viewport of [WIDE, NARROW]) {
    // 窄卡片的英文徽标最宽：整组徽标必须换到标题下方，名称与 id 不能再被挤成单个字符。
    test(`plugin card badges keep the name and id readable in ${locale} at ${viewport.width}px`, async ({
      page,
    }, info) => {
      const card = await openPluginsTab(page, locale, viewport)
      const headText = (await card.locator('.resource-card-head-text').boundingBox())!
      const title = (await card.locator('.resource-card-title').boundingBox())!
      const subtitle = (await card.locator('.resource-card-subtitle').boundingBox())!
      const badges = (await card.locator('.resource-card-badge').boundingBox())!

      // 标题与 id 各自占满整列，而不是被徽标压到只剩一个字符的宽度。
      expect(headText.width).toBeGreaterThan(200)
      expect(Math.abs(title.width - headText.width)).toBeLessThan(2)
      expect(Math.abs(subtitle.width - headText.width)).toBeLessThan(2)

      if (viewport.width === NARROW.width) {
        // 窄卡片：徽标整组落在标题与 id 之下，并与文字列左对齐（不回到图标下方）。
        expect(badges.y).toBeGreaterThanOrEqual(subtitle.y + subtitle.height - 1)
        expect(Math.round(badges.x)).toBe(Math.round(headText.x))
      } else {
        // 宽卡片保持既有的一行头部：徽标在文字列右侧、与标题同一行。
        expect(badges.x).toBeGreaterThanOrEqual(headText.x + headText.width - 1)
        expect(badges.y).toBeLessThan(title.y + title.height)
      }

      expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(
        viewport.width,
      )
      await page.screenshot({
        path: info.outputPath(`settings-plugins-badges-${locale}-${viewport.width}.png`),
      })
    })
  }
}
