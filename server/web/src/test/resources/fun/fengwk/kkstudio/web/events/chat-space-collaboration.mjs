// The packaged SPA talks only to the real loopback server. No request or frame is substituted.
import { once } from 'node:events'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { createConnection, createServer } from 'node:net'

const at = stage => process.stdout.write(`stage ${stage}\n`)
const isEvents = url => new URL(url).pathname === '/ws/client'

// Forward only the member's TCP connections to Jetty, byte for byte. A cut drops both ends
// and blocks new connections in the same turn, without waiting for a WebSocket close handshake.
async function memberLink(base) {
  const { hostname, port } = new URL(base)
  const sockets = new Set()
  let online = true
  const server = createServer(client => {
    if (!online) {
      client.destroy()
      return
    }
    const upstream = createConnection({ host: hostname, port: Number(port) })
    for (const [socket, peer] of [[client, upstream], [upstream, client]]) {
      sockets.add(socket)
      socket.on('error', () => peer.destroy())
      socket.once('close', () => {
        sockets.delete(socket)
        peer.destroy()
      })
      socket.pipe(peer)
    }
  })
  const listening = once(server, 'listening')
  server.listen(0, '127.0.0.1')
  await listening
  const setOnline = value => {
    online = value
    if (!online) {
      for (const socket of sockets) socket.destroy()
    }
  }
  return {
    origin: `http://127.0.0.1:${server.address().port}`,
    setOnline,
    close: async () => {
      setOnline(false)
      await new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()))
    },
  }
}

async function run() {
  at('config')
  const config = JSON.parse(readFileSync(0, 'utf8'))
  const { base, cookieName, space, title, group } = config
  const { chromium, expect: assertions } = createRequire(import.meta.url)(config.playwright)
  const expect = assertions.configure({ timeout: 12_000 })
  at('launch')
  const browser = await chromium.launch()
  let link
  try {
    link = await memberLink(base)
    async function open(account, origin) {
      const spaceApi = `${origin}/api/chat-spaces/${space}`
      const context = await browser.newContext({ locale: 'en-US', viewport: { width: 1440, height: 960 } })
      context.setDefaultTimeout(12_000)
      await context.addCookies([{ url: origin, name: cookieName, value: account.token, httpOnly: true, sameSite: 'Lax' }])
      const me = await context.request.get(`${origin}/api/auth/me`)
      expect(me.status()).toBe(200)
      expect((await me.json()).id === account.id).toBe(true)
      const page = await context.newPage()
      let socket
      let treeReads = 0
      page.on('websocket', candidate => { if (isEvents(candidate.url())) socket = candidate })
      page.on('request', request => { if (request.url() === `${spaceApi}/tree`) treeReads++ })
      await page.goto(`${origin}/spaces/${space}`)
      const row = page.locator(`[role="treeitem"][data-tree-row="${group}"]`)
      await expect(row).toHaveAccessibleName('Original')
      expect(Boolean(socket && !socket.isClosed())).toBe(true)
      return { context, page, row, origin, spaceApi, get socket() { return socket }, treeReads: () => treeReads }
    }

    async function edit(user, current, draft) {
      await user.row.press('F2')
      const dialog = user.page.getByRole('dialog', { name: `Rename ${current}` })
      const input = dialog.getByRole('textbox', { name: 'Name' })
      await expect(input).toHaveValue(current)
      await input.fill(draft)
      return { dialog, input, save: dialog.getByRole('button', { name: 'Save' }) }
    }

    async function rename(user, current, name) {
      const { dialog, save } = await edit(user, current, name)
      const [response] = await Promise.all([
        user.page.waitForResponse(response =>
          response.url() === `${user.spaceApi}/groups/${group}` && response.request().method() === 'PATCH'),
        save.click(),
      ])
      expect(response.status()).toBe(204)
      await expect(dialog).toHaveCount(0)
      await expect(user.row).toHaveAccessibleName(name)
    }

    at('open-owner')
    const owner = await open(config.owner, base)
    at('open-member')
    const member = await open(config.member, link.origin)
    at('live-conflict')
    const draft = await edit(member, 'Original', 'Member draft')
    const reads = member.treeReads()
    await rename(owner, 'Original', 'Owner change')
    await expect(member.row).toHaveAccessibleName('Owner change')
    await expect(draft.dialog.getByRole('alert')).toContainText('Owner change')
    await expect(draft.input).toHaveValue('Member draft')
    await expect(draft.input).toBeFocused()
    await expect(draft.save).toBeDisabled()
    expect(member.treeReads()).toBe(reads)
    expect(member.socket.isClosed()).toBe(false)

    at('stale-write')
    const stale = await member.context.request.patch(`${member.spaceApi}/groups/${group}`, {
      headers: { Origin: member.origin }, data: { name: 'Member draft', expectedName: 'Original' },
    })
    expect(stale.status()).toBe(409)
    expect((await stale.json()).reason).toBe('DIRECTORY_CHANGED')
    await expect(draft.input).toHaveValue('Member draft')
    await expect(member.row).toHaveAccessibleName('Owner change')

    at('save-preserved-draft')
    await draft.dialog.getByRole('button', { name: 'Keep my draft' }).click()
    await draft.save.click()
    await expect(draft.dialog).toHaveCount(0)
    await expect(owner.row).toHaveAccessibleName('Member draft')
    await expect(member.row).toHaveAccessibleName('Member draft')

    at('disconnect')
    let navigations = 0
    member.page.on('framenavigated', frame => { if (frame === member.page.mainFrame()) navigations++ })
    const oldSocket = member.socket
    expect(oldSocket.isClosed()).toBe(false)
    const closed = oldSocket.waitForEvent('close', { timeout: 12_000 })
    link.setOnline(false)
    await closed
    expect(oldSocket.isClosed()).toBe(true)
    await member.context.setOffline(true)
    expect(await member.page.evaluate(() => navigator.onLine)).toBe(false)
    at('write-while-offline')
    await rename(owner, 'Member draft', 'Committed offline')
    await expect(member.row).not.toHaveAccessibleName('Committed offline')

    at('recover-snapshot')
    const readsBeforeReconnect = member.treeReads()
    const reconnect = member.page.waitForEvent('websocket', { predicate: socket => isEvents(socket.url()), timeout: 12_000 })
    link.setOnline(true)
    await member.context.setOffline(false)
    await reconnect
    await expect(member.row).toHaveAccessibleName('Committed offline')
    expect(await member.page.evaluate(() => navigator.onLine)).toBe(true)
    expect(member.socket !== oldSocket && !member.socket.isClosed()).toBe(true)
    expect(navigations).toBe(0)
    expect(member.treeReads()).toBe(readsBeforeReconnect)

    at('owner-trash')
    await owner.page.getByRole('button', { name: title, exact: true }).click()
    await owner.page.getByRole('menuitem', { name: 'Trash', exact: true }).click()
    await expect(owner.page.getByRole('dialog', { name: 'Trash', exact: true })).toContainText('Trash is empty')
    at('member-trash')
    await member.page.getByRole('button', { name: title, exact: true }).click()
    const menu = member.page.getByRole('menu', { name: 'Spaces' })
    await expect(menu.getByRole('menuitem', { name: title, exact: true })).toBeVisible()
    const denied = await member.context.request.get(`${member.spaceApi}/trash`)
    expect(denied.status()).toBe(403)
    expect((await denied.json()).reason).toBe('CHAT_SPACE_OWNER_REQUIRED')
    await expect(menu.getByRole('menuitem', { name: 'Trash', exact: true })).toHaveCount(0)
  } finally {
    try {
      await browser.close()
    } finally {
      await link?.close()
    }
  }
  at('done')
}

// Do not log request headers, browser traces, bodies or account material on failure.
try {
  await run()
} catch (error) {
  const name = ['Error', 'TimeoutError', 'AssertionError', 'TypeError', 'SyntaxError'].includes(error?.name)
    ? error.name : 'Error'
  const position = /chat-space-collaboration\.mjs:(\d+:\d+)/.exec(error?.stack ?? '')?.[1] ?? '0:0'
  process.stdout.write(`failure ${name} ${position}\n`)
  process.exitCode = 1
}
