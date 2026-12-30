// The packaged SPA talks only to the real loopback server. No request or frame is substituted.
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'

const at = stage => process.stdout.write(`stage ${stage}\n`)
const isEvents = url => new URL(url).pathname === '/ws/client'

// Chromium can leave an established WebSocket open when emulating an offline network.
// Close the actual socket in the member page, without replacing WebSocket or routing frames.
async function closeEvents(context, page) {
  const cdp = await context.newCDPSession(page)
  try {
    const { result: prototype } = await cdp.send('Runtime.evaluate', {
      expression: 'WebSocket.prototype', objectGroup: 'directory-acceptance',
    })
    const { objects } = await cdp.send('Runtime.queryObjects', {
      prototypeObjectId: prototype.objectId, objectGroup: 'directory-acceptance',
    })
    const { exceptionDetails } = await cdp.send('Runtime.callFunctionOn', {
      objectId: objects.objectId,
      functionDeclaration: `function () {
        for (const socket of this) {
          if (socket.readyState === WebSocket.OPEN && new URL(socket.url).pathname === '/ws/client') {
            socket.close();
          }
        }
      }`,
    })
    if (exceptionDetails) throw new Error('could not close the events socket')
  } finally {
    await cdp.detach()
  }
}

async function run() {
  at('config')
  const config = JSON.parse(readFileSync(0, 'utf8'))
  const { base, cookieName, space, title, group } = config
  const { chromium, expect: assertions } = createRequire(import.meta.url)(config.playwright)
  const expect = assertions.configure({ timeout: 12_000 })
  const spaceApi = `${base}/api/chat-spaces/${space}`
  const groupApi = `${spaceApi}/groups/${group}`
  at('launch')
  const browser = await chromium.launch()
  try {
    async function open(account) {
      const context = await browser.newContext({ locale: 'en-US', viewport: { width: 1440, height: 960 } })
      context.setDefaultTimeout(12_000)
      await context.addCookies([{ url: base, name: cookieName, value: account.token, httpOnly: true, sameSite: 'Lax' }])
      const me = await context.request.get(`${base}/api/auth/me`)
      expect(me.status()).toBe(200)
      expect((await me.json()).id === account.id).toBe(true)
      const page = await context.newPage()
      let socket
      let treeReads = 0
      page.on('websocket', candidate => { if (isEvents(candidate.url())) socket = candidate })
      page.on('request', request => { if (request.url() === `${spaceApi}/tree`) treeReads++ })
      await page.goto(`${base}/spaces/${space}`)
      const row = page.locator(`[role="treeitem"][data-tree-row="${group}"]`)
      await expect(row).toHaveAccessibleName('Original')
      expect(Boolean(socket && !socket.isClosed())).toBe(true)
      return { context, page, row, socket, treeReads: () => treeReads }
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
      await save.click()
      await expect(dialog).toHaveCount(0)
      await expect(user.row).toHaveAccessibleName(name)
    }

    at('open-owner')
    const owner = await open(config.owner)
    at('open-member')
    const member = await open(config.member)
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
    const stale = await member.context.request.patch(groupApi, {
      headers: { Origin: base }, data: { name: 'Member draft', expectedName: 'Original' },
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
    const closed = member.socket.waitForEvent('close', { timeout: 12_000 })
    await member.context.setOffline(true)
    if (!member.socket.isClosed()) await closeEvents(member.context, member.page)
    await closed
    at('write-while-offline')
    await rename(owner, 'Member draft', 'Committed offline')
    await expect(member.row).not.toHaveAccessibleName('Committed offline')

    at('recover-snapshot')
    const readsBeforeReconnect = member.treeReads()
    const reconnect = member.page.waitForEvent('websocket', { predicate: socket => isEvents(socket.url()), timeout: 12_000 })
    await member.context.setOffline(false)
    await reconnect
    await expect(member.row).toHaveAccessibleName('Committed offline')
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
    const denied = await member.context.request.get(`${spaceApi}/trash`)
    expect(denied.status()).toBe(403)
    expect((await denied.json()).reason).toBe('CHAT_SPACE_OWNER_REQUIRED')
    await expect(menu.getByRole('menuitem', { name: 'Trash', exact: true })).toHaveCount(0)
  } finally {
    await browser.close()
  }
  at('done')
}

// Do not log request headers, browser traces, bodies or account material on failure.
try {
  await run()
} catch {
  process.exitCode = 1
}
