import type { Locator, Page } from '@playwright/test'
import { makeSettingsDto, makeSettingsSchema } from '@/test-support/settings-test-fixtures'
import { APPLICATION_EVENTS_WEBSOCKET_URL, createApplicationEventsMuxPeer } from './application-events-mux'
import { expect, test } from './fixture'

test.use({ launchOptions: { ignoreDefaultArgs: ['--hide-scrollbars'] } })
const username = 'disabled-administrator-with-long-name'

async function openUsers(page: Page, locale: string) {
  const admin = { id: '1', username: 'admin', enabled: true, role: 'ADMIN', createdAt: 0, profile: {} }
  const responses = new Map<string, unknown>([
    ['/api/auth/deployment', { deploymentId: 'abc00000-0000-4000-8000-000000000001' }],
    ['/api/auth/me', admin],
    ['/api/platform/settings/schema', makeSettingsSchema()],
    ['/api/platform/settings', makeSettingsDto()],
    ['/api/users', [admin, { ...admin, id: '2', username, enabled: false }]],
  ])
  await page.addInitScript(value => localStorage.setItem('kk-studio.locale', value), locale)
  await page.routeWebSocket(APPLICATION_EVENTS_WEBSOCKET_URL, socket => { createApplicationEventsMuxPeer(socket) })
  await page.route('**/api/**', route => {
    const path = new URL(route.request().url()).pathname
    return route.fulfill(responses.has(path) ? { json: responses.get(path) } : { status: 404 })
  })
  await page.goto('/browser-tests/account-settings-harness.html#/settings/users')
}

for (const locale of ['en-US', 'zh-CN']) {
  test(`user cards keep both badges and actions accessible across sidebar breakpoint (${locale})`, async ({ page }) => {
    await openUsers(page, locale)
    const card = page.getByRole('article').filter({ hasText: username })
    for (const width of [320, 640, 641]) {
      await page.setViewportSize({ width, height: 800 })
      const badges = card.locator('.resource-card-badge > *')
      await expect(badges).toHaveText(locale === 'en-US' ? ['Administrator', 'Disabled'] : ['管理员', '已停用'])
      expect(await card.getByRole('heading').evaluate(el => el.clientWidth)).toBeGreaterThan(0)
      for (const badge of await badges.all()) await expect(badge).toBeInViewport({ ratio: 1 })
      expect(await page.locator('.settings-route-content').evaluate(el => el.scrollWidth - el.clientWidth)).toBe(0)
      expect(await page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBe(0)
      const create = page.getByRole('button', { name: locale === 'en-US' ? 'New user' : '新建用户' })
      for (const button of [card.getByRole('button'), create]) {
        await expect(button).toBeInViewport({ ratio: 1 })
        await button.click()
        await expect(page.getByRole('dialog')).toBeVisible()
        await page.keyboard.press('Escape')
        await expect(page.getByRole('dialog')).toHaveCount(0)
      }
    }
  })
}

async function choose(page: Page, trigger: Locator, name: string) {
  await trigger.click()
  const menu = page.getByRole('listbox')
  await expect(menu).toBeVisible()
  const width = await trigger.evaluate(el => el.getBoundingClientRect().width)
  const { left, right, menuWidth } = await menu.evaluate(el => {
    const rect = el.getBoundingClientRect()
    return { left: rect.left, right: document.documentElement.clientWidth - rect.right, menuWidth: rect.width }
  })
  expect(menuWidth).toBeGreaterThanOrEqual(width)
  expect(Math.min(left, right)).toBeGreaterThanOrEqual(8)
  await menu.getByRole('option', { name, exact: true }).click()
  await expect(trigger).toHaveText(name)
}

test('mobile navigation and role menus fit the visible viewport with and without a scrollbar', async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 720 })
  await openUsers(page, 'en-US')
  const nav = page.locator('.settings-route-mobile .ui-select-trigger')
  await choose(page, nav, 'Preferences')
  await page.evaluate(() => { document.documentElement.style.overflowY = 'scroll' })
  expect(await page.evaluate(() => innerWidth - document.documentElement.clientWidth)).toBeGreaterThan(0)
  await choose(page, nav, 'Users')
  await page.getByRole('button', { name: `Edit ${username}` }).click()
  const role = page.getByRole('dialog').getByLabel('Role', { exact: true })
  await choose(page, role, 'User')
  await page.evaluate(() => { document.documentElement.style.overflowY = '' })
  await choose(page, role, 'Administrator')
})
