import { mkdirSync } from 'node:fs'
import { join } from 'node:path'
import { expect, test, type Locator, type Page } from '@playwright/test'
import { tokenColor } from './fixture'
import { routeApplicationEvents } from './application-events-mux'
import { url } from '@/shared/api/client'
import type { EnvironmentBindCodeDTO, EnvironmentDTO } from '@/shared/api/generated/contracts'
import {
  testDaemonConfig,
  testEnvironment,
  testRuntimeStatus,
} from '@/test-support/environment-test-fixtures'

// 全量 layout 回归也会收集本文件，剪贴板读写权限由本文件自持，不依赖专属 install 配置。
test.use({ permissions: ['clipboard-read', 'clipboard-write'] })

const HARNESS_URL = '/browser-tests/environment-install-harness.html'

const token = 'browser-private-token'
/**
 * 环境卡与页级搜索的双语文案：卡片以状态名称为主，内部状态码只留在诊断事件里。
 * 文案跟随 `frontend/src/shared/i18n/catalogs/environment.ts`。
 */
const environmentPageCopy = {
  'zh-CN': {
    ready: '就绪',
    connecting: '连接中',
    offline: '离线',
    neverConnected: '尚未连接',
    unavailable: '不可用',
    searchLabel: '搜索环境',
    searchPlaceholder: '搜索环境名称或 ID',
    // 卡片版本行在所有兄弟卡片上共用同一标签，不按版本来源改名。
    daemonVersionRow: 'Daemon 版本',
    noMatch: '暂无匹配环境',
    refreshFailed: '刷新失败',
    refreshStale: '刷新失败 · 显示上次数据',
    create: '新建环境',
    close: '关闭',
    manage: (name: string) => `管理 ${name}`,
    manageDialog: (name: string) => `管理环境：${name}`,
  },
  'en-US': {
    ready: 'Ready',
    connecting: 'Connecting',
    offline: 'Offline',
    neverConnected: 'Not connected yet',
    unavailable: 'Unavailable',
    searchLabel: 'Search environments',
    searchPlaceholder: 'Search environment name or ID',
    daemonVersionRow: 'Daemon Version',
    noMatch: 'No matching environments',
    refreshFailed: 'Refresh failed',
    refreshStale: 'Refresh failed · Showing last data',
    create: 'New Environment',
    close: 'Close',
    manage: (name: string) => `Manage ${name}`,
    manageDialog: (name: string) => `Manage Environment: ${name}`,
  },
} as const
const savedConfig = testDaemonConfig({
  bashExecutable: '/bin/bash',
  lsp: { servers: { ts: { command: ['~/ts-server', "quote'$`"], extensions: ['.ts'], enabled: true, env: {} } } },
  proxyUrl: null,
})

/** 卡片与管理弹窗共用的英文/中文文案在窄屏也不能产生横向溢出。 */
async function expectNoHorizontalOverflow(page: Page, width: number): Promise<void> {
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
}

/** The labelled command block must wrap long commands instead of widening the modal or page. */
async function expectCommandWrap(command: Locator): Promise<void> {
  const { clientWidth, scrollWidth } = await command.evaluate(element => ({
    clientWidth: element.clientWidth,
    scrollWidth: element.scrollWidth,
  }))
  expect(scrollWidth).toBeLessThanOrEqual(clientWidth + 1)
}

/**
 * 搜索占位文案必须完整可读：用输入框自身的字体真实排版后，宽度要放进可用内容区，
 * 否则提示会被截断成省略号。
 */
async function expectPlaceholderFits(search: Locator): Promise<void> {
  const metrics = await search.evaluate((element: HTMLInputElement) => {
    const style = getComputedStyle(element)
    const probe = document.createElement('span')
    probe.textContent = element.placeholder
    probe.style.position = 'absolute'
    probe.style.left = '-10000px'
    probe.style.whiteSpace = 'pre'
    probe.style.fontFamily = style.fontFamily
    probe.style.fontSize = style.fontSize
    probe.style.fontWeight = style.fontWeight
    probe.style.fontStyle = style.fontStyle
    probe.style.letterSpacing = style.letterSpacing
    document.body.appendChild(probe)
    const text = probe.getBoundingClientRect().width
    probe.remove()
    const padding =
      Number.parseFloat(style.paddingLeft) + Number.parseFloat(style.paddingRight)
    return {
      placeholder: element.placeholder,
      text,
      available: element.clientWidth - padding,
    }
  })
  const { placeholder, text, available } = metrics
  expect(text, `placeholder "${placeholder}" must not be truncated`).toBeLessThanOrEqual(available)
}

/** 卡片上唯一的入口是「管理 <name>」：读取会话、配置与全部动作都在弹窗里。 */
function manageButton(page: Page, name: string) {
  return page.getByRole('button', { name: `管理 ${name}`, exact: true })
}

async function openManage(page: Page, name: string) {
  await manageButton(page, name).click()
  const dialog = page.getByRole('dialog', { name: `管理环境：${name}` })
  await expect(dialog).toBeVisible()
  return dialog
}

/** 管理弹窗的动作只给纯动作名；点选后先关闭弹窗，再进入原有子流程。 */
async function pickManageAction(page: Page, name: string, label: string) {
  const dialog = await openManage(page, name)
  await dialog.getByRole('button', { name: label, exact: true }).click()
  await expect(dialog).toHaveCount(0)
}

test('LAN HTTP issues and copies one install command, shows live connection status, and keeps uninstall unchanged', async ({ page, context, baseURL }, testInfo) => {
  const origin = 'http://192.0.2.10:8080'
  await page.setViewportSize({ width: 390, height: 844 })
  // Replay the local harness at a non-loopback origin without depending on the machine’s LAN address.
  await page.route(`${origin}/**`, async route => {
    const { pathname, search } = new URL(route.request().url())
    await route.fulfill({ response: await route.fetch({ url: new URL(pathname + search, baseURL).href }) })
  })
  const card = testEnvironment({ id: 'env-new', name: 'fresh-box', status: 'OFFLINE', ready: false, lastSeenAt: null })
  let connected = false
  const bindCodeCalls: string[] = []
  await page.route(`${origin}/api/platform/environments**`, async route => {
    const { pathname } = new URL(route.request().url())
    if (pathname.endsWith('/runtime')) return route.fulfill({ json: testRuntimeStatus() })
    if (pathname.endsWith('/events')) return route.fulfill({ json: [] })
    if (pathname.endsWith('/skills')) return route.fulfill({ json: { items: [] } })
    if (pathname.endsWith('/local-runtimes')) return route.fulfill({ json: [] })
    if (pathname.endsWith('/bind-codes')) {
      bindCodeCalls.push(route.request().method())
      return route.fulfill({ json: { code: 'browser-install-code', expiresAt: Date.now() + 30 * 60_000 } satisfies EnvironmentBindCodeDTO })
    }
    return route.fulfill({ json: [connected ? { ...card, status: 'READY', ready: true, lastSeenAt: Date.now() } : card] })
  })
  let notifyConnected: (() => void) | undefined
  await routeApplicationEvents(context, (frame, send) => {
    if (frame.type !== 'subscribe') return
    send({ type: 'subscribed', resource: frame.resource, cursor: '0' })
    if (JSON.stringify(frame.resource) === '{"kind":"environments"}') {
      notifyConnected = () => send({ type: 'event', resource: frame.resource, name: 'changed', data: {} })
    }
  })
  await page.addInitScript(() => {
    document.addEventListener('copy', () => {
      const area = document.activeElement
      if (area instanceof HTMLTextAreaElement) document.documentElement.dataset.copiedCommand = area.value
    })
  })
  await page.goto(`${origin}${HARNESS_URL}?locale=en-US`)
  await expect(statusBadge(page, card.name)).toHaveText('Not connected yet')
  await page.getByRole('button', { name: `Install / Overwrite ${card.name}` }).click()
  const dialog = page.getByRole('dialog', { name: 'Install / Overwrite' })
  const httpsWarning = 'HTTPS'
  await expect(dialog.getByRole('alert')).toContainText(httpsWarning)
  await expect(dialog.getByRole('status')).toContainText('Waiting')
  await expect(dialog.getByRole('group', { name: 'Install command' })).toHaveCount(0)
  await page.screenshot({ path: testInfo.outputPath('environment-install-lan-http.png') })

  await dialog.getByRole('button', { name: 'Operating system' }).click()
  await page.getByRole('option', { name: 'Linux', exact: true }).click()
  await dialog.getByRole('button', { name: 'Copy install command', exact: true }).click()
  const commandGroup = dialog.getByRole('group', { name: 'Install command' })
  const commandBlock = commandGroup.getByRole('textbox', { name: 'Install command' })
  await expect(commandBlock).toBeVisible()
  await expect(commandBlock).toHaveAttribute('readonly', '')
  const studioHost = 'http://localhost:8080'
  const command = `(set -o pipefail; curl -fsSL $'${studioHost}/api/platform/environments/env-new/install-script?os=linux' | KK_STUDIO_BIND_CODE=$'browser-install-code' bash)`
  await expect(commandBlock).toHaveValue(command)
  await expect(page.locator('html')).toHaveAttribute('data-copied-command', command)
  await expect(page.locator('.ui-toast[role="status"]')).toContainText('30 minutes')
  expect(bindCodeCalls).toEqual(['POST'])

  await expect.poll(() => Boolean(notifyConnected)).toBe(true)
  connected = true
  notifyConnected?.()
  await expect(dialog.getByRole('status').filter({ hasText: /^Connected$/ })).toBeVisible()
  await expect(dialog.getByText(/reinstall/i)).toBeVisible()
  await expectNoHorizontalOverflow(page, 390)
  await page.screenshot({ path: testInfo.outputPath('install-connected-lan-http.png') })
  await dialog.getByRole('button', { name: 'Close', exact: true }).last().click()

  await page.getByRole('button', { name: `Manage ${card.name}`, exact: true }).click()
  await page.getByRole('dialog', { name: `Manage Environment: ${card.name}` })
    .getByRole('button', { name: 'Uninstall', exact: true }).click()
  const uninstall = page.getByRole('dialog', { name: 'Uninstall environment' })
  await expect(uninstall.getByRole('alert')).toContainText(httpsWarning)
  await page.screenshot({ path: testInfo.outputPath('environment-uninstall-lan-http.png') })
  await uninstall.getByRole('button', { name: 'Operating system' }).click()
  await page.getByRole('option', { name: 'Linux', exact: true }).click()
  await uninstall.getByRole('button', { name: 'Copy uninstall command for Studio host', exact: true }).click()
  await expect(page.locator('.ui-toast[role="status"]')).toContainText('Uninstall command copied.')
  await expect(page.locator('html')).toHaveAttribute('data-copied-command',
    `(set -o pipefail; curl -fsSL $'${studioHost}/api/platform/environments/env-new/uninstall-script?os=linux' | bash)`)
  await expectNoHorizontalOverflow(page, 390)
})

async function api(
  page: Page,
  configurationProblems: EnvironmentDTO['configurationProblems'] = [],
  daemonConfig = savedConfig,
) {
  let card: EnvironmentDTO = testEnvironment({
    id: 'env-1',
    name: 'host-one',
    note: 'saved note',
    version: '7',
    // 曾经安装过、当前离线：卡片只有管理入口，安装/覆盖仍可从弹窗进入。
    status: configurationProblems.length > 0 ? 'READY' : 'OFFLINE',
    ready: configurationProblems.length > 0,
    statusExpiresAt: configurationProblems.length > 0 ? Date.now() + 60_000 : null,
    daemonVersion: '1.0.0',
    daemonConfig,
    configurationProblems,
  })
  let conflict = false
  const calls: string[] = []
  const updateBodies: Record<string, unknown>[] = []
  const createBodies: Record<string, unknown>[] = []
  await page.route('**/api/platform/environments**', async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    const method = request.method()
    calls.push(`${method} ${path}`)
    if (method === 'PUT') {
      const body = request.postDataJSON()
      updateBodies.push(body)
      expect(Object.keys(body).sort()).toEqual(['daemonConfig', 'expectedVersion', 'note', 'relayOnly'])
      if (conflict || body.expectedVersion !== card.version) {
        conflict = false
        card = { ...card, version: String(BigInt(card.version) + 1n) }
        return route.fulfill({
          status: 409,
          contentType: 'application/problem+json',
          json: { type: 'about:blank', status: 409, code: 'version_conflict', title: 'conflict' },
        })
      }
      card = {
        ...card,
        note: body.note,
        daemonConfig: body.daemonConfig,
        version: String(BigInt(card.version) + 1n),
      }
      return route.fulfill({ json: card })
    }
    if (method === 'POST' && path.endsWith('/skills')) {
      return route.fulfill({ json: { items: [] } })
    }
    if (method === 'GET' && path.endsWith('/local-runtimes')) {
      return route.fulfill({ json: [] })
    }
    if (path.endsWith('/bind-codes')) {
      expect(request.postDataJSON()).toEqual({ expectedVersion: card.version })
      return route.fulfill({
        json: { code: 'browser-install-code', expiresAt: Date.now() + 30 * 60_000 } satisfies EnvironmentBindCodeDTO,
      })
    }
    if (method === 'POST') {
      const body = request.postDataJSON()
      createBodies.push(body)
      expect(Object.keys(body).sort()).toEqual(['daemonConfig', 'name', 'note'])
      card = testEnvironment({
        id: 'env-new',
        name: body.name,
        note: body.note,
        daemonConfig: body.daemonConfig,
        version: '0',
        status: 'OFFLINE',
        ready: false,
      })
      return route.fulfill({ json: card })
    }
    if (method === 'GET' && path === '/api/platform/environments') {
      return route.fulfill({ json: [card] })
    }
    if (method === 'GET' && path === '/api/platform/environments/env-1') {
      return route.fulfill({ json: card })
    }
    if (method === 'GET' && path === '/api/platform/environments/env-new') {
      return route.fulfill({ json: card })
    }
    return route.fulfill({ status: 404, json: { code: 'not_found' } })
  })
  return {
    calls,
    updateBodies,
    createBodies,
    conflictNext: () => {
      conflict = true
    },
  }
}

for (const viewport of [
  { width: 1440, height: 900, locale: 'en-US' as const },
  { width: 390, height: 844, locale: 'zh-CN' as const },
]) {
  test(`shows capability configuration problems on the card and beside each editor section at ${viewport.width}x${viewport.height}`, async ({ page }, testInfo) => {
    await page.setViewportSize({ width: viewport.width, height: viewport.height })
    const retained = viewport.locale === 'en-US'
      ? 'The previous configuration remains active.'
      : '仍在使用之前的配置。'
    const capabilityNames = viewport.locale === 'en-US'
      ? ['LSP', 'MCP', 'Local Agent']
      : ['LSP', 'MCP', '本地 Agent']
    const problems: EnvironmentDTO['configurationProblems'] = [
      { capability: 'lsp', version: '8', code: 'INVALID_LSP_COMMAND', field: 'lsp.servers.ts.command' },
      { capability: 'mcp', version: '8', code: 'INVALID_MCP_SERVER', field: 'mcpServers.search.url' },
      { capability: 'local-agent', version: '8', code: 'INVALID_LOCAL_AGENT', field: 'localAgent.maxConcurrentSessions' },
    ]
    await api(page, problems, testDaemonConfig({
      lsp: savedConfig.lsp,
      localAgent: { maxConcurrentSessions: 4 },
      mcpServers: { search: { type: 'http', url: 'https://mcp.example.com/mcp', enabled: true, includeTools: [], excludeTools: [] } },
    }))
    await page.goto(`${HARNESS_URL}?locale=${viewport.locale}`)

    const card = page.locator('.environment-card')
    for (const [index, problem] of problems.entries()) {
      await expect(card).toContainText(capabilityNames[index]!)
      await expect(card).toContainText(problem.field!)
    }
    await expect(card).toContainText(retained)
    await page.screenshot({ path: testInfo.outputPath(`configuration-problems-card-${viewport.width}x${viewport.height}.png`) })

    const editButton = viewport.locale === 'en-US' ? 'Edit configuration host-one' : '编辑配置 host-one'
    await card.getByRole('button', { name: editButton, exact: true }).click()
    const dialog = page.getByRole('dialog')
    for (const [index, problem] of problems.entries()) {
      const notice = dialog.getByRole('status').filter({ hasText: problem.field! })
      await expect(notice).toContainText(capabilityNames[index]!)
      await expect(notice).toContainText(problem.field!)
      await expect(notice).toContainText(retained)
    }
    const lsp = dialog.getByRole('group', { name: viewport.locale === 'en-US' ? 'LSP servers ts' : 'LSP 服务器 ts', exact: true })
    await expect(lsp.getByRole('textbox', { name: viewport.locale === 'en-US' ? 'Command' : '启动命令' })).toHaveValue(/ts-server/)
    await expect(dialog.getByRole('textbox', { name: viewport.locale === 'en-US' ? 'Local Agent concurrency limit' : '本地 Agent 并发上限' })).toHaveValue('4')
    const mcp = dialog.getByRole('group', { name: viewport.locale === 'en-US' ? 'MCP servers search' : 'MCP 服务器 search', exact: true })
    await expect(mcp.getByRole('textbox', { name: 'URL' })).toHaveValue('https://mcp.example.com/mcp')
    await page.screenshot({ path: testInfo.outputPath(`configuration-problems-modal-${viewport.width}x${viewport.height}.png`) })
    await dialog.getByRole('status').filter({ hasText: 'lsp.servers.ts.command' }).scrollIntoViewIfNeeded()
    await page.screenshot({ path: testInfo.outputPath(`configuration-problems-lsp-${viewport.width}x${viewport.height}.png`) })
    await expectNoHorizontalOverflow(page, viewport.width)
  })
}

test('keeps an invalid AGENTS path in the input and blocks saving', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  const mock = await api(page)
  await page.goto(HARNESS_URL)
  await page.locator('.environment-card').getByRole('button', { name: '编辑配置 host-one', exact: true }).click()
  const edit = page.getByRole('dialog', { name: '编辑环境：host-one' })
  const paths = edit.getByRole('textbox', { name: '全局 AGENTS.md 路径' })
  await paths.fill('123')
  await paths.press('Enter')
  await expect(paths).toHaveValue('123')
  await expect(paths).toHaveAccessibleDescription(/“123” 不是绝对路径或主目录相对路径/)
  await expect(paths).toBeFocused()
  await expect(edit.locator('.ui-tag-item').filter({ hasText: /^123$/ })).toHaveCount(0)
  await edit.getByRole('button', { name: '保存配置' }).click()
  await expect(edit.getByRole('alert')).toContainText('不是绝对路径或主目录相对路径')
  await expect(paths).toHaveAttribute('aria-invalid', 'true')
  await expect(paths).toBeFocused()
  expect(mock.updateBodies).toHaveLength(0)
  await paths.fill('/etc/kk/AGENTS.md')
  await expect(edit.getByRole('alert')).toHaveCount(0)
  await edit.getByRole('button', { name: '保存配置' }).click()
  await expect(edit).toHaveCount(0)
  expect(mock.updateBodies).toHaveLength(1)
  expect(mock.updateBodies[0]!.daemonConfig).toMatchObject({ builtinAgentsMdPaths: ['~/.agents/AGENTS.md', '/etc/kk/AGENTS.md'] })
})

for (const width of [1440, 390, 320]) {
  test(`edits the only card config, saves CAS, then copies install and uninstall commands at ${width}px`, async ({
    page,
  }, testInfo) => {
    await page.setViewportSize({ width, height: 900 })
    const mock = await api(page)
    await page.goto(HARNESS_URL)
    await expect(manageButton(page, 'host-one')).toBeVisible({ timeout: 15000 })
    const card = page.locator('.environment-card')
    await expect(card.locator('.resource-card-actions button')).toHaveText(['安装 / 覆盖', '管理', '编辑配置', '删除环境'])
    await expect(card.getByText('Daemon 版本', { exact: true })).toBeVisible()
    await expect(card).not.toContainText('已应用')
    await page.screenshot({ path: testInfo.outputPath(`cards-${width}.png`), fullPage: true })
    await expectNoHorizontalOverflow(page, width)

    const manage = await openManage(page, 'host-one')
    // 弹窗动作按原文案顺序平铺，不带卡片上的 aria 名称后缀。
    await expect(manage.locator('.environment-management-actions button')).toHaveText([
      '更新 Daemon',
      '卸载',
    ])
    await expect(manage.locator('.env-mgmt-section')).toHaveCount(5)
    await page.screenshot({ path: testInfo.outputPath(`manage-${width}.png`), fullPage: true })
    const manageBox = await manage.boundingBox()
    expect(manageBox!.x).toBeGreaterThanOrEqual(0)
    expect(manageBox!.x + manageBox!.width).toBeLessThanOrEqual(width)

    await manage.getByRole('button', { name: '关闭', exact: true }).last().click()
    await card.getByRole('button', { name: '编辑配置 host-one', exact: true }).click()
    await expect(manage).toHaveCount(0)
    const edit = page.getByRole('dialog', { name: '编辑环境：host-one' })
    await expect(edit.getByRole('textbox', { name: 'Studio 地址' })).toHaveCount(0)
    await expect(edit.getByRole('textbox', { name: '环境名称' })).toBeDisabled()
    await expect(edit.getByRole('textbox', { name: '备注' })).toHaveValue('saved note')
    await expect(edit.getByRole('textbox', { name: 'Daemon 代理' })).toHaveValue('')
    await expect(edit.getByRole('checkbox', { name: '仅使用中继' })).not.toBeChecked()
    const lsp = edit.getByRole('group', { name: 'LSP 服务器 ts', exact: true })
    const lspEnabled = lsp.getByRole('switch', { name: '启用 ts' })
    await expect(lspEnabled).toBeChecked()
    await lspEnabled.click()
    await expect(lspEnabled).not.toBeChecked()
    await expect(lsp.getByRole('textbox', { name: '启动命令' })).toBeEnabled()
    await lspEnabled.click()
    await expect(lsp.getByRole('textbox', { name: '启动命令' })).toHaveValue(/ts-server/)
    await expect(lsp.getByText('.ts', { exact: true })).toBeVisible()
    await expect(edit.getByRole('button', { name: /帮助：Daemon 代理/ })).toBeVisible()
    await edit.getByRole('button', { name: /帮助：Daemon 代理/ }).focus()
    await expect(page.getByText(/留空表示直连/).first()).toBeVisible()

    await edit.getByRole('textbox', { name: '备注' }).fill("draft 汉字 '$`")
    await edit
      .getByRole('textbox', { name: 'Daemon 代理' })
      .fill('http://127.0.0.1:7890')
    const longAgentsPath = `~/rules/${'workspace-'.repeat(12)}AGENTS.md`
    if (width === 320) {
      const paths = edit.getByRole('textbox', { name: '全局 AGENTS.md 路径' })
      await paths.fill(longAgentsPath)
      await paths.press('Enter')
      const tag = edit.getByText(longAgentsPath, { exact: true })
      await expect(tag).toBeVisible()
      expect(await tag.evaluate((label) => label.scrollWidth)).toBeLessThanOrEqual(await tag.evaluate((label) => label.clientWidth))
    }
    await page.screenshot({ path: testInfo.outputPath(`edit-${width}.png`), fullPage: true })
    const box = await edit.boundingBox()
    expect(box!.x).toBeGreaterThanOrEqual(0)
    expect(box!.x + box!.width).toBeLessThanOrEqual(width)
    await expectNoHorizontalOverflow(page, width)

    mock.conflictNext()
    await edit.getByRole('button', { name: '保存配置' }).click()
    const conflict = page.getByRole('alertdialog', { name: '数据已发生变化' })
    await expect(conflict).toBeVisible()
    await expect(edit.getByRole('textbox', { name: '备注' })).toHaveValue("draft 汉字 '$`")
    await conflict.getByRole('button', { name: '刷新', exact: true }).click()
    await expect(conflict).toHaveCount(0)
    await expect(edit.getByRole('textbox', { name: 'Daemon 代理' })).toHaveValue(
      'http://127.0.0.1:7890',
    )
    await edit.getByRole('button', { name: '保存配置' }).click()
    await expect(edit).toHaveCount(0)
    expect(mock.updateBodies).toHaveLength(2)
    expect(mock.updateBodies[0]!.expectedVersion).toBe('7')
    expect(mock.updateBodies[1]!.expectedVersion).toBe('8')
    expect(mock.updateBodies[1]!.note).toBe("draft 汉字 '$`")
    expect(mock.updateBodies[1]!.relayOnly).toBe(false)
    expect(mock.updateBodies[1]!.daemonConfig).toEqual({
      bashExecutable: '/bin/bash',
      builtinAgentsMdPaths: width === 320 ? ['~/.agents/AGENTS.md', longAgentsPath] : ['~/.agents/AGENTS.md'],
      proxyUrl: 'http://127.0.0.1:7890',
      lsp: {
        servers: {
          ts: {
            enabled: true,
            command: ['~/ts-server', "quote'$`"],
            extensions: ['.ts'],
            rootMarkers: [],
            firstMatchMarkers: [],
            env: {},
          },
        },
      },
    })

    const beforeInstall = mock.calls.length
    await card.getByRole('button', { name: '安装 / 覆盖 host-one', exact: true }).click()
    const install = page.getByRole('dialog', { name: '安装 / 覆盖' })
    await expect(install.getByRole('status')).toContainText('等待')
    await expect(install.getByRole('textbox', { name: 'Studio 地址' })).toHaveCount(0)
    await expect(install.getByRole('textbox', { name: 'Bash 可执行文件' })).toHaveCount(0)
    await expect(install.getByRole('group', { name: '安装命令' })).toHaveCount(0)
    await install.getByRole('button', { name: '操作系统' }).click()
    await page.getByRole('option', { name: 'macOS', exact: true }).click()
    await install.getByRole('button', { name: '复制安装命令', exact: true }).click()
    const commandGroup = install.getByRole('group', { name: '安装命令' })
    const commandBlock = commandGroup.getByRole('textbox', { name: '安装命令' })
    await expect(commandBlock).toHaveAttribute('readonly', '')
    await expect(page.locator('.ui-toast[role="status"]')).toContainText('30 分钟')
    await expect(page.locator('.ui-toast[role="status"]')).toHaveCSS('opacity', '1')
    const command = await commandBlock.inputValue()
    const pageOrigin = new URL(page.url()).origin
    const installUrl = `${pageOrigin}${url(
      'GET /api/platform/environments/{environmentId}/install-script',
      { path: { environmentId: 'env-1' }, query: { os: 'macos' } },
    )}`
    expect(command).toBe(`(set -o pipefail; curl -fsSL $'${installUrl}' | KK_STUDIO_BIND_CODE=$'browser-install-code' bash)`)
    expect(command).not.toContain(token)
    await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe(command)
    await expectCommandWrap(commandBlock)
    await expectNoHorizontalOverflow(page, width)
    expect(mock.calls.slice(beforeInstall).filter(call => !call.endsWith('/events'))).toEqual([
      'POST /api/platform/environments/env-1/bind-codes',
    ])
    await page.screenshot({ path: testInfo.outputPath(`install-${width}.png`) })
    expect(await page.locator('body').innerText()).not.toContain(token)
    expect(await page.evaluate(() => JSON.stringify(localStorage))).not.toContain(token)
    await install.getByRole('button', { name: '关闭', exact: true }).last().click()

    const before = mock.calls.length
    await pickManageAction(page, 'host-one', '卸载')
    const uninstall = page.getByRole('dialog', { name: '卸载环境' })
    await expect(uninstall).toContainText('Studio 中的环境卡片不会删除')
    await uninstall.getByRole('button', { name: '操作系统' }).click()
    await page.getByRole('option', { name: 'Windows', exact: true }).click()
    await uninstall.getByRole('button', { name: '复制卸载命令' }).click()
    await expect(page.locator('.ui-toast[role="status"]')).toContainText('卸载命令已复制')
    const uninstallCommand = await page.evaluate(() => navigator.clipboard.readText())
    const uninstallUrl = `${pageOrigin}${url(
      'GET /api/platform/environments/{environmentId}/uninstall-script',
      { path: { environmentId: 'env-1' }, query: { os: 'windows' } },
    )}`
    expect(uninstallCommand).toContain(uninstallUrl)
    expect(uninstallCommand).not.toContain(token)
    expect(mock.calls.slice(before).filter(call => !call.endsWith('/events'))).toEqual([])
    await page.screenshot({ path: testInfo.outputPath(`uninstall-${width}.png`), fullPage: true })
  })
}

for (const width of [1280, 390]) {
  test(`creates a full card config and then copies the install command at ${width}px`, async ({
    page,
  }, testInfo) => {
    await page.setViewportSize({ width, height: 900 })
    const mock = await api(page)
    await page.goto(HARNESS_URL)
    await page.getByRole('button', { name: '新建环境', exact: true }).click()
    const create = page.getByRole('dialog', { name: '新建环境' })
    await expect(create.getByRole('textbox', { name: 'Studio 地址' })).toHaveCount(0)
    await create.getByRole('textbox', { name: /环境名称/ }).fill(`fresh-${width}`)
    await create.getByRole('textbox', { name: '备注' }).fill('我的工作站')
    await create.getByRole('textbox', { name: 'Daemon 代理' }).fill('')
    await page.screenshot({ path: testInfo.outputPath(`create-${width}.png`), fullPage: true })
    await create.getByRole('button', { name: '创建', exact: true }).click()

    await expect(create).toHaveCount(0)
    expect(mock.createBodies).toHaveLength(1)
    expect(mock.createBodies[0]).toEqual({
      name: `fresh-${width}`,
      note: '我的工作站',
      daemonConfig: {
        bashExecutable: null,
        builtinAgentsMdPaths: ['~/.agents/AGENTS.md'],
        lsp: null,
        proxyUrl: null,
      },
    })
    const install = page.getByRole('dialog', { name: '安装 / 覆盖' })
    await expect(install).toBeVisible()
    await expect(install.getByRole('button', { name: '复制安装命令' })).toBeEnabled()
    await expect(install).not.toContainText(token)
    await install.getByRole('button', { name: '操作系统' }).click()
    await page.getByRole('option', { name: 'Linux', exact: true }).click()
    await install.getByRole('button', { name: '复制安装命令' }).click()
    await expect(page.locator('.ui-toast[role="status"]')).toContainText('安装命令已复制')
    expect(await page.evaluate(() => navigator.clipboard.readText())).toContain(
      '/api/platform/environments/env-new/install-script?os=linux',
    )
    expect(await page.locator('body').innerText()).not.toContain(token)
    expect(await page.evaluate(() => JSON.stringify(localStorage))).not.toContain(token)
    await install.getByRole('button', { name: '关闭', exact: true }).last().click()

    // 从未安装过的离线卡片保留安装快捷入口，管理入口仍然存在；删除/轮换等危险动作只在弹窗里。
    const card = page.locator('.environment-card')
    await expect(manageButton(page, `fresh-${width}`)).toBeVisible()
    await expect(
      page.getByRole('button', { name: `安装 / 覆盖 fresh-${width}`, exact: true }),
    ).toBeVisible()
    await expect(card.getByRole('button', { name: /重新生成 Token|卸载/ })).toHaveCount(0)
    await expectNoHorizontalOverflow(page, width)
  })
}

test('a failed automatic copy leaves the Windows command available for keyboard copying', async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 320, height: 844 })
  const mock = await api(page)
  await page.addInitScript(() => {
    const clipboard = navigator.clipboard
    const writeText = clipboard.writeText.bind(clipboard)
    let firstCopy = true
    clipboard.writeText = async (text) => {
      if (firstCopy) {
        firstCopy = false
        throw new DOMException('Clipboard access denied', 'NotAllowedError')
      }
      await writeText(text)
    }
    document.execCommand = () => false
  })
  await page.goto(`${HARNESS_URL}?locale=en-US`)
  await page.getByRole('button', { name: 'Install / Overwrite host-one', exact: true }).click()
  const install = page.getByRole('dialog', { name: 'Install / Overwrite' })
  const os = install.getByRole('button', { name: 'Operating system' })
  await os.click()
  await page.getByRole('option', { name: 'Windows', exact: true }).click()
  await install.getByRole('button', { name: 'Copy install command', exact: true }).click()
  const commandGroup = install.getByRole('group', { name: 'Install command' })
  const commandBlock = commandGroup.getByRole('textbox', { name: 'Install command' })
  await expect(install.getByRole('alert')).toHaveText('Use the copy button next to the command.')
  await expectCommandWrap(commandBlock)
  await expectNoHorizontalOverflow(page, 320)
  const command = await commandBlock.inputValue()
  expect(command).toContain("$env:KK_STUDIO_BIND_CODE='browser-install-code'")
  expect(command).toContain('/api/platform/environments/env-1/install-script?os=windows')
  await page.screenshot({ path: testInfo.outputPath('install-windows-copy-fallback-320.png') })
  await os.focus()
  await page.keyboard.press('Tab')
  await expect(commandBlock).toBeFocused()
  await page.keyboard.press('Tab')
  await expect(commandGroup.getByRole('button', { name: 'Copy command' })).toBeFocused()
  await page.keyboard.press('Enter')
  await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe(command)
  expect(mock.calls.filter(call => call === 'POST /api/platform/environments/env-1/bind-codes')).toHaveLength(1)
})

test('shows known capability gaps, treats empty manifests as unknown, and offers the confirmed upgrade', async ({
  page,
}, testInfo) => {
  const known = testEnvironment({
    id: 'env-capability',
    name: 'capability-box',
    status: 'READY',
    ready: true,
    capabilities: [
      { name: 'ide', enabled: true },
      { name: 'file', enabled: false },
      { name: 'exec', enabled: true },
      { name: 'local-agent', enabled: false },
    ],
  })
  const unknown = testEnvironment({
    id: 'env-unknown',
    name: 'unknown-box',
    status: 'READY',
    ready: true,
    capabilities: [],
  })
  await page.route('**/api/platform/environments**', async route => {
    const pathname = new URL(route.request().url()).pathname
    if (pathname.endsWith('/events')) return route.fulfill({ json: [] })
    if (pathname.endsWith('/runtime')) return route.fulfill({ json: testRuntimeStatus() })
    if (pathname.endsWith('/skills')) return route.fulfill({ json: { items: [] } })
    if (pathname.endsWith('/local-runtimes')) return route.fulfill({ json: [] })
    if (pathname.endsWith('/env-capability')) return route.fulfill({ json: known })
    if (pathname.endsWith('/env-unknown')) return route.fulfill({ json: unknown })
    return route.fulfill({ json: [known, unknown] })
  })

  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto(`${HARNESS_URL}?locale=zh-CN`)
  const card = page.locator('.environment-card').filter({ hasText: 'capability-box' })
  const unknownCard = page.locator('.environment-card').filter({ hasText: 'unknown-box' })
  await expect(card).toBeVisible({ timeout: 15000 })
  const capabilities = card.getByRole('group', { name: '能力支持' })
  await expect(capabilities.locator('.environment-capability')).toHaveText([
    'IDE可用', '附件需升级', '工具可用', '本地 Agent需升级',
  ])
  await expect(unknownCard.getByRole('group', { name: '能力支持' }).locator('.environment-capability')).toHaveText([
    'IDE未知', '附件未知', '工具未知', '本地 Agent未知',
  ])
  await page.screenshot({ path: testInfo.outputPath('environment-capabilities-card-1440x900.png') })

  await capabilities.getByRole('button', { name: '更新 Daemon' }).click()
  const confirmation = page.getByRole('alertdialog', { name: '更新 Daemon' })
  await expect(confirmation).toContainText('capability-box')
  await expect(confirmation.getByRole('button', { name: '更新 Daemon' })).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(confirmation).toHaveCount(0)

  const hostDialog = await openManage(page, 'capability-box')
  const hostSection = hostDialog.locator('.env-mgmt-section[aria-label="宿主信息"]')
  await expect(hostSection.locator('.env-host-capability')).toHaveText([
    'IDE可用', '附件需升级', '工具可用', '本地 Agent需升级',
  ])
  await page.screenshot({ path: testInfo.outputPath('environment-capabilities-host-1440x900.png') })
  await expectNoHorizontalOverflow(page, 1440)
  await hostDialog.getByRole('button', { name: '关闭', description: '关闭' }).click()

  await page.setViewportSize({ width: 390, height: 844 })
  await expectNoHorizontalOverflow(page, 390)
  await page.screenshot({ path: testInfo.outputPath('environment-capabilities-card-390x844.png') })
  const narrowHostDialog = await openManage(page, 'capability-box')
  const narrowHostSection = narrowHostDialog.locator('.env-mgmt-section[aria-label="宿主信息"]')
  await expect(narrowHostSection.locator('.env-host-capability')).toHaveText([
    'IDE可用', '附件需升级', '工具可用', '本地 Agent需升级',
  ])
  const modalBounds = await narrowHostDialog.boundingBox()
  expect(modalBounds!.x).toBeGreaterThanOrEqual(0)
  expect(modalBounds!.x + modalBounds!.width).toBeLessThanOrEqual(390)
  await page.screenshot({ path: testInfo.outputPath('environment-capabilities-host-390x844.png') })
  await narrowHostDialog.getByRole('button', { name: '关闭', description: '关闭' }).click()

  await page.goto(`${HARNESS_URL}?locale=en-US`)
  const englishCard = page.locator('.environment-card').filter({ hasText: 'capability-box' })
  const englishCapabilities = englishCard.getByRole('group', { name: 'Capabilities' })
  await expect(englishCapabilities.locator('.environment-capability')).toHaveText([
    'IDEAvailable', 'AttachmentsUpgrade required', 'ToolsAvailable', 'Local AgentUpgrade required',
  ])
  await expect(page.locator('.environment-card').filter({ hasText: 'unknown-box' })
    .getByRole('group', { name: 'Capabilities' }).locator('.environment-capability')).toHaveText([
    'IDEUnknown', 'AttachmentsUnknown', 'ToolsUnknown', 'Local AgentUnknown',
  ])
})

test('shows event history and config details directly in management', async ({
  page,
}, testInfo) => {
  await page.setViewportSize({ width: 1280, height: 900 })
  const history = [
    { occurredAt: Date.parse('2026-07-20T00:00:00.000Z'), level: 'WARN', type: 'DISCONNECTED', message: 'daemon connection lost' },
    { occurredAt: Date.parse('2026-07-20T00:01:00.000Z'), level: 'INFO', type: 'READY', message: 'environment ready' },
  ]
  const card = testEnvironment({
    id: 'env-1',
    name: 'recovered-box',
    version: '3',
    status: 'READY',
    ready: true,
    lastSeenAt: 1784505660000,
    capabilities: [
      { name: 'ide', enabled: true },
      { name: 'file', enabled: true },
      { name: 'exec', enabled: true },
      { name: 'local-agent', enabled: false },
    ],
  })
  const runtime = testRuntimeStatus({
    revision: '3',
    configuration: { appliedVersion: '3', proxyUrl: null, error: null },
  })
  const calls: string[] = []
  await page.route('**/api/platform/environments**', async route => {
    const path = new URL(route.request().url()).pathname
    calls.push(`${route.request().method()} ${path}`)
    if (path.endsWith('/events')) return route.fulfill({ json: history })
    if (path.endsWith('/runtime')) return route.fulfill({ json: runtime })
    if (path.endsWith('/skills')) return route.fulfill({ json: { items: [] } })
    if (path.endsWith('/local-runtimes')) return route.fulfill({ json: [] })
    if (path.endsWith('/env-1')) return route.fulfill({ json: card })
    return route.fulfill({ json: [card] })
  })

  await page.goto(HARNESS_URL)
  const cardLocator = page.locator('.environment-card')
  await expect(cardLocator).toBeVisible({ timeout: 15000 })
  // 卡片状态按名称为主：徽标写「就绪」，不写 READY。
  await expect(cardLocator.locator('.resource-card-badge .ui-badge'))
    .toHaveText(environmentPageCopy['zh-CN'].ready)
  await expect(cardLocator.getByText('Daemon 版本', { exact: true })).toBeVisible()
  await expect(cardLocator.getByText('1.2.3', { exact: true })).toBeVisible()
  await expect(cardLocator.getByText('无进行中的更新', { exact: true })).toBeVisible()
  // 配置态与事件历史都离开卡片：卡片不冒充已应用，也不展示历史。
  await expect(cardLocator.getByText('已应用', { exact: true })).toHaveCount(0)
  await expect(cardLocator.getByText('直连', { exact: true })).toHaveCount(0)
  await expect(cardLocator).not.toContainText('daemon connection lost')
  expect(calls.filter(call => call.endsWith('/events'))).toHaveLength(0)
  await page.screenshot({ path: testInfo.outputPath('card-config-status.png'), fullPage: true })

  const modal = await openManage(page, 'recovered-box')
  const hostSection = modal.locator('.env-mgmt-section[aria-label="宿主信息"]')
  await expect(hostSection).toBeVisible()
  // Host diagnostics displays localized enabled and upgrade-required states.
  const capabilityKeys = hostSection.locator('.env-host-capability')
  await expect(capabilityKeys).toHaveText([
    'IDE可用', '附件可用', '工具可用', '本地 Agent需升级',
  ])
  const capabilityLayout = await hostSection.locator('.env-host-capabilities').evaluate(element => ({
    display: getComputedStyle(element).display,
    flexWrap: getComputedStyle(element).flexWrap,
    keyWhiteSpace: [...element.querySelectorAll('.env-host-capability')]
      .map(key => getComputedStyle(key).whiteSpace),
  }))
  expect(capabilityLayout).toEqual({
    display: 'flex',
    flexWrap: 'wrap',
    keyWhiteSpace: ['nowrap', 'nowrap', 'nowrap', 'nowrap'],
  })
  const configSection = modal.locator('.env-mgmt-section[aria-label="配置"]')
  await expect(configSection.getByText('已应用', { exact: true })).toBeVisible()
  const configCells = configSection.locator('.env-host-meta-card')
  await expect(configCells.filter({ hasText: '已应用版本' }).locator('.val')).toHaveText('3')
  await expect(configCells.filter({ hasText: 'Daemon 代理' }).locator('.val')).toHaveText('直连')
  const events = modal.locator('.env-mgmt-section[aria-label="事件记录"]')
  await expect(events.getByText('Daemon 连接已断开。')).toBeVisible()
  await expect(events.getByText('环境已就绪。')).toBeVisible()
  // 事件按发生时间倒序呈现，最新一条在前；级别与类型用本地化名称承载，协议码只在 title。
  const eventItems = events.locator('.env-event-item')
  await expect(eventItems.locator('.env-event-type')).toHaveText(['已就绪', '已断开'])
  await expect(eventItems.locator('.env-event-level')).toHaveText(['信息', '警告'])
  expect(
    await eventItems.locator('.env-event-type').evaluateAll(nodes =>
      nodes.map(node => node.getAttribute('title')),
    ),
  ).toEqual(['READY', 'DISCONNECTED'])
  expect(
    await eventItems.locator('.env-event-level').evaluateAll(nodes =>
      nodes.map(node => node.getAttribute('title')),
    ),
  ).toEqual(['INFO', 'WARN'])
  // 事件正文不残留协议码：服务端消息只作为本地化名称下的次要说明。
  await expect(events).not.toContainText('READY')
  await expect(events).not.toContainText('DISCONNECTED')
  expect(calls.filter(call => call.endsWith('/events'))).toHaveLength(1)
  await page.screenshot({ path: testInfo.outputPath('management-diagnostics.png'), fullPage: true })
  await expectNoHorizontalOverflow(page, 1280)

  // 展开后的诊断在窄屏重排为单列，弹窗仍不越出视口。
  await page.setViewportSize({ width: 390, height: 900 })
  await expectNoHorizontalOverflow(page, 390)
  const narrowBox = await modal.boundingBox()
  expect(narrowBox!.x).toBeGreaterThanOrEqual(0)
  expect(narrowBox!.x + narrowBox!.width).toBeLessThanOrEqual(390)
  await expect(configCells.filter({ hasText: 'Daemon 代理' }).locator('.val')).toHaveText('直连')
  await page.screenshot({ path: testInfo.outputPath('management-diagnostics-390.png'), fullPage: true })

})

test('guides online environment deletion to uninstall first and deletes offline environments directly', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 900 })
  const onlineCard = testEnvironment({
    id: 'env-online',
    name: 'online-box',
    version: '3',
    status: 'READY',
    ready: true,
  })
  const offlineCard = testEnvironment({
    id: 'env-danger',
    name: 'danger-box',
    version: '4',
    status: 'OFFLINE',
    ready: false,
  })
  let offlineDeleted = false
  const runtime = testRuntimeStatus({ revision: '3' })
  const deletes: string[] = []
  await page.route('**/api/platform/environments**', async route => {
    const request = route.request()
    const pathAndQuery = new URL(request.url())
    const path = pathAndQuery.pathname
    if (request.method() === 'DELETE') {
      deletes.push(`${path}?${pathAndQuery.searchParams.toString()}`)
      offlineDeleted = true
      return route.fulfill({ status: 204, body: '' })
    }
    if (path.endsWith('/runtime')) return route.fulfill({ json: runtime })
    if (path.endsWith('/events')) return route.fulfill({ json: [] })
    if (path.endsWith('/env-online')) return route.fulfill({ json: onlineCard })
    if (path.endsWith('/env-danger')) return route.fulfill({ json: offlineCard })
    return route.fulfill({ json: offlineDeleted ? [onlineCard] : [onlineCard, offlineCard] })
  })

  await page.goto(HARNESS_URL)
  await expect(page.locator('.environment-card')).toHaveCount(2, { timeout: 15000 })

  // 在线环境先引导去宿主机卸载，不直接发起 DELETE。
  await page.getByRole('button', { name: '删除环境 online-box', exact: true }).click()
  const guide = page.getByRole('alertdialog', { name: '删除环境' })
  await expect(guide.getByText(/当前在线/)).toBeVisible()
  await guide.getByRole('button', { name: '卸载', exact: true }).click()
  const uninstall = page.getByRole('dialog', { name: '卸载环境' })
  await expect(uninstall).toBeVisible()
  expect(deletes).toEqual([])
  await uninstall.getByRole('button', { name: '关闭', exact: true }).first().click()
  await expect(uninstall).toHaveCount(0)

  // 离线环境经二次确认后直接删除。
  await page.getByRole('button', { name: '删除环境 danger-box', exact: true }).click()
  const remove = page.getByRole('alertdialog', { name: '删除环境' })
  await expect(remove.getByText(/确认删除环境「danger-box」/)).toBeVisible()
  await expect(remove.getByRole('button', { name: '取消', exact: true })).toBeVisible()
  await remove.getByRole('button', { name: '删除环境' }).click()
  await expect(remove).toHaveCount(0)
  await expect(page.locator('.environment-card')).toHaveCount(1)
  expect(deletes).toEqual(['/api/platform/environments/env-danger?expectedVersion=4'])
})

test('an initial list failure offers an in-place retry instead of a stale-data notice', async ({
  page,
}, testInfo) => {
  await page.setViewportSize({ width: 1280, height: 900 })
  const card = testEnvironment({ id: 'env-1', name: 'first-load', status: 'OFFLINE', ready: false })
  let listCalls = 0
  await page.route('**/api/platform/environments**', async route => {
    const path = new URL(route.request().url()).pathname
    if (path.endsWith('/env-1')) return route.fulfill({ json: card })
    listCalls += 1
    if (listCalls === 1) {
      return route.fulfill({
        status: 500,
        contentType: 'application/problem+json',
        json: { type: 'about:blank', status: 500, code: 'internal_error', title: 'boom' },
      })
    }
    return route.fulfill({ json: [card] })
  })

  await page.goto(HARNESS_URL)
  const failure = page.locator('.environment-feedback')
  await expect(failure).toBeVisible({ timeout: 15000 })
  await expect(failure.getByRole('status')).toHaveText('加载环境失败')
  await expect(failure).toHaveCSS('color', await tokenColor(page, '--fg-muted'))
  const icon = failure.locator('svg')
  await expect(icon).toBeVisible()
  expect(await icon.evaluate(element => element.getBoundingClientRect().width)).toBe(16)
  // 首次加载失败没有可保留的缓存，因此不出现「显示上次数据」的刷新反馈。
  await expect(page.locator('.environment-refresh-slot').getByText(/显示上次数据/)).toHaveCount(0)
  await expect(page.locator('.environment-card')).toHaveCount(0)
  const retry = failure.getByRole('button', { name: '重试', exact: true })
  await expect(retry).toBeEnabled()
  await page.screenshot({ path: testInfo.outputPath('list-initial-failure.png'), fullPage: true })
  await expectNoHorizontalOverflow(page, 1280)

  await retry.click()
  await expect(page.locator('.environment-feedback')).toHaveCount(0)
  await expect(page.locator('.environment-card')).toBeVisible()
  await expect(manageButton(page, 'first-load')).toBeVisible()
  expect(listCalls).toBe(2)
})

for (const width of [1280, 390]) {
  test(`a failed refresh keeps the cached cards and explains itself in the toolbar at ${width}px`, async ({
    page,
  }, testInfo) => {
    await page.setViewportSize({ width, height: 900 })
    // 卡片状态截止点触发一次权威回读；这次回读失败，缓存数据必须保留。
    const card = testEnvironment({
      id: 'env-1',
      name: 'cached-box',
      version: '2',
      status: 'READY',
      ready: true,
      daemonVersion: '0.3.0',
      statusExpiresAt: Date.now() + 400,
    })
    const runtime = testRuntimeStatus({ revision: '2', daemonVersion: '0.3.0' })
    let listCalls = 0
    await page.route('**/api/platform/environments**', async route => {
      const path = new URL(route.request().url()).pathname
      if (path.endsWith('/runtime')) return route.fulfill({ json: runtime })
      if (path !== '/api/platform/environments') {
        return route.fulfill({ status: 404, json: { code: 'not_found' } })
      }
      listCalls += 1
      if (listCalls === 2) {
        return route.fulfill({
          status: 500,
          contentType: 'application/problem+json',
          json: { type: 'about:blank', status: 500, code: 'internal_error', title: 'boom' },
        })
      }
      return route.fulfill({ json: [card] })
    })

    await page.goto(HARNESS_URL)
    const cards = page.locator('.environment-card')
    await expect(cards).toBeVisible({ timeout: 15000 })
    await expect(cards.locator('.resource-card-badge .ui-badge'))
      .toHaveText(environmentPageCopy['zh-CN'].ready)

    const wide = page.locator('.environment-refresh-wide')
    const narrow = page.locator('.environment-refresh-narrow')
    if (width > 900) {
      await expect(wide).toBeVisible({ timeout: 15000 })
      await expect(wide).toContainText('刷新失败 · 显示上次数据')
      await expect(narrow).toBeHidden()
      // 失败提示只是工具栏状态，不遮挡也不替换缓存卡片。
      await expect(cards).toHaveCount(1)
      await expect(cards.getByText('Daemon 版本', { exact: true })).toBeVisible()
      await page.screenshot({ path: testInfo.outputPath(`refresh-failed-${width}.png`), fullPage: true })
      await expectNoHorizontalOverflow(page, width)
      await wide.getByRole('button', { name: '重试', exact: true }).click()
    } else {
      await expect(narrow).toBeVisible({ timeout: 15000 })
      await expect(narrow.locator('summary')).toHaveText('刷新失败')
      await expect(wide).toBeHidden()
      await expect(cards).toHaveCount(1)
      await page.screenshot({ path: testInfo.outputPath(`refresh-failed-${width}.png`), fullPage: true })
      await expectNoHorizontalOverflow(page, width)
      await narrow.locator('summary').click()
      const details = page.locator('.environment-refresh-details')
      await expect(details).toBeVisible()
      await expect(details).toContainText('刷新失败 · 显示上次数据')
      const detailsBox = await details.boundingBox()
      expect(detailsBox!.x).toBeGreaterThanOrEqual(0)
      expect(detailsBox!.x + detailsBox!.width).toBeLessThanOrEqual(width)
      await expectNoHorizontalOverflow(page, width)
      await page.screenshot({ path: testInfo.outputPath(`refresh-failed-details-${width}.png`), fullPage: true })
      await details.getByRole('button', { name: '重试', exact: true }).click()
    }

    await expect(wide).toHaveCount(0)
    await expect(narrow).toHaveCount(0)
    await expect(cards).toHaveCount(1)
    expect(listCalls).toBe(3)
  })
}

test('one failed runtime read masks only that card and stops presenting its cached live snapshot', async ({
  page,
}, testInfo) => {
  await page.setViewportSize({ width: 1280, height: 900 })
  const alpha = testEnvironment({
    id: 'env-alpha',
    name: 'alpha-box',
    version: '5',
    status: 'READY',
    ready: true,
    daemonVersion: '9.9.9',
  })
  const beta = testEnvironment({
    id: 'env-beta',
    name: 'beta-box',
    version: '4',
    status: 'READY',
    ready: true,
    daemonVersion: '0.9.0',
  })
  const alphaRuntime = testRuntimeStatus({
    revision: '5',
    daemonVersion: '9.9.9',
    configuration: { appliedVersion: '5', proxyUrl: null, error: null },
  })
  const betaRuntime = testRuntimeStatus({
    revision: '4',
    daemonVersion: '3.3.3',
    configuration: { appliedVersion: '4', proxyUrl: null, error: null },
  })
  let betaRuntimeFails = false
  const runtimeCalls: string[] = []
  await page.route('**/api/platform/environments**', async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    if (path.endsWith('/events')) return route.fulfill({ json: [] })
    if (path.endsWith('/runtime')) {
      runtimeCalls.push(path)
      if (path.includes('env-beta') && betaRuntimeFails) {
        return route.fulfill({
          status: 500,
          contentType: 'application/problem+json',
          json: { type: 'about:blank', status: 500, code: 'internal_error', title: 'boom' },
        })
      }
      return route.fulfill({ json: path.includes('env-beta') ? betaRuntime : alphaRuntime })
    }
    if (path.endsWith('/skills')) return route.fulfill({ json: { items: [] } })
    if (path.endsWith('/local-runtimes')) return route.fulfill({ json: [] })
    return route.fulfill({ json: [alpha, beta] })
  })

  await page.goto(HARNESS_URL)
  const cards = page.locator('.environment-card')
  await expect(cards).toHaveCount(2, { timeout: 15000 })
  const alphaCard = cards.filter({ hasText: 'alpha-box' })
  const betaCard = cards.filter({ hasText: 'beta-box' })
  // 卡片只给版本与更新状态；已应用的配置结论属于诊断详情。
  await expect(alphaCard.getByText('Daemon 版本', { exact: true })).toBeVisible()
  await expect(alphaCard.getByText('9.9.9', { exact: true })).toBeVisible()
  await expect(alphaCard.getByText('无进行中的更新', { exact: true })).toBeVisible()
  await expect(betaCard.getByText('Daemon 版本', { exact: true })).toBeVisible()
  await expect(betaCard.getByText('3.3.3', { exact: true })).toBeVisible()
  await expect(betaCard.getByText('无进行中的更新', { exact: true })).toBeVisible()
  await expect(cards.getByText('已应用', { exact: true })).toHaveCount(0)
  await page.screenshot({ path: testInfo.outputPath('runtime-isolated-live.png'), fullPage: true })

  // 诊断详情里的配置摘要读到同一份运行快照。
  const modal = await openManage(page, 'beta-box')
  const configSection = modal.locator('.env-mgmt-section[aria-label="配置"]')
  await expect(configSection.getByText('已应用', { exact: true })).toBeVisible()
  const betaCells = modal.locator('.env-host-meta-card')
  await expect(betaCells.filter({ hasText: '已应用版本' }).locator('.val')).toHaveText('4')
  await expect(betaCells.filter({ hasText: 'Daemon 代理' }).locator('.val')).toHaveText('直连')
  await page.screenshot({ path: testInfo.outputPath('runtime-isolated-before.png'), fullPage: true })
  await modal.getByRole('button', { name: '关闭', exact: true }).last().click()

  betaRuntimeFails = true
  const reopened = await openManage(page, 'beta-box')
  const failedConfig = reopened.locator('.env-mgmt-section[aria-label="配置"]')
  await expect(failedConfig.getByRole('status')).toHaveText('运行状态读取失败', { timeout: 15000 })
  const failedCells = reopened.locator('.env-host-meta-card')
  await expect(failedCells.filter({ hasText: '已应用版本' }).locator('.val')).toHaveText('—')
  await expect(failedCells.filter({ hasText: 'Daemon 代理' }).locator('.val')).toHaveText('—')
  // 读不到当前快照就不能宣称已应用。
  await expect(failedConfig.getByText('已应用', { exact: true })).toHaveCount(0)
  await expect(failedConfig.getByText('未知', { exact: true })).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('runtime-isolated-after.png'), fullPage: true })
  await reopened.getByRole('button', { name: '关闭', exact: true }).last().click()

  // 缓存里的旧快照不再冒充当前状态：行名与其它卡片一致，值只剩上次上报的版本。
  await expect(betaCard.getByText('运行状态读取失败', { exact: true })).toBeVisible()
  await expect(betaCard.getByText('Daemon 版本', { exact: true })).toBeVisible()
  await expect(betaCard.locator('.resource-card-meta-value').first()).toHaveText('3.3.3')
  await expect(betaCard.getByText('已应用', { exact: true })).toHaveCount(0)
  // 另一个环境的运行快照不受影响。
  await expect(alphaCard.getByText('Daemon 版本', { exact: true })).toBeVisible()
  await expect(alphaCard.getByText('9.9.9', { exact: true })).toBeVisible()
  await expect(alphaCard.getByText('无进行中的更新', { exact: true })).toBeVisible()
  expect(runtimeCalls.filter(call => call.includes('env-beta')).length).toBeGreaterThan(0)
  await page.screenshot({ path: testInfo.outputPath('runtime-isolated-cards.png'), fullPage: true })
})

test('normal and compact portal menus flip, stay clickable, and keep native adjacent Tab order', async ({
  page,
}, testInfo) => {
  await page.setViewportSize({ width: 320, height: 240 })
  await page.goto('/browser-tests/environment-install-harness.html?controls')
  for (const label of ['Normal', 'Compact']) {
    const trigger = page.getByRole('button', { name: label, exact: true })
    for (const name of ['linux', 'macos', 'windows']) {
      await trigger.click()
      const option = page.getByRole('option', { name, exact: true })
      const box = (await page.getByRole('listbox').boundingBox())!
      expect(box.x).toBeGreaterThanOrEqual(0)
      expect(box.x + box.width).toBeLessThanOrEqual(320)
      expect(box.y).toBeGreaterThanOrEqual(0)
      expect(box.y + box.height).toBeLessThanOrEqual(240)
      await option.scrollIntoViewIfNeeded()
      expect(await option.evaluate(element => {
        const rect = element.getBoundingClientRect()
        return element.contains(document.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2))
      })).toBe(true)
      await option.click()
    }
    await trigger.click()
    await page.keyboard.press('Shift+Tab')
    await expect(page.getByRole('button', { name: label === 'Normal' ? 'Before' : 'Normal', exact: true })).toBeFocused()
    await trigger.click()
    await page.keyboard.press('Tab')
    await expect(page.getByRole('button', { name: label === 'Normal' ? 'Compact' : 'After', exact: true })).toBeFocused()
    await trigger.click()
    await page.screenshot({ path: testInfo.outputPath(`${label}-flip.png`), fullPage: true })
    await page.keyboard.press('Escape')
  }
})

test('native Tab skips closed details inputs and disabled controls around both Select modes', async ({
  page,
}) => {
  await page.setViewportSize({ width: 1280, height: 900 })
  await page.goto('/browser-tests/environment-install-harness.html?controls&tab-boundaries')
  for (const label of ['Normal', 'Compact']) {
    const trigger = page.getByRole('button', { name: label, exact: true })
    await trigger.click()
    await page.keyboard.press('Shift+Tab')
    await expect(page.getByText(label === 'Normal' ? 'Before details' : 'Between details', { exact: true })).toBeFocused()
    await expect(page.getByRole('listbox')).toHaveCount(0)
    await trigger.click()
    await page.keyboard.press('Tab')
    await expect(page.getByText(label === 'Normal' ? 'Between details' : 'After details', { exact: true })).toBeFocused()
    await expect(page.getByRole('listbox')).toHaveCount(0)
  }
  await expect(page.getByLabel('Closed before')).toBeHidden()
  await expect(page.getByLabel('Closed between')).toBeHidden()
  await expect(page.getByLabel('Closed after')).toBeHidden()
  await expect(page.getByRole('button', { name: 'Disabled between' })).toBeDisabled()
  // 维持既有 Select token 校验：普通/compact 都使用主题控件，不从系统原生菜单取色。
  expect(await tokenColor(page, '--fg-muted')).not.toBe('')
})

/**
 * 切片自查截图目录：只有显式设置 KK_SLICE_SHOTS 时才写出图片。
 * 下方状态矩阵的断言始终执行，截图只是可选产物。
 */
const sliceShotsDir = process.env.KK_SLICE_SHOTS?.trim()

test.beforeAll(() => {
  if (sliceShotsDir) {
    mkdirSync(sliceShotsDir, { recursive: true })
  }
})

async function sliceShot(page: Page, name: string): Promise<void> {
  if (!sliceShotsDir) {
    return
  }
  await page.screenshot({ path: join(sliceShotsDir, `${name}.png`), fullPage: true })
}

/** 诊断事件分区的双语文案：分区名与三种状态都取产品文案，不在用例里拼英文。 */
const diagnosticsCopy = {
  'zh-CN': {
    manage: (name: string) => `管理 ${name}`,
    dialog: (name: string) => `管理环境：${name}`,
    summary: '诊断详情',
    eventsTitle: '事件记录',
    loading: '正在读取事件记录',
    failed: '事件记录读取失败',
    empty: '暂无事件记录',
    retry: '重试',
    levels: { INFO: '信息', WARN: '警告' },
    types: {
      CONNECTING: '连接中',
      READY: '已就绪',
      DISCONNECTED: '已断开',
      UPDATE_FAILED: '更新失败',
    },
  },
  'en-US': {
    manage: (name: string) => `Manage ${name}`,
    dialog: (name: string) => `Manage Environment: ${name}`,
    summary: 'Diagnostics',
    eventsTitle: 'Events',
    loading: 'Loading events',
    failed: 'Failed to load events',
    empty: 'No events recorded',
    retry: 'Retry',
    levels: { INFO: 'Info', WARN: 'Warning' },
    types: {
      CONNECTING: 'Connecting',
      READY: 'Ready',
      DISCONNECTED: 'Disconnected',
      UPDATE_FAILED: 'Update failed',
    },
  },
} as const

for (const [locale, copy] of Object.entries(diagnosticsCopy)) {
  for (const viewport of [{ width: 1440, height: 900 }, { width: 390, height: 844 }]) {
    test(`keeps in-flight, failed and empty event reads distinct in ${locale} at ${viewport.width}px`, async ({
      page,
    }) => {
      await page.setViewportSize(viewport)
      const card = testEnvironment({
        id: 'env-1',
        name: 'diag-box',
        version: '3',
        status: 'READY',
        ready: true,
      })
      const runtime = testRuntimeStatus({ revision: '3' })
      // 事件响应由用例控制：先挂起，放行时以 HTTP 500 落定；重试后成功返回空列表。
      let eventsMode: 'hold' | 'empty' = 'hold'
      let releaseEvents: () => void = () => {}
      const eventsGate = new Promise<void>(resolve => {
        releaseEvents = resolve
      })
      let eventsCalls = 0
      await page.route('**/api/platform/environments**', async route => {
        const path = new URL(route.request().url()).pathname
        if (path.endsWith('/events')) {
          eventsCalls += 1
          if (eventsMode === 'hold') {
            await eventsGate
            return route.fulfill({
              status: 500,
              contentType: 'application/problem+json',
              json: { type: 'about:blank', status: 500, code: 'internal_error', title: 'boom' },
            })
          }
          return route.fulfill({ json: [] })
        }
        if (path.endsWith('/runtime')) return route.fulfill({ json: runtime })
        if (path.endsWith('/skills')) return route.fulfill({ json: { items: [] } })
        if (path.endsWith('/local-runtimes')) return route.fulfill({ json: [] })
        if (path.endsWith('/env-1')) return route.fulfill({ json: card })
        return route.fulfill({ json: [card] })
      })

      await page.goto(`${HARNESS_URL}?locale=${locale}`)
      const manage = page.getByRole('button', { name: copy.manage('diag-box'), exact: true })
      await expect(manage).toBeVisible({ timeout: 15000 })
      await manage.click()
      const modal = page.getByRole('dialog', { name: copy.dialog('diag-box') })
      await expect(modal).toBeVisible()
      const events = modal.locator(`.env-mgmt-section[aria-label="${copy.eventsTitle}"]`)
      await expect(events).toBeVisible()

      // 请求在途：分区给出读取中，不把「还没有结果」写成暂无事件记录。
      await expect(events.getByText(copy.loading, { exact: true })).toBeVisible()
      await expect(events.getByText(copy.empty, { exact: true })).toHaveCount(0)
      await events.getByText(copy.loading, { exact: true }).scrollIntoViewIfNeeded()
      await sliceShot(page, `environment-events-loading-${locale}-${viewport.width}`)

      // 读取以 HTTP 500 落定：同一分区就地给出失败与重试入口。
      releaseEvents()
      await expect(events.getByText(copy.failed, { exact: true })).toBeVisible({ timeout: 15000 })
      await expect(events.getByText(copy.empty, { exact: true })).toHaveCount(0)
      const retry = events.getByRole('button', { name: copy.retry, exact: true })
      await expect(retry).toBeEnabled()
      await retry.scrollIntoViewIfNeeded()
      await sliceShot(page, `environment-events-error-${locale}-${viewport.width}`)

      // 重试成功但确实没有事件：这时才是空态。
      eventsMode = 'empty'
      await retry.click()
      await expect(events.getByText(copy.empty, { exact: true })).toBeVisible({ timeout: 15000 })
      await expect(events.getByText(copy.failed, { exact: true })).toHaveCount(0)
      expect(eventsCalls).toBe(2)
      await sliceShot(page, `environment-events-empty-${locale}-${viewport.width}`)

      // 两种视口下弹窗都不越出视口，窄屏也不产生横向溢出。
      const box = await modal.boundingBox()
      expect(box!.x).toBeGreaterThanOrEqual(0)
      expect(box!.x + box!.width).toBeLessThanOrEqual(viewport.width)
      await expectNoHorizontalOverflow(page, viewport.width)
    })
  }
}

/**
 * 有数据的事件记录：级别与类型是本地化名称，服务端消息是名称下的次要说明，原样保留。
 * 服务端按发生时间正序返回，管理面反转后最新一条在前；覆盖警告与信息两种级别、三种事件类型。
 */
const populatedEvents = [
  {
    occurredAt: Date.parse('2026-07-20T00:00:00.000Z'),
    level: 'INFO',
    type: 'READY',
    message: 'environment ready',
  },
  {
    occurredAt: Date.parse('2026-07-20T00:01:00.000Z'),
    level: 'INFO',
    type: 'DISCONNECTED',
    message: 'daemon connection closed by peer',
  },
  {
    occurredAt: Date.parse('2026-07-20T00:02:00.000Z'),
    level: 'WARN',
    type: 'UPDATE_FAILED',
    message: 'daemon update failed: exit status 1',
  },
]

/** Known capabilities cover supported and unavailable states for localized diagnostics. */
const populatedCapabilities = [
  { name: 'ide', enabled: true },
  { name: 'file', enabled: true },
  { name: 'exec', enabled: false },
  { name: 'local-agent', enabled: false },
]

/** 读取每条事件的级别与类型协议码：两者只应出现在 title 提示里。 */
async function eventTitles(items: Locator): Promise<(string | null)[][]> {
  return items.evaluateAll(nodes =>
    nodes.map(node => [
      node.querySelector('.env-event-level')?.getAttribute('title') ?? null,
      node.querySelector('.env-event-type')?.getAttribute('title') ?? null,
    ]),
  )
}

/** 每个能力键必须整键渲染：只有一个行盒，且不越出所在卡片。 */
async function brokenCapabilityKeys(capabilities: Locator): Promise<string[]> {
  return capabilities.evaluate(element => {
    const available = element.getBoundingClientRect().width
    return [...element.querySelectorAll('.env-host-capability')]
      .filter(key =>
        key.getClientRects().length !== 1
        || key.getBoundingClientRect().width > available,
      )
      .map(key => key.textContent ?? '')
  })
}

for (const [locale, copy] of Object.entries(diagnosticsCopy)) {
  for (const viewport of [{ width: 1440, height: 900 }, { width: 390, height: 844 }]) {
    test(`shows populated events and localized capability states in ${locale} at ${viewport.width}px`, async ({
      page,
    }) => {
      await page.setViewportSize(viewport)
      const card = testEnvironment({
        id: 'env-1',
        name: 'diag-box',
        version: '3',
        status: 'READY',
        ready: true,
        capabilities: populatedCapabilities,
      })
      const runtime = testRuntimeStatus({ revision: '3' })
      await page.route('**/api/platform/environments**', async route => {
        const path = new URL(route.request().url()).pathname
        if (path.endsWith('/events')) return route.fulfill({ json: populatedEvents })
        if (path.endsWith('/runtime')) return route.fulfill({ json: runtime })
        if (path.endsWith('/skills')) return route.fulfill({ json: { items: [] } })
        if (path.endsWith('/local-runtimes')) return route.fulfill({ json: [] })
        if (path.endsWith('/env-1')) return route.fulfill({ json: card })
        return route.fulfill({ json: [card] })
      })

      await page.goto(`${HARNESS_URL}?locale=${locale}`)
      const manage = page.getByRole('button', { name: copy.manage('diag-box'), exact: true })
      await expect(manage).toBeVisible({ timeout: 15000 })
      await manage.click()
      const modal = page.getByRole('dialog', { name: copy.dialog('diag-box') })
      await expect(modal).toBeVisible()

      // Capability states remain localized and wrap as complete labels.
      const capabilities = modal.locator('.env-host-capabilities')
      await expect(capabilities.locator('.env-host-capability')).toHaveText(
        locale === 'zh-CN'
          ? ['IDE可用', '附件可用', '工具需升级', '本地 Agent需升级']
          : ['IDEAvailable', 'AttachmentsAvailable', 'ToolsUpgrade required', 'Local AgentUpgrade required'],
      )
      await expect(capabilities).toHaveCSS('word-break', 'normal')
      await expect(capabilities).toHaveCSS('flex-wrap', 'wrap')
      expect(await brokenCapabilityKeys(capabilities)).toEqual([])

      const events = modal.locator(`.env-mgmt-section[aria-label="${copy.eventsTitle}"]`)
      await expect(events).toBeVisible()
      await expect(events.locator('.env-mgmt-badge-count')).toHaveText('3')
      const items = events.locator('.env-event-item')
      await expect(items).toHaveCount(3)
      // 级别与类型读作产品文案，同一份名称覆盖两种级别与三种类型。
      await expect(items.locator('.env-event-level')).toHaveText([
        copy.levels.WARN,
        copy.levels.INFO,
        copy.levels.INFO,
      ])
      await expect(items.locator('.env-event-type')).toHaveText([
        copy.types.UPDATE_FAILED,
        copy.types.DISCONNECTED,
        copy.types.READY,
      ])
      expect(await eventTitles(items)).toEqual([
        ['WARN', 'UPDATE_FAILED'],
        ['INFO', 'DISCONNECTED'],
        ['INFO', 'READY'],
      ])
      // 协议码只留在 title：事件正文不出现 READY / WARN 这类内部码。
      for (const code of ['INFO', 'WARN', 'READY', 'CONNECTING', 'DISCONNECTED', 'UPDATE_FAILED']) {
        await expect(events.getByText(code, { exact: true })).toHaveCount(0)
      }
      await expect(items.locator('.env-event-message')).toHaveText(locale === 'zh-CN'
        ? ['Daemon 更新失败。', '已释放 Daemon 连接。', '环境已就绪。']
        : ['Daemon update failed.', 'Daemon connection released.', 'Environment is ready.'])

      if (sliceShotsDir) {
        await capabilities.scrollIntoViewIfNeeded()
        await sliceShot(page, `environment-capabilities-${locale}-${viewport.width}`)
        await items.last().scrollIntoViewIfNeeded()
      }
      await expectNoHorizontalOverflow(page, viewport.width)
      const box = await modal.boundingBox()
      expect(box!.x).toBeGreaterThanOrEqual(0)
      expect(box!.x + box!.width).toBeLessThanOrEqual(viewport.width)
      await sliceShot(page, `environment-events-${locale}-${viewport.width}`)
    })
  }
}

/** 卡片状态徽标：共享卡的状态槽，卡内只有这一个 Badge。 */
function statusBadge(page: Page, name: string) {
  return page.locator('.environment-card').filter({ hasText: name })
    .locator('.resource-card-badge .ui-badge')
}

for (const [locale, labels] of Object.entries(environmentPageCopy)) {
  for (const viewport of [{ width: 1440, height: 900 }, { width: 390, height: 844 }]) {
    test(`environment cards name the connection state in ${locale} at ${viewport.width}px`, async ({
      page,
    }) => {
      await page.setViewportSize(viewport)
      const lastSeenAt = 1_784_505_600_000
      const cards = [
        testEnvironment({ id: 'env-ready', name: 'ready-box', status: 'READY', ready: true, lastSeenAt }),
        testEnvironment({ id: 'env-stale', name: 'stale-box', status: 'READY', ready: false, lastSeenAt }),
        testEnvironment({ id: 'env-connecting', name: 'connecting-box', status: 'CONNECTING', ready: false, lastSeenAt }),
        testEnvironment({ id: 'env-offline', name: 'offline-box', status: 'OFFLINE', ready: false, lastSeenAt }),
        testEnvironment({ id: 'env-new', name: 'fresh-box', status: 'OFFLINE', ready: false, lastSeenAt: null }),
      ]
      await page.route('**/api/platform/environments**', async route => {
        const path = new URL(route.request().url()).pathname
        if (path.endsWith('/runtime')) return route.fulfill({ json: testRuntimeStatus() })
        return route.fulfill({ json: cards })
      })

      await page.goto(`${HARNESS_URL}?locale=${locale}`)
      await expect(page.locator('.environment-card')).toHaveCount(cards.length, { timeout: 15000 })
      await expect(statusBadge(page, 'fresh-box')).toHaveText(labels.neverConnected)
      await expect(statusBadge(page, 'ready-box')).toHaveText(labels.ready)
      await expect(statusBadge(page, 'stale-box')).toHaveText(labels.unavailable)
      await expect(statusBadge(page, 'connecting-box')).toHaveText(labels.connecting)
      await expect(statusBadge(page, 'offline-box')).toHaveText(labels.offline)
      // 内部状态码只留在诊断事件里：卡片正文不出现 READY/CONNECTING/OFFLINE/UNAVAILABLE。
      for (const code of ['READY', 'CONNECTING', 'OFFLINE', 'UNAVAILABLE']) {
        await expect(page.getByText(code, { exact: true })).toHaveCount(0)
      }

      // 版本行在兄弟卡片上共用同一标签：就绪卡（实时快照）与离线卡（未上报）不改写行名。
      const versionRows = page.locator('.environment-card .resource-card-meta-row')
        .filter({ has: page.getByText(labels.daemonVersionRow, { exact: true }) })
      await expect(versionRows).toHaveCount(cards.length)
      // 标签只按词边界换行，宽窄屏都不把单词拆开；390 下每个标签都单行。
      expect(await versionRows.locator('.resource-card-meta-label').evaluateAll((nodes) => (
        nodes.map((node) => {
          const style = getComputedStyle(node)
          return Math.round(node.getBoundingClientRect().height / Number.parseFloat(style.lineHeight))
        })
      ))).toEqual(cards.map(() => 1))
      await expectNoHorizontalOverflow(page, viewport.width)
      await sliceShot(page, `environment-cards-${locale}-${viewport.width}`)
    })

    test(`environment search shares the page heading and only filters cards in ${locale} at ${viewport.width}px`, async ({
      page,
    }) => {
      await page.setViewportSize(viewport)
      const alpha = testEnvironment({
        id: 'env-alpha', name: 'alpha-box', version: '2', daemonVersion: '2.0.0',
        // 状态截止点会触发一次权威回读，这次回读失败：缓存卡片、搜索与反馈都必须保留。
        statusExpiresAt: Date.now() + 600,
      })
      const beta = testEnvironment({ id: 'env-beta', name: 'beta-box', daemonVersion: '1.0.0' })
      const runtime = testRuntimeStatus({ revision: '2', daemonVersion: '2.0.0' })
      let listCalls = 0
      await page.route('**/api/platform/environments**', async route => {
        const path = new URL(route.request().url()).pathname
        if (path.endsWith('/runtime')) return route.fulfill({ json: runtime })
        if (path.endsWith('/events')) return route.fulfill({ json: [] })
        if (path.endsWith('/skills')) return route.fulfill({ json: { items: [] } })
        if (path.endsWith('/local-runtimes')) return route.fulfill({ json: [] })
        if (path === '/api/platform/environments/env-alpha') return route.fulfill({ json: alpha })
        if (path === '/api/platform/environments/env-beta') return route.fulfill({ json: beta })
        if (path !== '/api/platform/environments') {
          return route.fulfill({ status: 404, json: { code: 'not_found' } })
        }
        listCalls += 1
        if (listCalls === 2) {
          return route.fulfill({
            status: 500,
            contentType: 'application/problem+json',
            json: { type: 'about:blank', status: 500, code: 'internal_error', title: 'boom' },
          })
        }
        return route.fulfill({ json: [beta, alpha] })
      })

      await page.goto(`${HARNESS_URL}?locale=${locale}`)
      const cards = page.locator('.environment-card')
      await expect(cards).toHaveCount(2, { timeout: 15000 })

      // Search and creation share the page heading; filtering doesn't replace either action.
      const header = page.locator('.page-heading')
      await expect(header.getByRole('heading', { level: 1 })).toBeVisible()
      await expect(header.getByRole('button', { name: labels.create, exact: true })).toBeVisible()
      const toolbarBox = (await header.boundingBox())!
      const search = header.getByRole('textbox', { name: labels.searchLabel })
      await expect(search).toBeVisible()
      await expect(search).toHaveAttribute('aria-label', labels.searchLabel)
      await expect(search).toHaveAttribute('placeholder', labels.searchPlaceholder)
      // 占位文案完整放进搜索框：宽屏是固定宽度的页级搜索框，英文提示最容易在这里溢出。
      await expectPlaceholderFits(search)
      const searchBox = (await search.boundingBox())!
      expect(searchBox.x).toBeGreaterThanOrEqual(toolbarBox.x - 1)
      expect(searchBox.x + searchBox.width).toBeLessThanOrEqual(toolbarBox.x + toolbarBox.width + 1)

      // 只过滤卡片：名称匹配留下目标卡，另一张离开网格。
      await search.fill('alpha')
      await expect(cards).toHaveCount(1)
      await expect(cards.first()).toContainText('alpha-box')

      // 管理弹窗绑定完整列表：弹窗打开后过滤条件变化不会让它的目标卡失效。
      await page.getByRole('button', { name: labels.manage('alpha-box'), exact: true }).click()
      const dialog = page.getByRole('dialog', { name: labels.manageDialog('alpha-box') })
      await expect(dialog).toBeVisible()
      await search.fill('beta')
      await expect(cards).toHaveCount(1)
      await expect(cards.first()).toContainText('beta-box')
      await expect(dialog).toBeVisible()
      await dialog.getByRole('button', { name: labels.close, exact: true }).last().click()
      await expect(dialog).toHaveCount(0)

      // 无匹配是搜索空态，不是加载失败；页头仍可新建。
      await search.fill('no-such-environment')
      await expect(cards).toHaveCount(0)
      await expect(page.locator('.state-block')).toHaveText(labels.noMatch)
      await expect(page.getByRole('button', { name: labels.create, exact: true })).toBeVisible()
      await sliceShot(page, `environment-search-no-match-${locale}-${viewport.width}`)

      // 刷新反馈同样来自完整列表：过滤生效时权威回读失败仍要在工具栏说明并保留卡片。
      await search.fill('alpha')
      await expect(cards).toHaveCount(1)
      if (viewport.width > 900) {
        await expect(page.locator('.environment-refresh-wide'))
          .toContainText(labels.refreshStale, { timeout: 15000 })
      } else {
        await expect(page.locator('.environment-refresh-narrow summary'))
          .toHaveText(labels.refreshFailed, { timeout: 15000 })
      }
      await expect(cards).toHaveCount(1)
      await expect(cards.first()).toContainText('alpha-box')
      expect(listCalls).toBeGreaterThanOrEqual(2)
      await sliceShot(page, `environment-search-refresh-failed-${locale}-${viewport.width}`)
      await expectNoHorizontalOverflow(page, viewport.width)
    })

    // 页级搜索框走共享 SearchField：焦点环只由外框画一次，输入框自身不再叠第二道环。
    test(`environment search keeps a single focus ring in ${locale} at ${viewport.width}px`, async ({
      page,
    }) => {
      await page.setViewportSize(viewport)
      await page.route('**/api/platform/environments**', async route => {
        const path = new URL(route.request().url()).pathname
        if (path.endsWith('/runtime')) return route.fulfill({ json: testRuntimeStatus() })
        return route.fulfill({ json: [testEnvironment({ id: 'env-alpha', name: 'alpha-box' })] })
      })

      await page.goto(`${HARNESS_URL}?locale=${locale}`)
      await expect(page.locator('.environment-card')).toHaveCount(1, { timeout: 15000 })

      const header = page.locator('.page-heading')
      const search = header.getByRole('textbox', { name: /.+/ })
      const searchBox = header.locator('.searchbox')
      await search.fill('alpha')
      await expect(search).toBeFocused()
      // 焦点只在搜索框外框上显现一次，输入框自身的 outline 必须为零。
      await expect(searchBox).toHaveCSS('outline-style', 'solid')
      await expect(searchBox).toHaveCSS('outline-width', '1px')
      await expect(searchBox).toHaveCSS('outline-color', await tokenColor(page, '--focus'))
      await expect(search).toHaveCSS('outline-style', 'none')

      await sliceShot(page, `environment-search-focus-${locale}-${viewport.width}`)
      await expectNoHorizontalOverflow(page, viewport.width)
    })
  }
}

test('manages environment skills and queries runtime inventory only on explicit request', async ({
  page,
}, testInfo) => {
  await page.setViewportSize({ width: 1280, height: 900 })
  const card = testEnvironment({
    id: 'env-skills',
    name: 'skills-box',
    status: 'READY',
    ready: true,
  })
  const managedCommit = 'abcdef1234567890abcdef1234567890abcdef12'
  const targetCommit = '2222222222222222222222222222222222222222'
  const skillItems = [
    {
      name: 'review',
      description: 'Code review helper',
      repository: 'https://github.com/acme/skills.git',
      ref: 'refs/heads/main',
      path: 'skills/review',
      commit: managedCommit,
      contentHash: 'sha256:review',
      status: 'installed',
    },
    { name: 'local-helper', description: 'Manual skill', status: 'local' },
    {
      name: 'broken',
      description: 'Missing skill',
      repository: 'https://github.com/acme/skills.git',
      ref: 'refs/heads/main',
      path: 'skills/broken',
      commit: managedCommit,
      contentHash: 'sha256:broken',
      status: 'missing',
    },
  ]
  const runtimes = [
    { runtime: 'claude', version: '1.2.3', installed: true, supported: true, nativeAgent: true },
    { runtime: 'codex', version: '', installed: false, supported: true, nativeAgent: false },
  ]
  const skillActions: Record<string, unknown>[] = []
  let inventoryBody: unknown
  await page.route('**/api/platform/environments**', async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    const method = request.method()
    if (path.endsWith('/events')) return route.fulfill({ json: [] })
    if (path.endsWith('/runtime')) return route.fulfill({ json: testRuntimeStatus() })
    if (path.endsWith('/local-runtimes')) return route.fulfill({ json: runtimes })
    if (path.endsWith('/inventory')) {
      inventoryBody = request.postDataJSON()
      return route.fulfill({
        json: {
          status: 'ok',
          partial: true,
          items: [{ name: 'gpt-5', description: 'Primary model' }],
        },
      })
    }
    if (method === 'POST' && path.endsWith('/skills')) {
      const body = request.postDataJSON() as Record<string, unknown>
      skillActions.push(body)
      switch (body.action) {
        case 'list':
          return route.fulfill({ json: { items: skillItems } })
        case 'discover':
          return route.fulfill({
            json: {
              items: [
                {
                  name: 'review',
                  description: 'Existing review',
                  status: 'available',
                  repository: 'https://github.com/acme/skills.git',
                  ref: 'refs/heads/main',
                  path: 'skills/review',
                  commit: targetCommit,
                },
                {
                  name: 'fresh',
                  description: 'Fresh skill',
                  status: 'available',
                  repository: 'https://github.com/acme/skills.git',
                  ref: 'refs/heads/main',
                  path: 'skills/fresh',
                  commit: targetCommit,
                },
              ],
            },
          })
        case 'add':
          return route.fulfill({ json: { items: [{ name: 'fresh', status: 'installed' }] } })
        case 'check':
          return route.fulfill({
            json: {
              items: [{
                name: 'review',
                status: 'update',
                commit: managedCommit,
                targetCommit,
                contentHash: 'sha256:review',
              }],
            },
          })
        case 'update':
          return route.fulfill({
            json: { items: [{ name: 'review', status: 'installed', commit: targetCommit }] },
          })
        case 'remove':
          return route.fulfill({ json: { items: [{ name: 'review', status: 'removed' }] } })
      }
    }
    if (path.endsWith('/env-skills')) return route.fulfill({ json: card })
    return route.fulfill({ json: [card] })
  })

  await page.goto(HARNESS_URL)
  await page.getByRole('button', { name: '管理 skills-box', exact: true }).click()
  const modal = page.getByRole('dialog', { name: '管理环境：skills-box' })
  const skills = modal.getByRole('region', { name: '技能' })
  await expect(skills.getByText('review', { exact: true })).toBeVisible({ timeout: 15000 })
  await expect(skills.getByText('abcdef1', { exact: true }).first()).toBeVisible()
  await expect(skills.getByText('本地', { exact: true })).toBeVisible()
  await expect(skills.getByText('文件缺失', { exact: true })).toBeVisible()
  await skills.getByRole('button', { name: '展开 review 的详情' }).click()
  await expect(skills.getByText('https://github.com/acme/skills.git', { exact: true })).toBeVisible()
  await expect(skills.getByText('skills/review', { exact: true })).toBeVisible()
  await expect(skills.getByText('refs/heads/main', { exact: true })).toBeVisible()

  // 安装预览：同名冲突逐项标明且不可选，只安装显式勾选的候选。
  await skills.getByRole('button', { name: '安装', exact: true }).click()
  const install = page.getByRole('dialog', { name: '安装技能到 skills-box' })
  await install.getByLabel(/仓库地址/).fill('https://github.com/acme/skills.git')
  await install.getByRole('button', { name: '预览', exact: true }).click()
  await expect(install.getByText('同名冲突', { exact: true })).toBeVisible()
  await expect(install.getByRole('checkbox', { name: /review/ })).toBeDisabled()
  await install.getByRole('checkbox', { name: /fresh/ }).locator('..').click()
  await expect(install.getByText('将写入：fresh', { exact: true })).toBeVisible()
  await install.getByRole('button', { name: '安装所选（1）', exact: true }).click()
  await expect(install.getByText('安装结果', { exact: true })).toBeVisible()
  await expect(install.getByText('已安装', { exact: true })).toBeVisible()
  await install.getByRole('button', { name: '完成', exact: true }).click()
  await expect(install).toHaveCount(0)

  // 检查更新并确认当前与目标提交后更新。
  await skills.getByRole('button', { name: 'review 的操作' }).click()
  await page.getByRole('menuitem', { name: '检查更新', exact: true }).click()
  await expect(skills.getByText('可更新', { exact: true }).first()).toBeVisible()
  await skills.getByRole('button', { name: 'review 的操作' }).click()
  await page.getByRole('menuitem', { name: '更新', exact: true }).click()
  const update = page.getByRole('alertdialog', { name: '更新 review' })
  await expect(update).toContainText(managedCommit)
  await expect(update).toContainText(targetCommit)
  await update.getByRole('button', { name: '更新', exact: true }).click()
  await expect(skills.getByText('已更新 review', { exact: true })).toBeVisible()
  expect(skillActions.find(action => action.action === 'update')).toEqual({
    action: 'update',
    names: ['review'],
    commit: targetCommit,
    expected: { review: 'sha256:review' },
  })

  // 运行时详情只在显式点击后按绝对 cwd 查询，展开本身不发起请求。
  const runtimesRegion = modal.getByRole('region', { name: '本地运行时' })
  await expect(runtimesRegion.getByText('claude', { exact: true })).toBeVisible()
  await expect(runtimesRegion.getByText('原生 Agent', { exact: true })).toBeVisible()
  await runtimesRegion.getByRole('button', { name: '查看 claude 详情' }).click()
  expect(inventoryBody).toBeUndefined()
  await runtimesRegion.getByRole('button', { name: '查询', exact: true }).click()
  await expect(runtimesRegion.getByText('请输入绝对路径作为工作目录。', { exact: true })).toBeVisible()
  expect(inventoryBody).toBeUndefined()
  await runtimesRegion.getByLabel('工作目录').fill('/work/project')
  await runtimesRegion.getByRole('button', { name: '查询', exact: true }).click()
  await expect(runtimesRegion.getByText('gpt-5', { exact: true })).toBeVisible()
  await expect(runtimesRegion.getByText('部分结果', { exact: true })).toBeVisible()
  expect(inventoryBody).toEqual({ cwd: '/work/project', kind: 'skills' })

  await expectNoHorizontalOverflow(page, 1280)
  await page.screenshot({ path: testInfo.outputPath('environment-resources-1280.png'), fullPage: true })
  await page.setViewportSize({ width: 390, height: 900 })
  await expectNoHorizontalOverflow(page, 390)
  const box = await modal.boundingBox()
  expect(box!.x).toBeGreaterThanOrEqual(0)
  expect(box!.x + box!.width).toBeLessThanOrEqual(390)
  await page.screenshot({ path: testInfo.outputPath('environment-resources-390.png'), fullPage: true })
})
