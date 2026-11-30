import { expect, test, type Page } from './fixture'

const path = '/browser-tests/workspace-shell-harness.html'
const id = (suffix: number) => `10000000-0000-4000-8000-${String(suffix).padStart(12, '0')}`
const spaceId = id(1), otherSpace = id(2), archivedSpace = id(12)
const root = id(4), session = id(5), thread = id(6), canvas = id(7), second = id(8)
const secondThread = id(9), archivedThread = id(13), backgroundThread = id(14)

async function setup(page: Page, initialOptions?: {
  archivedInteractions?: boolean
  interactions?: Array<Record<string, unknown>>
}) {
  const tree = {
    treeVersion: '1',
    folders: [
      {
        id: root,
        name: 'Projects',
        children: [],
        resources: [
          {
            id: session,
            title: 'Release planning',
            kind: 'SESSION',
            threads: [
              { id: thread, title: 'Release notes', state: 'RUNNING', lastActivityAt: 1, version: '0' },
              { id: secondThread, title: 'Checklist', state: 'NEEDS_YOU', lastActivityAt: 2, version: '0' },
            ],
          },
          { id: canvas, title: 'Diagram', kind: 'CANVAS' },
        ],
      },
      { id: second, name: 'Archive', children: [], resources: [] },
    ],
  }
  const archivedTree = {
    treeVersion: '1',
    folders: [
      {
        id: id(15),
        name: 'Legacy',
        children: [],
        resources: [
          {
            id: id(16),
            title: 'Postmortem',
            kind: 'SESSION',
            threads: [{ id: archivedThread, title: 'Root cause', state: 'NEEDS_YOU', lastActivityAt: 5, version: '0' }],
          },
        ],
      },
    ],
  }
  const spaces = [
    { id: spaceId, title: 'Studio', version: '1', archivedAt: null as number | null, defaultYoloEnabled: false },
    { id: otherSpace, title: 'Support', version: '1', archivedAt: null as number | null, defaultYoloEnabled: false },
    { id: archivedSpace, title: 'Old Space', version: '1', archivedAt: 100 as number | null, defaultYoloEnabled: false },
  ]
  const interactions = initialOptions?.interactions ?? [
    {
      type: 'ENVIRONMENT_WAIT',
      rootThreadId: id(30),
      environmentId: id(31),
      environmentName: 'runner',
      waitingCount: 1,
      createdAt: 10,
      owner: { kind: 'CHAT_SPACE', id: otherSpace, title: 'Support' },
    },
    {
      type: 'INPUT',
      toolInvocationId: id(22),
      threadId: thread,
      rootThreadId: thread,
      sessionId: session,
      toolCallId: 'call-1',
      toolName: 'question',
      argumentsJson: '{}',
      createdAt: 1,
      owner: { kind: 'CHAT_SPACE', id: otherSpace, title: 'Support' },
    },
    {
      type: 'APPROVAL',
      toolInvocationId: id(23),
      threadId: thread,
      rootThreadId: thread,
      sessionId: session,
      toolCallId: 'call-2',
      toolName: 'bash',
      argumentsJson: '{}',
      queuedSameFileCount: 0,
      createdAt: 2,
      owner: { kind: 'CHAT_SPACE', id: otherSpace, title: 'Support' },
    },
  ]
  let sendWsEvent: ((frame: unknown) => void) | undefined
  let nextFolderSeq = 10

  await page.routeWebSocket('**/ws/events', socket => {
    sendWsEvent = frame => socket.send(JSON.stringify(frame))
    socket.send(JSON.stringify({ type: 'connected', eventNodeId: id(20), connectionId: id(21), heartbeatIntervalMillis: '60000' }))
    socket.onMessage(raw => {
      const frame = JSON.parse(String(raw))
      if (frame.type === 'subscribe') socket.send(JSON.stringify({ type: 'subscribed', resource: frame.resource, cursor: '0' }))
    })
  })

  await page.route('**/api/**', route => {
    const url = new URL(route.request().url()), method = route.request().method()
    if (url.pathname === '/api/chat-spaces') {
      if (method !== 'POST') return route.fulfill({ json: spaces })
      expect(route.request().headers()['idempotency-key']).toBeTruthy()
      const item = { ...spaces[0]!, id: id(3), title: route.request().postDataJSON().title, archivedAt: null }
      spaces.push(item)
      return route.fulfill({ json: item })
    }
    const space = spaces.find(item => url.pathname === `/api/chat-spaces/${item.id}`)
    if (space && method === 'PATCH') {
      const body = route.request().postDataJSON()
      expect(body.expectedVersion).toBe(space.version)
      space.version = String(Number(space.version) + 1)
      if (body.title) space.title = body.title
      if ('archived' in body) space.archivedAt = body.archived ? 100 : null
      return route.fulfill({ json: space })
    }
    if (url.pathname === `/api/chat-spaces/${archivedSpace}/tree`) return route.fulfill({ json: archivedTree })
    if (url.pathname.endsWith('/tree')) return route.fulfill({ json: tree })
    if (url.pathname.endsWith(`/threads/${thread}`)) {
      return route.fulfill({
        json: { sessionId: session, sessionTitle: 'Release planning', folderId: root, title: 'Release notes', state: 'RUNNING', version: '0' },
      })
    }
    if (url.pathname.endsWith(`/threads/${secondThread}`)) {
      return route.fulfill({
        json: { sessionId: session, sessionTitle: 'Release planning', folderId: root, title: 'Checklist', state: 'NEEDS_YOU', version: '0' },
      })
    }
    if (url.pathname.endsWith(`/threads/${archivedThread}`)) {
      return route.fulfill({
        json: { sessionId: id(16), sessionTitle: 'Postmortem', folderId: id(15), title: 'Root cause', state: 'NEEDS_YOU', version: '0' },
      })
    }
    if (url.pathname === '/api/harness/interactions') {
      expect(url.searchParams.has('rootThreadId')).toBe(false)
      return route.fulfill({ json: { items: interactions, total: interactions.length, nextCursor: null } })
    }
    if (url.pathname.endsWith('/folders') && method === 'POST') {
      expect(route.request().headers()['idempotency-key']).toMatch(/^[0-9a-f-]{36}$/)
      const body = route.request().postDataJSON() as { name: string; parentId?: string; expectedTreeVersion: string }
      expect(body.expectedTreeVersion).toBe(tree.treeVersion)
      if (body.name === 'Projects') {
        return route.fulfill({
          status: 409,
          contentType: 'application/problem+json',
          body: JSON.stringify({ code: 'FOLDER_NAME_EXISTS', reason: 'FOLDER_NAME_EXISTS', detail: 'Duplicate' }),
        })
      }
      const created = id(nextFolderSeq++)
      tree.treeVersion = String(Number(tree.treeVersion) + 1)
      const node = { id: created, name: body.name, children: [], resources: [] }
      if (body.parentId) {
        const parent = tree.folders.find(folder => folder.id === body.parentId)
        parent?.children.push(node as never)
      } else {
        tree.folders.push(node)
      }
      return route.fulfill({ json: { id: created, treeVersion: tree.treeVersion } })
    }
    const folderMatch = /\/folders\/([0-9a-f-]+)$/.exec(url.pathname)
    if (folderMatch) {
      const targetId = folderMatch[1]!
      const findAndApply = (list: Array<{ id: string; name: string; children: Array<{ id: string; name: string; children: unknown[]; resources: unknown[] }>; resources: unknown[] }>): boolean => {
        const idx = list.findIndex(folder => folder.id === targetId)
        if (idx >= 0) {
          if (method === 'PATCH') {
            const body = route.request().postDataJSON() as { name?: string; parentId?: string | null }
            if (body.name) list[idx]!.name = body.name
            else if ('parentId' in body && body.parentId) {
              const [moved] = list.splice(idx, 1)
              const dest = tree.folders.find(folder => folder.id === body.parentId)
              if (moved) dest?.children.push(moved as never)
            }
          } else if (method === 'DELETE') {
            list.splice(idx, 1)
          }
          return true
        }
        return list.some(folder => findAndApply(folder.children as typeof list))
      }
      if (method === 'DELETE' && targetId === root) {
        return route.fulfill({
          status: 409,
          contentType: 'application/problem+json',
          body: JSON.stringify({ code: 'FOLDER_NOT_EMPTY', reason: 'FOLDER_NOT_EMPTY', detail: 'Not empty' }),
        })
      }
      findAndApply(tree.folders)
      tree.treeVersion = String(Number(tree.treeVersion) + 1)
      return route.fulfill({ json: { treeVersion: tree.treeVersion } })
    }
    if (url.pathname.endsWith(`/resources/CANVAS/${canvas}`) && method === 'PATCH') {
      const body = route.request().postDataJSON()
      expect(body).toMatchObject({ folderId: second, expectedTreeVersion: tree.treeVersion })
      tree.folders[1]!.resources.push(tree.folders[0]!.resources.pop()!)
      tree.treeVersion = String(Number(tree.treeVersion) + 1)
      return route.fulfill({ json: { treeVersion: tree.treeVersion } })
    }
    return route.fulfill({ status: 404, body: `Unhandled ${url.pathname}` })
  })

  return {
    tree,
    interactions,
    pushTreeChange: () => sendWsEvent?.({
      type: 'event', resource: { kind: 'chat-space', id: spaceId }, name: 'tree', data: { treeVersion: tree.treeVersion },
    }),
    pushInteractionChange: (rootId: string) => sendWsEvent?.({
      type: 'event',
      resource: { kind: 'interactions' },
      name: 'changed',
      data: { rootThreadId: rootId },
    }),
  }
}

test('opening a drawer item gives the pane picker focus and returns to the sidebar trigger on Escape', async ({ page }) => {
  await setup(page)
  await page.setViewportSize({ width: 390, height: 900 })
  await page.goto(path)
  const trigger = page.getByRole('button', { name: 'Open sidebar' })
  await trigger.click()
  await page.getByRole('treeitem', { name: 'Diagram' }).click()
  await expect(page.locator('.workspace-main')).not.toHaveAttribute('inert')
  await trigger.click()
  await page.getByRole('treeitem', { name: 'Diagram' }).click()
  const picker = page.getByRole('dialog', { name: 'Open in pane' })
  await expect(picker).toBeVisible()
  await expect(picker.locator(':focus')).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(picker).toBeHidden()
  await expect(trigger).toBeFocused()
})

test('responsive sidebar drawer, collapse rail, resize and acceptance screenshots', async ({ page }) => {
  await setup(page)
  for (const width of [1440, 1024, 390, 320]) {
    await page.setViewportSize({ width, height: 900 })
    await page.goto(path)
    if (width <= 390) {
      await page.getByRole('button', { name: 'Open sidebar' }).click()
      await expect(page.locator('.workspace-shell')).toHaveAttribute('data-drawer', 'true')
    }
    await expect(page.getByRole('treeitem', { name: 'Projects' })).toBeVisible()
    await page.screenshot({ path: `../reports/r130-shell/workspace-${width}.png`, animations: 'disabled' })
    if (width <= 390) {
      await page.keyboard.press('Escape')
      await expect(page.getByRole('treeitem', { name: 'Projects' })).toBeHidden()
      await expect(page.locator('.workspace-main')).not.toHaveAttribute('inert')
      await expect(page.getByRole('button', { name: 'Open sidebar' })).toBeFocused()
    }
  }
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto(path)
  const separator = page.getByRole('separator', { name: 'Resize sidebar' })
  await separator.focus()
  await separator.press('ArrowRight')
  await expect(separator).toHaveAttribute('aria-valuenow', '280')
  await separator.dblclick()
  await expect(separator).toHaveAttribute('aria-valuenow', '264')
  await page.getByRole('button', { name: 'Close sidebar' }).click()
  await expect(page.locator('.workspace-rail')).toBeVisible()
  await page.getByRole('button', { name: 'Open sidebar' }).click()
  await expect(page.locator('.workspace-sidebar')).toBeVisible()
})

// Fullscreen removes sidebar controls without discarding layout; a space switch reloads only that space's width.
test('retains sidebar layout through fullscreen and isolates width across spaces', async ({ page }) => {
  await setup(page)
  await page.goto(path)
  const sidebar = page.locator('.workspace-sidebar')
  const rail = page.locator('.workspace-rail')
  const separator = page.getByRole('separator', { name: 'Resize sidebar' })
  await page.getByRole('tab', { name: 'Status' }).click()
  await separator.press('ArrowRight')
  await page.getByRole('button', { name: 'Close sidebar' }).click()
  await expect(rail).toBeVisible()

  await page.getByRole('button', { name: 'Fullscreen', exact: true }).click()
  await expect(sidebar).toHaveCount(0)
  await expect(rail).toHaveCount(0)
  await page.getByRole('button', { name: 'Exit fullscreen' }).click()
  await expect(rail).toBeVisible()
  await rail.getByRole('button', { name: 'Open sidebar' }).click()
  await expect(separator).toHaveAttribute('aria-valuenow', '280')
  await expect(page.getByRole('tab', { name: 'Status' })).toHaveAttribute('aria-selected', 'true')

  const spaceTrigger = page.locator('.workspace-space-trigger')
  await spaceTrigger.click()
  await page.getByRole('menuitem', { name: 'Support' }).click()
  await expect(spaceTrigger).toHaveText('Support')
  await expect(separator).toHaveAttribute('aria-valuenow', '264')
  await spaceTrigger.click()
  await page.getByRole('menuitem', { name: 'Studio' }).click()
  await expect(spaceTrigger).toHaveText('Studio')
  await expect(separator).toHaveAttribute('aria-valuenow', '280')
})

test('creates root and child folders inline, handles errors, renames with F2 and deletes', async ({ page }) => {
  await setup(page)
  await page.goto(path)

  // Root inline folder: Save/Cancel visible immediately, Cancel/outside click do not POST or steal focus, Enter/Save submits
  await page.getByRole('button', { name: 'New folder' }).click()
  const emptyInput = page.getByRole('textbox', { name: 'New folder' })
  await expect(emptyInput).toBeFocused()
  await expect(page.getByRole('button', { name: 'Cancel', exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: 'Save', exact: true })).toBeVisible()
  await emptyInput.press('Enter')
  await expect(page.getByRole('alert')).toHaveText('Enter a name.')
  await emptyInput.press('Escape')
  await expect(page.getByRole('textbox', { name: 'New folder' })).toHaveCount(0)

  // Clicking outside cancels unsubmitted creation without stealing focus
  await page.getByRole('button', { name: 'New folder' }).click()
  const dismissInput = page.getByRole('textbox', { name: 'New folder' })
  await dismissInput.fill('Unsaved')
  const filterInput = page.getByPlaceholder('Filter by name')
  await filterInput.click()
  await expect(page.getByRole('textbox', { name: 'New folder' })).toHaveCount(0)
  await page.waitForTimeout(50)
  await expect(filterInput).toBeFocused()

  // Root inline create with 409 duplicate recovery and Save button
  await page.getByRole('button', { name: 'New folder' }).click()
  const input = page.getByRole('textbox', { name: 'New folder' })
  await input.fill('Projects')
  await page.getByRole('button', { name: 'Save', exact: true }).click()
  await expect(page.getByRole('alert')).toHaveText('This name already exists.')
  await expect(input).toHaveValue('Projects')
  await input.fill('Notes')
  await input.press('Enter')

  // Child folder inline create via row action menu
  const notesRow = page.getByRole('treeitem', { name: 'Notes', exact: true })
  await notesRow.hover()
  await page.getByRole('button', { name: 'Actions for Notes' }).click()
  await page.getByRole('menuitem', { name: 'New folder' }).click()
  const childInput = page.getByRole('textbox', { name: 'New folder' })
  await childInput.fill('Drafts')
  await childInput.press('Enter')
  const draftsRow = page.getByRole('treeitem', { name: 'Drafts', exact: true })
  await expect(draftsRow).toHaveAttribute('aria-level', '2')

  // Delete non-empty error keeps row, deleting empty succeeds
  await notesRow.press('F2')
  const rename = page.getByRole('textbox', { name: 'Rename Notes' })
  await rename.fill('Specs')
  await rename.press('Enter')
  await expect(page.getByRole('treeitem', { name: 'Specs' })).toBeVisible()

  await draftsRow.press('Delete')
  await page.getByRole('alertdialog').getByRole('button', { name: 'Confirm' }).click()
  await expect(draftsRow).toHaveCount(0)

  const projectsRow = page.getByRole('treeitem', { name: 'Projects', exact: true })
  await projectsRow.press('Delete')
  await page.getByRole('alertdialog').getByRole('button', { name: 'Confirm' }).click()
  await expect(page.getByRole('alertdialog')).toContainText('The folder is not empty.')
  await page.getByRole('alertdialog').getByRole('button', { name: 'Cancel' }).click()
})

test('keeps the Thread rename draft after a retryable serialization conflict', async ({ page }) => {
  const harness = await setup(page)
  const item = harness.tree.folders[0]!.resources[0]!.threads![0]!
  const attempts: Array<{ title: string; expectedVersion: string }> = []
  await page.route(`**/api/chat-spaces/${spaceId}/threads/${thread}`, route => {
    expect(route.request().method()).toBe('PATCH')
    const body = route.request().postDataJSON() as typeof attempts[number]
    attempts.push(body)
    if (attempts.length === 1) {
      harness.tree.folders[1]!.name = 'Updated concurrently'
      return route.fulfill({ status: 409, contentType: 'application/problem+json',
        body: JSON.stringify({ code: 'conflict', reason: 'THREAD_RENAME_RETRY' }) })
    }
    item.title = body.title
    item.version = '1'
    return route.fulfill({ json: { sessionId: session, sessionTitle: 'Release planning', folderId: root,
      title: item.title, state: 'RUNNING', version: item.version } })
  })
  await page.goto(path)
  await page.getByRole('treeitem', { name: 'Release planning' }).click()
  await page.getByRole('treeitem', { name: 'Release notes' }).press('F2')
  const input = page.getByRole('textbox', { name: 'Rename Release notes' })
  await input.fill('Updated release notes')
  await input.press('Enter')
  await expect(page.getByRole('alert')).toHaveText('The workspace changed. Review and try again.')
  await expect(page.getByRole('treeitem', { name: 'Updated concurrently' })).toBeVisible()
  await expect(input).toHaveValue('Updated release notes')
  expect(attempts).toHaveLength(1)
  await input.press('Enter')
  await expect(page.getByRole('treeitem', { name: 'Updated release notes' })).toBeVisible()
  expect(attempts).toEqual(Array.from({ length: 2 }, () => ({ title: 'Updated release notes', expectedVersion: '0' })))
})

for (const kind of ['folder', 'canvas'] as const) {
  test(`reconfirms ${kind} creation after CAS rejection and replays a lost receipt after tree refresh`, async ({ page }) => {
    const harness = await setup(page)
    const attempts: Array<{ key: string | undefined; body: string | null }> = []
    const created = id(81)
    const title = 'Created once'
    await page.route(`**/api/chat-spaces/${spaceId}/${kind === 'folder' ? 'folders' : 'canvases'}`, route => {
      const request = route.request()
      attempts.push({ key: request.headers()['idempotency-key'], body: request.postData() })
      const body = request.postDataJSON()
      if (attempts.length === 1) {
        // Another writer advances the tree before the first request reaches the CAS check.
        expect(body.expectedTreeVersion).toBe('1')
        harness.tree.treeVersion = '2'
        harness.tree.folders[1]!.name = 'Renamed by another writer'
        return route.fulfill({ status: 409, contentType: 'application/problem+json', body: JSON.stringify({ code: 'version_conflict' }) })
      }
      const receipt = { id: created, kind: kind.toUpperCase(), treeVersion: '3' }
      if (attempts.length === 2) {
        expect(attempts[1]!.key).toBeTruthy()
        expect(attempts[1]!.key).not.toBe(attempts[0]!.key)
        expect(body).toEqual(kind === 'folder'
          ? { parentId: root, name: title, expectedTreeVersion: '2' }
          : { folderId: root, title, expectedTreeVersion: '2' })
        harness.tree.treeVersion = receipt.treeVersion
        if (kind === 'folder') harness.tree.folders[0]!.children.push({ id: created, name: title, children: [], resources: [] } as never)
        else harness.tree.folders[0]!.resources.push({ id: created, title, kind: 'CANVAS' })
        return route.abort('failed')
      }
      // Replay is checked before CAS by the real endpoint.
      expect(attempts).toHaveLength(3)
      expect(attempts[2]).toEqual(attempts[1])
      return route.fulfill({ json: receipt })
    })
    await page.goto(path)
    await page.getByRole('treeitem', { name: 'Projects', exact: true }).hover()
    await page.getByRole('button', { name: 'Actions for Projects' }).click()
    await page.getByRole('menuitem', { name: `New ${kind}` }).click()
    const input = page.getByRole('textbox', { name: kind === 'folder' ? 'New folder' : 'Name', exact: true })
    await input.fill(title)
    await input.press('Enter')
    await expect(page.getByRole('alert')).toHaveText('The workspace changed. Review and try again.')
    await expect(page.getByRole('treeitem', { name: 'Renamed by another writer' })).toBeVisible()
    expect(attempts).toHaveLength(1)
    await expect(input).toBeEditable()
    await page.getByRole('button', { name: kind === 'folder' ? 'Save' : 'Confirm', exact: true }).click()
    await expect(page.getByRole('alert')).toContainText('No confirmation received.')
    await expect(input).not.toBeEditable()
    await expect(page.getByRole('button', { name: 'Cancel', exact: true })).toBeVisible()
    if (kind === 'folder') {
      // Misclicking outside must not cancel or drop the frozen creation payload/key.
      const filterInput = page.getByPlaceholder('Filter by name')
      await filterInput.click()
      await expect(page.getByRole('button', { name: 'Retry creation' })).toBeVisible()
      await expect(input).toHaveValue(title)
      await page.waitForTimeout(50)
      await expect(filterInput).toBeFocused()
    }

    harness.pushTreeChange()
    await expect(page.getByRole('treeitem', { name: title })).toBeVisible()
    expect(attempts).toHaveLength(2)
    await page.getByRole('button', { name: 'Retry creation' }).click()
    await expect(input).toHaveCount(0)
    await expect(page.getByRole('treeitem', { name: title })).toHaveCount(1)
    if (kind === 'canvas') await expect(page.getByTestId('canvas')).toBeVisible()
  })
}

test('switches, creates, renames, archives and restores Chat Spaces', async ({ page }) => {
  await setup(page)
  await page.goto(path)
  const trigger = page.locator('.workspace-space-trigger')
  await trigger.click()
  await page.getByRole('menuitem', { name: 'Support' }).click()
  await expect(trigger).toHaveText('Support')
  await trigger.click()
  await page.getByRole('menuitem', { name: 'New Chat Space' }).click()
  await page.getByRole('dialog').getByRole('textbox').fill('Research')
  await page.getByRole('dialog').getByRole('button', { name: 'Confirm' }).click()
  await expect(trigger).toHaveText('Research')
  await trigger.click()
  await page.getByRole('menuitem', { name: 'Research' }).press('F2')
  await page.getByRole('textbox', { name: 'Rename Research' }).fill('Lab')
  await page.getByRole('textbox', { name: 'Rename Research' }).press('Enter')
  await expect(trigger).toHaveText('Lab')
  await trigger.click()
  await page.getByRole('menuitem', { name: 'Archive current space' }).click()
  await expect(trigger).toHaveText('Studio')
  await trigger.click()
  await page.getByRole('menuitem', { name: 'Archived' }).click()
  await page.getByRole('menuitem', { name: 'Lab' }).click()
  await expect(trigger).toHaveText('Lab')
})

test('refreshes inbox via WebSocket, deduplicates roots and switches to archived space on click', async ({ page }) => {
  const { interactions, pushInteractionChange } = await setup(page)
  await page.goto(path)
  const inbox = page.getByRole('button', { name: 'Pending interactions' })
  await expect(inbox).toHaveText('1')

  // Simulate WS interactions changed pushing an archived-space and background-task interaction
  interactions.push(
    {
      type: 'INPUT',
      toolInvocationId: id(24),
      threadId: archivedThread,
      rootThreadId: archivedThread,
      sessionId: id(16),
      toolCallId: 'call-3',
      toolName: 'question',
      argumentsJson: '{}',
      createdAt: 5,
      owner: { kind: 'CHAT_SPACE', id: archivedSpace, title: 'Old Space' },
    },
    {
      type: 'INPUT',
      toolInvocationId: id(25),
      threadId: backgroundThread,
      rootThreadId: backgroundThread,
      sessionId: id(17),
      toolCallId: 'call-4',
      toolName: 'question',
      argumentsJson: '{}',
      createdAt: 9,
      owner: { kind: 'SYSTEM', id: id(18), title: '' },
    },
  )
  pushInteractionChange(archivedThread)
  await expect(inbox).toHaveText('3')

  await inbox.click()
  const panel = page.getByRole('region', { name: 'Pending interactions' })
  await expect(panel.getByRole('button')).toHaveCount(3)
  await expect(panel.getByRole('button', { name: /Background task/ })).toBeDisabled()
  await panel.getByRole('button', { name: 'Root cause Old Space' }).click()
  await expect(page.locator('.workspace-space-trigger')).toHaveText('Old Space')
  await expect(page.getByTestId('thread')).toHaveText(archivedThread)
})

test('moves a canvas with native drag', async ({ page }) => {
  await setup(page)
  await page.goto(path)
  const diagram = page.getByRole('treeitem', { name: 'Diagram' })
  await diagram.dragTo(page.getByRole('treeitem', { name: 'Archive' }))
  await expect(page.locator(`[data-tree-row="${second}"]`)).toHaveAttribute('aria-expanded', 'true')
  await expect(diagram).toBeVisible()
})

test('moves a folder with touch long press', async ({ browser }) => {
  const context = await browser.newContext({ hasTouch: true, viewport: { width: 1024, height: 900 } })
  const page = await context.newPage()
  await setup(page)
  await page.goto(path)
  const cdp = await context.newCDPSession(page)
  const archive = page.getByRole('treeitem', { name: 'Archive', exact: true })
  const projects = page.getByRole('treeitem', { name: 'Projects', exact: true })
  const from = (await archive.boundingBox())!
  const to = (await projects.boundingBox())!

  const x1 = Math.round(from.x + from.width / 2), y1 = Math.round(from.y + from.height / 2)
  const x2 = Math.round(to.x + to.width / 2), y2 = Math.round(to.y + to.height / 2)
  await cdp.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x: x1, y: y1, id: 1 }] })
  await page.waitForTimeout(430)
  await expect(archive).toHaveAttribute('data-tree-dragging', '')
  await cdp.send('Input.dispatchTouchEvent', { type: 'touchMove', touchPoints: [{ x: x2, y: y2, id: 1 }] })
  await expect(projects).toHaveAttribute('data-tree-drop', 'into')
  await cdp.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] })
  await expect(archive).toHaveAttribute('aria-level', '2')
  await context.close()
})

test('verifies deep link, status grouping, open flow deduplication, unsent confirmation and openBeside', async ({ page }) => {
  await setup(page)
  await page.goto(`${path}?thread=${thread}`)
  await expect(page.getByTestId('thread')).toHaveText(thread)

  // Status view shows current space groups
  await page.getByRole('tab', { name: 'Status' }).click()
  await expect(page.getByRole('heading', { name: 'Needs you' })).toBeVisible()
  await expect(page.getByRole('heading', { name: 'Running' })).toBeVisible()

  // Split right -> open Checklist directly in clean right draft, then fill left? No: fill right draft first
  await page.getByRole('button', { name: 'Split right' }).click()
  await page.getByRole('textbox', { name: 'Draft text' }).fill('Unsent')

  // Open Release notes into right pane -> Picker selects active right pane -> confirms unsent -> moves Thread without duplicating
  await page.getByRole('button', { name: 'Release notes Release planning', exact: true }).click()
  await page.keyboard.press('Enter')
  await expect(page.getByRole('alertdialog', { name: 'Discard unsent input?' })).toBeVisible()
  await page.getByRole('alertdialog').getByRole('button', { name: 'Confirm' }).click()
  await expect(page.getByTestId('thread')).toHaveCount(1)
  await expect(page.getByTestId('thread')).toHaveText(thread)
  await expect(page.getByRole('textbox', { name: 'Draft text' })).toHaveValue('')

  // Clicking Checklist in Status tab opens PanePicker because right pane is focused; press 'a' to open in left clean draft
  await page.getByRole('button', { name: 'Checklist Release planning', exact: true }).click()
  await page.keyboard.press('a')
  await expect(page.getByTestId('thread')).toHaveCount(2)

  // openBeside from a pane with no room to split shows a close-pane notice; closing one pane lets openBeside succeed
  await page.getByLabel('Checklist').getByRole('button', { name: 'Split down' }).click()
  await page.getByRole('button', { name: 'Open beside' }).click()
  const noRoomNotice = page.getByRole('dialog', { name: 'Close a pane before opening another' })
  await expect(noRoomNotice).toBeVisible()
  await noRoomNotice.getByRole('button', { name: 'Close' }).click()
  await page.getByLabel('Checklist').getByRole('button', { name: 'Close pane' }).click()
  await page.getByRole('button', { name: 'Open beside' }).click()
  await expect(page.getByTestId('canvas')).toBeVisible()
})

test('inline new folder actions remain touch-sized and contained on narrow touch viewports', async ({ browser }) => {
  const context = await browser.newContext({ hasTouch: true, viewport: { width: 390, height: 844 } })
  const page = await context.newPage()
  await setup(page)
  await page.goto(path)

  await page.getByRole('button', { name: 'Open sidebar' }).tap()
  await page.getByRole('button', { name: 'New folder' }).tap()

  const input = page.getByRole('textbox', { name: 'New folder' })
  const cancel = page.getByRole('button', { name: 'Cancel', exact: true })
  const save = page.getByRole('button', { name: 'Save', exact: true })
  await expect(input).toBeVisible()
  await expect(cancel).toBeVisible()
  await expect(save).toBeVisible()

  const sidebarBox = (await page.locator('.workspace-sidebar').boundingBox())!
  for (const control of [input, cancel, save]) {
    const box = (await control.boundingBox())!
    expect(box.height).toBeGreaterThanOrEqual(44)
    expect(box.x).toBeGreaterThanOrEqual(sidebarBox.x - 1)
    expect(box.x + box.width).toBeLessThanOrEqual(sidebarBox.x + sidebarBox.width + 1)
  }
  expect((await cancel.boundingBox())!.width).toBeGreaterThanOrEqual(44)
  expect((await save.boundingBox())!.width).toBeGreaterThanOrEqual(44)

  await input.fill('MobileDir')
  await save.tap()
  await expect(page.getByRole('treeitem', { name: 'MobileDir', exact: true })).toBeVisible()
  await context.close()
})

test('reopening the currently displayed Thread in a single pane skips PanePicker and preserves binding', async ({ page }) => {
  await setup(page)
  await page.goto(`${path}?thread=${thread}`)
  await expect(page.getByTestId('thread')).toHaveText(thread)

  // Mark the displayed Thread element so any remount/rebind would wipe the marker
  await page.getByTestId('thread').evaluate((el) => el.setAttribute('data-preserved', 'yes'))

  // Reopen the same Thread (Release notes) from Directory and Status in a single pane
  await page.getByRole('treeitem', { name: 'Release planning' }).click()
  await page.getByRole('treeitem', { name: 'Release notes' }).click()
  await expect(page.getByRole('dialog', { name: 'Open in pane' })).toHaveCount(0)
  await expect(page.getByRole('alertdialog')).toHaveCount(0)
  await expect(page.getByTestId('thread')).toHaveAttribute('data-preserved', 'yes')

  await page.getByRole('tab', { name: 'Status' }).click()
  await page.getByRole('button', { name: 'Release notes Release planning', exact: true }).click()
  await expect(page.getByRole('dialog', { name: 'Open in pane' })).toHaveCount(0)
  await expect(page.getByTestId('thread')).toHaveAttribute('data-preserved', 'yes')
})
