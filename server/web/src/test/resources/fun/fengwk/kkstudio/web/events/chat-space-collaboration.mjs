// Real packaged Studio pages. Observe the events stream without intercepting HTTP or WebSocket.
import { once } from 'node:events'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { createConnection, createServer } from 'node:net'

const at = stage => process.stdout.write(`stage ${stage}\n`)
const isEvents = url => new URL(url).pathname === '/ws/client'

// The member keeps the same origin even when the backend changes. The link forwards only
// raw TCP bytes. Cutting it drops both ends and refuses new connections until restored.
async function memberLink(initialNode) {
  let target = new URL(initialNode.origin)
  const sockets = new Set()
  const server = createServer(client => {
    if (!target) {
      client.destroy()
      return
    }
    const upstream = createConnection({ host: target.hostname, port: Number(target.port) })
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
  const cut = () => {
    target = null
    for (const socket of sockets) socket.destroy()
  }
  return {
    origin: `http://127.0.0.1:${server.address().port}`,
    cut,
    restore(node) { target = new URL(node.origin) },
    close: async () => {
      cut()
      await new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()))
    },
  }
}

// Plaintext Mux: a two-byte record length, a 12-byte frame header, then stream data.
// Follow the actual events OPEN; the four-byte message prefix and JSON may span DATA frames.
function observeDirectory(socket, space, group) {
  const state = { socket }
  let streamId
  let pending = Buffer.alloc(0)
  socket.on('framesent', ({ payload }) => {
    if (payload[3] === 1 && payload[14] === 6 && payload.subarray(15, 21).toString() === 'events') {
      streamId = payload.readUInt32BE(6)
    }
  })
  socket.on('framereceived', ({ payload }) => {
    if (payload[3] !== 0 || payload.readUInt32BE(6) !== streamId) return
    pending = Buffer.concat([pending, payload.subarray(14)])
    while (pending.length >= 4) {
      const end = 4 + pending.readUInt32BE(0)
      if (pending.length < end) return
      const frame = JSON.parse(pending.subarray(4, end).toString())
      pending = pending.subarray(end)
      if (frame.type === 'connected') state.nodeId = frame.eventNodeId
      if (frame.type !== 'event' || frame.resource.kind !== 'chat-space-tree' || frame.resource.id !== space) continue
      const changed = frame.data.groups.find(item => item.id === group)
      if (changed) state.change = { kind: frame.name, name: changed.name, subscription: frame.subscriptionId }
    }
  })
  return state
}

async function run() {
  at('config')
  const config = JSON.parse(readFileSync(0, 'utf8'))
  const { a, b, cookieName, space, title, group } = config
  const { chromium, expect: assertions } = createRequire(import.meta.url)(process.argv[2])
  const expect = assertions.configure({ timeout: 12_000 })
  at('launch')
  const browser = await chromium.launch()
  let link

  async function open(account, node, origin = node.origin) {
    const spaceApi = `${origin}/api/chat-spaces/${space}`
    const context = await browser.newContext({ locale: 'en-US', viewport: { width: 1440, height: 960 } })
    context.setDefaultTimeout(12_000)
    await context.addCookies([{ url: origin, name: cookieName, value: account.token, httpOnly: true, sameSite: 'Lax' }])
    const me = await context.request.get(`${origin}/api/auth/me`)
    expect(me.status()).toBe(200)
    expect((await me.json()).id === account.id).toBe(true)
    const page = await context.newPage()
    const row = page.locator(`[role="treeitem"][data-tree-row="${group}"]`)
    let events
    let treeReads = 0
    page.on('websocket', socket => {
      if (isEvents(socket.url())) events = observeDirectory(socket, space, group)
    })
    page.on('request', request => { if (request.url() === `${spaceApi}/tree`) treeReads++ })
    await page.goto(`${origin}/spaces/${space}`)
    const user = { context, page, row, origin, spaceApi, get events() { return events }, get treeReads() { return treeReads } }
    await checkSnapshot(user, node, 'Original')
    return user
  }

  async function checkSnapshot(user, node, name) {
    await expect(user.row).toHaveAccessibleName(name)
    const { socket, nodeId, change } = user.events
    expect(socket.isClosed()).toBe(false)
    expect(nodeId).toBe(node.nodeId)
    expect(change).toMatchObject({ kind: 'snapshot', name, subscription: expect.any(String) })
    user.baseline = change.subscription
    expect(user.treeReads).toBe(0)
  }

  async function checkDelta(user, name) {
    await expect(user.row).toHaveAccessibleName(name)
    expect(user.events.change).toEqual({ kind: 'delta', name, subscription: user.baseline })
    expect(user.events.socket.isClosed()).toBe(false)
    expect(user.treeReads).toBe(0)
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

  async function resolveConcurrentRename(owner, member, other) {
    at('live-conflict')
    const draft = await edit(member, 'Original', 'Member draft')
    await rename(owner, 'Original', 'Owner change')
    await checkDelta(member, 'Owner change')
    await checkDelta(other, 'Owner change')
    await expect(draft.dialog.getByRole('alert')).toContainText('Owner change')
    await expect(draft.input).toHaveValue('Member draft')
    await expect(draft.input).toBeFocused()
    await expect(draft.save).toBeDisabled()

    at('stale-write')
    const stale = await member.context.request.patch(`${member.spaceApi}/groups/${group}`, {
      headers: { Origin: member.origin, 'X-Studio-Account': config.member.id },
      data: { name: 'Member draft', expectedName: 'Original' },
    })
    expect(stale.status()).toBe(409)
    expect((await stale.json()).reason).toBe('DIRECTORY_CHANGED')
    await expect(draft.input).toHaveValue('Member draft')
    await expect(member.row).toHaveAccessibleName('Owner change')

    at('save-preserved-draft')
    await draft.dialog.getByRole('button', { name: 'Keep my draft' }).click()
    await draft.save.click()
    await expect(draft.dialog).toHaveCount(0)
    await checkDelta(owner, 'Member draft')
    await checkDelta(other, 'Member draft')
    await checkDelta(member, 'Member draft')
  }

  async function recoverOnNodeA(owner, member, other) {
    at('disconnect')
    const url = member.page.url()
    let navigations = 0
    member.page.on('framenavigated', frame => { if (frame === member.page.mainFrame()) navigations++ })
    const previous = member.events
    expect(previous.nodeId).toBe(b.nodeId)
    expect(previous.socket.isClosed()).toBe(false)
    const closed = previous.socket.waitForEvent('close', { timeout: 12_000 })
    link.cut()
    await closed
    expect(previous.socket.isClosed()).toBe(true)
    await member.context.setOffline(true)
    expect(await member.page.evaluate(() => navigator.onLine)).toBe(false)
    at('write-while-offline')
    await rename(owner, 'Member draft', 'Committed offline')
    await checkDelta(other, 'Committed offline')
    await expect(member.row).not.toHaveAccessibleName('Committed offline')

    at('recover-snapshot')
    const reconnect = member.page.waitForEvent('websocket', { predicate: socket => isEvents(socket.url()), timeout: 12_000 })
    link.restore(a)
    await member.context.setOffline(false)
    await reconnect
    await checkSnapshot(member, a, 'Committed offline')
    expect(await member.page.evaluate(() => navigator.onLine)).toBe(true)
    expect(member.events.socket !== previous.socket).toBe(true)
    expect(member.baseline).not.toBe(previous.change.subscription)
    expect(member.page.url()).toBe(url)
    expect(navigations).toBe(0)

    at('post-recovery-delta')
    await rename(other, 'Committed offline', 'After recovery')
    await checkDelta(member, 'After recovery')
    await checkDelta(owner, 'After recovery')
  }

  async function checkTrash(owner, member) {
    at('owner-trash')
    await owner.page.getByRole('button', { name: title, exact: true }).click()
    await owner.page.getByRole('menuitem', { name: 'Trash', exact: true }).click()
    const trash = owner.page.getByRole('dialog', { name: 'Trash', exact: true })
    await expect(trash).toContainText('Trash is empty')
    await owner.page.keyboard.press('Escape')
    await expect(trash).toHaveCount(0)
    at('member-trash')
    await member.page.getByRole('button', { name: title, exact: true }).click()
    const menu = member.page.getByRole('menu', { name: 'Spaces' })
    await expect(menu.getByRole('menuitem', { name: title, exact: true })).toBeVisible()
    const denied = await member.context.request.get(`${member.spaceApi}/trash`)
    expect(denied.status()).toBe(403)
    expect((await denied.json()).reason).toBe('CHAT_SPACE_OWNER_REQUIRED')
    await expect(menu.getByRole('menuitem', { name: 'Trash', exact: true })).toHaveCount(0)
    await member.page.keyboard.press('Escape')
  }

  async function revokeMembership(owner, member, other) {
    at('remove-member')
    await owner.page.getByRole('button', { name: title, exact: true }).click()
    await owner.page.getByRole('menuitem', { name: 'Space members' }).click()
    const members = owner.page.getByRole('dialog', { name: 'Space members' })
    await members.getByRole('button', { name: /^Remove / }).click()
    const confirm = owner.page.getByRole('alertdialog')
    const [removed] = await Promise.all([
      owner.page.waitForResponse(response => response.request().method() === 'DELETE' &&
        response.url() === `${owner.spaceApi}/members/${config.member.id}`),
      confirm.getByRole('button', { name: 'Remove member' }).click(),
    ])
    expect(removed.status()).toBe(200)
    await expect(confirm).toHaveCount(0)
    // Closing is disabled until the membership write and its query invalidation both settle.
    await members.getByRole('button', { name: 'Close', exact: true }).click()
    await expect(members).toHaveCount(0)
    at('both-devices-revoked')
    for (const device of [member, other]) {
      await expect(device.page.getByRole('dialog', { name: 'You no longer have access to this space.' })).toBeVisible()
      await expect(device.row).toHaveCount(0)
      const denied = await device.context.request.get(`${device.spaceApi}/tree`)
      expect(denied.status()).toBe(404)
      expect((await denied.json()).reason).toBe('RESOURCE_NOT_FOUND')
    }
    at('owner-still-active')
    await rename(owner, 'After recovery', 'Owner only')
    await expect(member.row).toHaveCount(0)
    await expect(other.row).toHaveCount(0)
  }

  try {
    link = await memberLink(b)
    at('open-owner')
    const owner = await open(config.owner, a)
    at('open-member')
    const member = await open(config.member, b, link.origin)
    at('open-other-device')
    const other = await open(config.otherDevice, a)
    await resolveConcurrentRename(owner, member, other)
    await recoverOnNodeA(owner, member, other)
    await checkTrash(owner, member)
    await revokeMembership(owner, member, other)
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
