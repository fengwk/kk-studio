// Real packaged Studio pages. Observe the events stream without intercepting HTTP or WebSocket.
import { at, runBrowser } from './chat-space-browser.mjs'

const isEvents = url => new URL(url).pathname === '/ws/client'

// Plaintext Mux: a two-byte record length, a 12-byte frame header, then stream data.
// Follow the actual events OPEN; the four-byte message prefix and JSON may span DATA frames.
function observeDirectory(socket, space, group, observed) {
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
      if (frame.type !== 'event') continue
      if (frame.resource.kind === 'chat-spaces' && frame.name === 'changed') observed.listHints++
      if (frame.resource.kind !== 'chat-space-tree' || frame.resource.id !== space) continue
      const changed = frame.data.groups.find(item => item.id === group)
      if (changed) {
        observed.names.add(changed.name)
        state.change = { kind: frame.name, name: changed.name, subscription: frame.subscriptionId }
      }
    }
  })
  return state
}

await runBrowser(async ({ config, expect, link, newContext, setSession }) => {
  const { a, b, space, title, group } = config

  async function open(account, node, origin = node.origin) {
    const spaceApi = `${origin}/api/chat-spaces/${space}`
    const context = await newContext()
    await setSession(context, origin, account.token)
    const me = await context.request.get(`${origin}/api/auth/me`)
    expect(me.status()).toBe(200)
    expect((await me.json()).id === account.id).toBe(true)
    const page = await context.newPage()
    const row = page.locator(`[role="treeitem"][data-tree-row="${group}"]`)
    const observed = { listHints: 0, names: new Set() }
    const user = { context, page, row, origin, spaceApi, observed, treeReads: 0, navigations: 0 }
    page.on('websocket', socket => {
      if (isEvents(socket.url())) user.events = observeDirectory(socket, space, group, observed)
    })
    page.on('request', request => { if (request.url() === `${spaceApi}/tree`) user.treeReads++ })
    await page.goto(`${origin}/spaces/${space}`)
    await checkSnapshot(user, node, 'Original')
    user.url = page.url()
    page.on('framenavigated', frame => { if (frame === page.mainFrame()) user.navigations++ })
    return user
  }

  async function checkSnapshot(user, node, name) {
    await expect(user.row).toHaveAccessibleName(name)
    // On the return trip the cached row already has this name. Wait for the new wire baseline.
    await expect.poll(() => user.events?.change).toMatchObject({ kind: 'snapshot', name, subscription: expect.any(String) })
    expect(user.events.socket.isClosed()).toBe(false)
    expect(user.events.nodeId).toBe(node.nodeId)
    user.baseline = user.events.change.subscription
    expect(user.treeReads).toBe(0)
  }

  async function checkDelta(user, name) {
    await expect(user.row).toHaveAccessibleName(name)
    expect(user.events.change).toEqual({ kind: 'delta', name, subscription: user.baseline })
    expect(user.events.socket.isClosed()).toBe(false)
    expect(user.treeReads).toBe(0)
    expect(user.page.url()).toBe(user.url)
    expect(user.navigations).toBe(0)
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

  async function switchNode(member, from, to, expectedName, whileOffline) {
    at('disconnect')
    const previous = member.events
    expect(previous.nodeId).toBe(from.nodeId)
    expect(previous.socket.isClosed()).toBe(false)
    const closed = previous.socket.waitForEvent('close', { timeout: 12_000 })
    link.disconnect()
    await closed
    expect(previous.socket.isClosed()).toBe(true)
    await member.context.setOffline(true)
    expect(await member.page.evaluate(() => navigator.onLine)).toBe(false)
    if (whileOffline) await whileOffline()

    at('recover-snapshot')
    const reconnect = member.page.waitForEvent('websocket', { predicate: socket => isEvents(socket.url()), timeout: 12_000 })
    link.connect(to.origin)
    await member.context.setOffline(false)
    await reconnect
    await checkSnapshot(member, to, expectedName)
    expect(await member.page.evaluate(() => navigator.onLine)).toBe(true)
    expect(member.events.socket !== previous.socket).toBe(true)
    expect(member.baseline).not.toBe(previous.change.subscription)
    expect(member.page.url()).toBe(member.url)
    expect(member.navigations).toBe(0)
  }

  async function recoverOnNodeA(owner, member, other) {
    await switchNode(member, b, a, 'Committed offline', async () => {
      at('write-while-offline')
      await rename(owner, 'Member draft', 'Committed offline')
      await checkDelta(other, 'Committed offline')
      await expect(member.row).not.toHaveAccessibleName('Committed offline')
    })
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

  async function writeOnAWhileSubscribedOnB(owner, member, other) {
    await switchNode(member, a, b, 'After recovery')
    at('write-on-a-receive-on-b')
    const onB = member.events
    // The browser context's own cookie jar spans loopback ports. Only the HTTP target changes.
    const saved = await member.context.request.patch(`${a.origin}/api/chat-spaces/${space}/groups/${group}`, {
      headers: { Origin: a.origin, 'X-Studio-Account': config.member.id },
      data: { expectedName: 'After recovery', name: 'Cross-node write' },
      maxRedirects: 0,
    })
    expect(saved.status()).toBe(204)
    for (const user of [owner, member, other]) await checkDelta(user, 'Cross-node write')
    expect(member.events === onB).toBe(true)
  }

  async function revokeMembership(owner, member, other) {
    at('remove-member')
    await owner.page.getByRole('button', { name: title, exact: true }).click()
    await owner.page.getByRole('menuitem', { name: 'Space members' }).click()
    const members = owner.page.getByRole('dialog', { name: 'Space members' })
    await members.getByRole('button', { name: /^Remove / }).click()
    const confirm = owner.page.getByRole('alertdialog')
    for (const [device, node] of [[member, b], [other, a]]) {
      expect(device.events.nodeId).toBe(node.nodeId)
      expect(device.events.socket.isClosed()).toBe(false)
      expect(device.events.change.subscription).toBe(device.baseline)
    }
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
    // The same commit still emits an ID-free list hint to both nodes. Observe that progress
    // before checking the wire, including frames on any superseded socket, not just the DOM.
    const before = [member, other].map(device => [device, device.observed.listHints])
    await rename(owner, 'Cross-node write', 'Owner only')
    await checkDelta(owner, 'Owner only')
    for (const [device, hints] of before) {
      await expect.poll(() => device.observed.listHints).toBeGreaterThan(hints)
      await expect(device.row).toHaveCount(0)
      expect(device.observed.names.has('Owner only')).toBe(false)
    }
  }

  link.connect(b.origin)
  at('open-owner')
  const owner = await open(config.owner, a)
  at('open-member')
  const member = await open(config.member, b, link.origin)
  at('open-other-device')
  const other = await open(config.otherDevice, a)
  await resolveConcurrentRename(owner, member, other)
  await recoverOnNodeA(owner, member, other)
  await checkTrash(owner, member)
  await writeOnAWhileSubscribedOnB(owner, member, other)
  await revokeMembership(owner, member, other)
})
