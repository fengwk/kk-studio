import type { Page, WebSocketRoute } from '@playwright/test'
import type { AgentCreateDTO, AgentDTO, EnvironmentCreateDTO, EnvironmentDTO, ProviderCreateDTO, ProviderDTO } from '@/shared/api/generated/contracts'
import { testEnvironment } from '@/test-support/environment-test-fixtures'
import { makeSettingsDto, makeSettingsSchema } from '@/test-support/settings-test-fixtures'
import { test, expect } from './fixture'
import { APPLICATION_EVENTS_WEBSOCKET_URL, createApplicationEventsMuxPeer } from './application-events-mux'

const harness = '/browser-tests/account-settings-harness.html'
const admin = { id: '1', username: 'kkstudio', role: 'ADMIN', enabled: true, createdAt: 0, profile: {} }
const reader = { ...admin, id: '2', username: 'chen', role: 'USER' }

async function mockServer(page: Page, initial: typeof admin | null = admin) {
  let current = initial
  let users = [admin, reader]
  let writes = 0
  const providers: ProviderDTO[] = []
  const agents: AgentDTO[] = []
  const environments: EnvironmentDTO[] = [testEnvironment({ id: '3', name: 'Build host', status: 'READY' })]
  const sockets: WebSocketRoute[] = []
  await page.addInitScript(() => localStorage.setItem('kk-studio.locale', 'zh-CN'))
  await page.routeWebSocket(APPLICATION_EVENTS_WEBSOCKET_URL, (socket) => {
    sockets.push(socket)
    createApplicationEventsMuxPeer(socket)
  })
  await page.route('**/api/**', async (route) => {
    const req = route.request()
    const path = new URL(req.url()).pathname
    const problem = (status: number, reason: string) => route.fulfill({ status, contentType: 'application/problem+json', body: JSON.stringify({ status, reason, title: reason }) })
    if (path === '/api/auth/login') {
      const { username } = req.postDataJSON()
      current = users.find((item) => item.username === username && item.enabled) ?? null
      return current ? route.fulfill({ json: current }) : problem(401, 'INVALID_CREDENTIALS')
    }
    if (path === '/api/auth/password') writes++
    if (!current) return problem(401, 'NOT_AUTHENTICATED')
    if (path === '/api/auth/deployment') return route.fulfill({ json: { deploymentId: 'abc00000-0000-4000-8000-000000000001' } })
    if (path === '/api/auth/me') return route.fulfill({ json: current })
    if (path === '/api/auth/password') return problem(400, 'WRONG_PASSWORD')
    if (path === '/api/auth/logout') { current = null; return route.fulfill({ status: 204 }) }
    if (path === '/api/platform/settings/schema') return route.fulfill({ json: makeSettingsSchema() })
    if (path === '/api/platform/settings') return route.fulfill({ json: makeSettingsDto() })
    if (path === '/api/platform/providers') {
      if (req.method() === 'GET') return route.fulfill({ json: providers })
      const body = req.postDataJSON() as ProviderCreateDTO
      const provider: ProviderDTO = { ...body, credential: { configured: body.credential?.operation === 'SET' },
        id: '1', version: '1', createdAt: 0, updatedAt: 0,
        modelHttpRetryStatusCodes: body.modelHttpRetryStatusCodes ?? null,
        modelCallTimeoutMillis: '1800000', modelCallIdleTimeoutMillis: '120000' }
      providers.push(provider)
      return route.fulfill({ json: provider })
    }
    if (['/api/platform/models', '/api/platform/tools', '/api/me/plugins'].includes(path)) return route.fulfill({ json: [] })
    if (path === '/api/platform/agents') {
      if (req.method() === 'GET') return route.fulfill({ json: agents })
      const body = req.postDataJSON() as AgentCreateDTO
      const agent: AgentDTO = { ...body, cliPermissions: body.cliPermissions ?? ['READ'], id: '2', version: '1', createdAt: 0, updatedAt: 0 }
      agents.push(agent)
      return route.fulfill({ json: agent })
    }
    if (path === '/api/platform/mcp-servers') return route.fulfill({ json: [{ id: '5', name: 'search' }] })
    if (path === '/api/platform/skill-packages') return route.fulfill({ json: [{ id: '6', name: 'docs' }] })
    if (path === '/api/platform/environments') {
      if (req.method() === 'GET') return route.fulfill({ json: environments })
      const body = req.postDataJSON() as EnvironmentCreateDTO
      const card = testEnvironment({ id: '4', name: body.name, note: body.note,
        daemonConfig: body.daemonConfig, status: 'OFFLINE' })
      environments.push(card)
      return route.fulfill({ json: card })
    }
    const localRuntimesMatch = path.match(/^\/api\/platform\/environments\/[^/]+\/local-runtimes$/)
    if (localRuntimesMatch && req.method() === 'GET') {
      return route.fulfill({ json: [
        { runtime: 'pi', version: '0.4.0', installed: true, supported: true, nativeAgent: false },
        { runtime: 'claude', version: '1.2.3', installed: true, supported: true, nativeAgent: true },
      ] })
    }
    const bindCodeMatch = path.match(/^\/api\/platform\/environments\/[^/]+\/bind-codes$/)
    if (bindCodeMatch) {
      expect(req.postDataJSON()).toEqual({ expectedVersion: '1' })
      return route.fulfill({ json: { code: 'mock-code', expiresAt: Date.now() + 1_800_000 } })
    }
    if (path === '/api/users' && req.method() === 'GET') return route.fulfill({ json: users })
    if (path.startsWith('/api/users')) {
      const body = req.postDataJSON()
      const old = users.find((entry) => path.endsWith(`/${entry.id}`))
      if (users.some((entry) => entry.username === body.username && entry.id !== old?.id)) return problem(409, 'USERNAME_EXISTS')
      const item = { ...(old ?? { ...reader, id: String(users.length + 1) }), username: body.username, role: body.role, enabled: body.enabled ?? true }
      const nextUsers = [...users.filter((entry) => entry.id !== item.id), item]
      if (!nextUsers.some((entry) => entry.role === 'ADMIN' && entry.enabled)) return problem(409, 'LAST_ADMIN')
      users = nextUsers
      if (current?.id === item.id) current = item.enabled ? item : null
      return route.fulfill({ json: item })
    }
    return route.fulfill({ status: 404 })
  })
  return { expire: () => { current = null }, writes: () => writes, sockets }
}

async function login(page: Page, username: string) {
  await page.getByLabel('用户名', { exact: true }).fill(username)
  await page.getByLabel('密码', { exact: true }).fill('password123')
  await page.getByRole('button', { name: '登录', exact: true }).click()
}

test('login, HTTP expiry retaining drafts, WS expiry switching accounts, and password field error', async ({ page }) => {
  const server = await mockServer(page, null)
  await page.goto(harness)
  await login(page, 'unknown')
  await expect(page.getByRole('alert')).toHaveText('用户名或密码错误。')
  await login(page, admin.username)
  const draft = page.getByRole('textbox', { name: '草稿' })
  await draft.fill('unsent')
  await page.getByRole('button', { name: admin.username }).click()
  await page.getByRole('menuitem', { name: '修改密码' }).click()
  const editor = page.getByRole('dialog', { name: '修改密码' })
  await editor.getByLabel('当前密码').fill('bad')
  await editor.getByLabel('新密码', { exact: true }).fill('password123')
  await editor.getByLabel('确认新密码').fill('password123')
  await editor.getByRole('button', { name: '保存' }).click()
  await expect(editor.getByLabel('当前密码')).toHaveAttribute('aria-invalid', 'true')
  await expect(editor.getByRole('alert')).toHaveText('当前密码错误。')
  await editor.getByRole('button', { name: '取消' }).click()

  server.expire()
  await page.getByRole('button', { name: '测试写入' }).click()
  const reauth = page.getByRole('dialog', { name: '登录已失效' })
  await expect(reauth).toBeVisible()
  await login(page, admin.username)
  await expect(draft).toHaveValue('unsent')
  expect(server.writes()).toBe(2)
  await expect.poll(() => server.sockets.length).toBe(2)
  server.expire()
  await server.sockets[1].close({ code: 4001 })
  await expect(reauth).toBeVisible()
  await login(page, reader.username)
  await expect(page.getByRole('button', { name: reader.username })).toBeVisible()
  await expect(draft).toHaveValue('')
})

test('stale tab cannot save a same-version plugin under the other tab’s cookie before notification', async ({ page, context }) => {
  // Same browser cookie jar; delay cross-tab notifications on the stale page.
  await context.addInitScript(() => { if (location.protocol !== 'about:') localStorage.setItem('kk-studio.locale', 'zh-CN') })
  await page.addInitScript(() => {
    Object.defineProperty(window, 'BroadcastChannel', { value: undefined })
  })
  let cookieAccount: typeof admin | null = admin
  let saved = '{}'
  await context.route('**/api/**', async (route) => {
    const req = route.request()
    const path = new URL(req.url()).pathname
    const problem = (status: number, reason: string) => route.fulfill({ status, contentType: 'application/problem+json', body: JSON.stringify({ status, reason, title: reason }) })
    if (path === '/api/auth/login') {
      const { username } = req.postDataJSON()
      cookieAccount = [admin, reader].find((item) => item.username === username) ?? null
      return cookieAccount ? route.fulfill({ json: cookieAccount }) : problem(401, 'INVALID_CREDENTIALS')
    }
    if (path === '/api/auth/deployment') return route.fulfill({ json: { deploymentId: 'abc00000-0000-4000-8000-000000000001' } })
    if (path === '/api/auth/me') {
      return cookieAccount ? route.fulfill({ json: cookieAccount }) : problem(401, 'NOT_AUTHENTICATED')
    }
    if (path === '/api/auth/logout') {
      cookieAccount = null
      return route.fulfill({ status: 204 })
    }
    if (path === '/api/me/plugins/fixture/configuration' && req.method() === 'PUT') {
      // Mirror StudioAccountFilter: compare authenticated cookie identity, never header for authorization.
      if (!cookieAccount || req.headers()['x-studio-account'] !== cookieAccount.id) {
        return problem(401, 'NOT_AUTHENTICATED')
      }
      expect(req.postDataJSON().expectedVersion).toBe('1')
      saved = req.postDataJSON().valuesJson
      return route.fulfill({ status: 204 })
    }
    return route.fulfill({ json: [] })
  })
  await page.goto(harness)
  await expect(page.getByRole('button', { name: admin.username })).toBeVisible()
  await page.getByRole('textbox', { name: '草稿' }).fill('unsent')

  cookieAccount = null
  const other = await context.newPage()
  await other.goto(harness)
  await login(other, reader.username)
  await expect(other.getByRole('button', { name: reader.username })).toBeVisible()

  await page.getByRole('button', { name: '保存插件' }).click()
  await expect(page.getByRole('dialog', { name: '登录已失效' })).toBeVisible()
  expect(saved).toBe('{}')
  await other.close()
})

test('regular user sees personal settings and a direct admin address redirects', async ({ page }) => {
  await mockServer(page, reader)
  await page.goto(`${harness}#/settings/users`)
  await expect(page).toHaveURL(/settings\/preferences$/)
  const nav = page.getByRole('navigation', { name: '设置分类' })
  await expect(nav.getByRole('link')).toHaveText(['偏好', 'Agent', '模型', '提供商', '技能包', 'MCP 服务器', '环境', '插件', '同步'])
  await nav.getByRole('link', { name: '同步', exact: true }).click()
  await expect(page).toHaveURL(/settings\/sync$/)
})

// Exercise the owner-only UI against the production settings route and redacted mock responses.
for (const width of [1440, 390]) {
  test(`personal setup, Provider, Local Agent and Environment at ${width}px`, async ({ page }, info) => {
    await page.setViewportSize({ width, height: 900 })
    await mockServer(page, reader)
    await page.goto(`${harness}#/settings/preferences`)
    const capture = async (name: string) => {
      expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(width)
      await page.screenshot({ path: info.outputPath(`${name}-${width}.png`) })
    }
    const category = async (name: string) => {
      if (width > 640) await page.getByRole('navigation').getByRole('link', { name, exact: true }).click()
      else {
        await page.getByRole('button', { name: '设置分类' }).click()
        await page.getByRole('option', { name, exact: true }).click()
      }
    }
    await expect(page.getByRole('heading', { name: '配置你的第一个 Agent' })).toBeVisible()
    await capture('first-use')
    await page.getByRole('link', { name: '新建提供商' }).click()
    await page.getByRole('button', { name: '新建提供商', exact: true }).click()
    const dialog = page.getByRole('dialog')
    await dialog.getByRole('textbox', { name: '名称', exact: true }).fill('Demo Provider')
    await dialog.getByLabel('API Key', { exact: true }).fill('mock-value')
    await dialog.getByRole('button', { name: '创建', exact: true }).click()
    await page.getByRole('button', { name: '编辑 Demo Provider' }).click()
    await expect(dialog.getByLabel('API Key', { exact: true })).toHaveValue('')
    await expect(dialog.getByText('清除已保存的凭据', { exact: true })).toBeVisible()
    await capture('provider-write-only')
    await dialog.getByRole('button', { name: '取消' }).click()

    await category('Agent')
    await page.getByRole('button', { name: '新建 Agent', exact: true }).click()
    await dialog.getByRole('textbox', { name: '名称', exact: true }).fill('Local Assistant')
    await dialog.getByRole('button', { name: '驱动', exact: true }).click()
    await page.getByRole('option', { name: '本地运行时' }).click()
    await dialog.getByRole('button', { name: '环境', exact: true }).click()
    await page.getByRole('option', { name: 'Build host', exact: true }).click()
    await expect(dialog.getByRole('button', { name: '运行时', exact: true })).toBeEnabled()
    await dialog.getByRole('button', { name: '运行时', exact: true }).click()
    await page.getByRole('option', { name: /^pi/ }).click()
    await expect(dialog.getByLabel('启动参数')).toHaveCount(0)
    await capture('local-agent')
    await dialog.getByRole('button', { name: '创建', exact: true }).click()
    await expect(page.getByRole('button', { name: '编辑 Local Assistant' })).toBeVisible()
    await category('偏好')
    await expect(page.getByRole('heading', { name: '配置你的第一个 Agent' })).toHaveCount(0)

    await category('环境')
    await page.getByRole('button', { name: '新建环境' }).click()
    await dialog.getByRole('textbox', { name: '环境名称', exact: true }).fill('demo-host')
    await dialog.getByRole('button', { name: '添加环境变量', exact: true }).click()
    await dialog.getByText('search', { exact: true }).click()
    await dialog.getByText('docs', { exact: true }).click()
    await expect(dialog.getByRole('checkbox', { name: 'search' })).toBeChecked()
    await expect(dialog.getByRole('checkbox', { name: 'docs' })).toBeChecked()
    await capture('environment-mcp')
    await dialog.getByRole('button', { name: '移除', exact: true }).click()
    await dialog.getByRole('button', { name: '创建', exact: true }).click()
    // Creating the card opens its install dialog; copying issues the code into one command.
    await dialog.getByRole('button', { name: '复制安装命令', exact: true }).click()
    await expect(dialog.getByRole('textbox', { name: '安装命令' })).toHaveValue(/ \| KK_STUDIO_BIND_CODE=\$'mock-code' bash -s -- --env \$'abc00000-0000-4000-8000-000000000001\.4'\)$/)
    await capture('environment-install')
  })
}

test('admin schema shows STUN and private destination editing hints', async ({ page }, info) => {
  await page.setViewportSize({ width: 1440, height: 900 })
  await mockServer(page)
  await page.goto(`${harness}#/settings/mux`)
  await expect(page.getByRole('textbox', { name: 'STUN 地址' })).toBeVisible()
  await page.getByRole('button', { name: '帮助：STUN 地址' }).click()
  await expect(page.getByText(/留空表示不使用公网 STUN/)).toBeVisible()
  await page.screenshot({ path: info.outputPath('admin-stun-1440.png') })
  await page.getByRole('link', { name: '后端网络' }).click()
  await expect(page.getByRole('textbox', { name: '允许的内网目的地' })).toBeVisible()
  await page.getByRole('button', { name: '帮助：允许的内网目的地' }).click()
  await expect(page.getByText(/留空表示不放行任何内网目的地/)).toBeVisible()
  await page.screenshot({ path: info.outputPath('admin-private-destinations-1440.png') })
})

test('administrator creates, renames and disables users', async ({ page }) => {
  await mockServer(page)
  await page.goto(`${harness}#/settings/users`)
  await page.getByRole('button', { name: '新建用户' }).click()
  const editor = page.getByRole('dialog')
  await editor.getByLabel('用户名').fill('chen')
  await editor.getByLabel('密码', { exact: true }).fill('password123')
  await editor.getByRole('button', { name: '保存' }).click()
  await expect(editor.getByLabel('用户名')).toHaveAttribute('aria-invalid', 'true')
  await editor.getByLabel('用户名').fill('new-user')
  await editor.getByRole('button', { name: '保存' }).click()
  await page.getByRole('button', { name: '编辑 new-user' }).click()
  await editor.getByLabel('用户名').fill('renamed')
  await editor.getByLabel('账号状态').click()
  await page.getByRole('option', { name: '停用' }).click()
  await editor.getByRole('button', { name: '保存' }).click()
  const confirm = page.getByRole('alertdialog')
  await expect(confirm).toContainText('撤销登录并暂停定时任务')
  await confirm.getByRole('button', { name: '确认停用' }).click()
  await expect(page.getByRole('button', { name: '编辑 renamed' })).toBeVisible()
  await expect(page.getByText('已停用')).toBeVisible()
})

test('renaming the current account updates the avatar; disabling it returns to login', async ({ page }) => {
  await mockServer(page)
  await page.goto(`${harness}#/settings/users`)
  await page.getByRole('button', { name: '编辑 kkstudio' }).click()
  const editor = page.getByRole('dialog')
  await editor.getByLabel('用户名').fill('renamed-admin')
  await editor.getByRole('button', { name: '保存' }).click()
  await expect(page.getByRole('button', { name: '编辑 renamed-admin' })).toBeVisible()
  await page.getByRole('button', { name: '返回' }).click()
  await expect(page.getByRole('button', { name: 'renamed-admin' })).toHaveText('R')
  await page.getByRole('link', { name: '设置' }).click()
  await page.getByRole('link', { name: '用户' }).click()
  await page.getByRole('button', { name: '编辑 renamed-admin' }).click()
  await editor.getByLabel('账号状态').click()
  await page.getByRole('option', { name: '停用' }).click()
  await editor.getByRole('button', { name: '保存' }).click()
  await page.getByRole('button', { name: '确认停用' }).click()
  await expect(editor.getByLabel('账号状态')).toHaveAttribute('aria-invalid', 'true')
  await editor.getByRole('button', { name: '取消' }).click()
  await page.getByRole('button', { name: '编辑 chen' }).click()
  await editor.getByLabel('角色', { exact: true }).click()
  await page.getByRole('option', { name: '管理员', exact: true }).click()
  await editor.getByRole('button', { name: '保存' }).click()
  await expect(editor).toHaveCount(0)
  await page.getByRole('button', { name: '编辑 renamed-admin' }).click()
  await editor.getByLabel('账号状态').click()
  await page.getByRole('option', { name: '停用' }).click()
  await editor.getByRole('button', { name: '保存' }).click()
  await page.getByRole('button', { name: '确认停用' }).click()
  await expect(page.getByRole('button', { name: '登录', exact: true })).toBeVisible()
  await expect(page.getByRole('navigation', { name: '设置分类' })).toHaveCount(0)
})

test('settings back uses the shared confirmation and can return to the original address', async ({ page }) => {
  await mockServer(page)
  await page.goto(`${harness}#/?draft=1`)
  await page.getByRole('link', { name: '设置', exact: true }).click()
  await page.getByRole('link', { name: 'AI 运行时' }).click()
  await expect(page.getByRole('button', { name: '帮助：最大重试次数', exact: true })).toBeVisible()
  const retries = page.getByLabel('最大重试次数', { exact: true })
  await retries.fill('4')
  const back = page.getByRole('button', { name: '返回' })
  await back.click()
  const confirmation = page.getByRole('alertdialog', { name: '放弃未保存的修改？' })
  await confirmation.getByRole('button', { name: '继续编辑' }).click()
  await expect(retries).toHaveValue('4')
  await back.click()
  await confirmation.getByRole('button', { name: '放弃修改' }).click()
  await expect(page).toHaveURL(/#\/\?draft=1$/)
})

test('capture login and user settings at acceptance widths', async ({ page }, info) => {
  await mockServer(page, null)
  for (const width of [1440, 390, 320]) {
    await page.setViewportSize({ width, height: width === 320 ? 720 : 900 })
    await page.goto(`${harness}#/settings/users`)
    if (width !== 1440) {
      await page.goto(harness)
      await page.getByRole('button', { name: admin.username }).click()
      await page.getByRole('menuitem', { name: '退出登录' }).click()
      await page.getByRole('alertdialog', { name: '退出登录' }).getByRole('button', { name: '退出登录' }).click()
      await expect(page.getByRole('button', { name: '登录', exact: true })).toBeVisible()
      await page.goto(`${harness}#/settings/users`)
    }
    await expect(page.getByRole('button', { name: '登录', exact: true })).toBeVisible()
    await page.screenshot({ path: info.outputPath(`login-${width}.png`) })
    await login(page, admin.username)
    await expect(page.getByRole('button', { name: '编辑 kkstudio' })).toBeVisible()
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(width)
    if (width < 640) expect((await page.getByRole('button', { name: '返回' }).boundingBox())?.width).toBe(44)
    await page.screenshot({ path: info.outputPath(`users-${width}.png`) })
  }
})
