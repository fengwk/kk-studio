import { randomUUID } from 'node:crypto'
import { at, runBrowser } from './chat-space-browser.mjs'

await runBrowser(async ({ config, expect, newContext, setSession }) => {
  const { a, b, owner, space, agentId, environmentId } = config
  const writer = await newContext()
  const editor = await newContext()
  await setSession(writer, a, config.tokenA)
  await setSession(editor, b, config.tokenB)
  const path = `/api/chat-spaces/${space}/schedules`
  const headers = { Origin: a, 'X-Studio-Account': owner }

  at('create-paused')
  const created = await writer.request.post(a + path, {
    headers: { ...headers, 'Idempotency-Key': randomUUID() },
    data: {
      title: 'Original', message: 'Fixture only', enabled: false, agentId, timeZone: 'UTC',
      trigger: { type: 'REPEAT', frequency: 'DAILY', time: '09:00', catchUpMinutes: 10 },
      target: { type: 'NEW_SESSION', environmentId, workspaceMode: 'EXISTING', cwd: '/work' },
    },
  })
  expect(created.status()).toBe(200)
  const initial = await created.json()
  expect(initial).toMatchObject({ ownerUserId: owner, enabled: false, version: '1' })
  const item = `${path}/${initial.id}`

  at('edit-on-b')
  const page = await editor.newPage()
  await page.goto(`${b}/spaces/${space}`)
  await page.getByRole('tab', { name: 'Schedules' }).click()
  const edit = page.getByRole('button', { name: 'Edit schedule' })
  await edit.click()
  const dialog = page.getByRole('dialog', { name: 'Edit schedule' })
  const title = dialog.getByRole('textbox', { name: 'Title' })
  await expect(title).toHaveValue(initial.title)
  await title.fill('Draft on B')

  at('save-on-a')
  const saved = await writer.request.patch(a + item, {
    headers, data: { expectedVersion: initial.version, title: 'Saved on A' },
  })
  expect(saved.status()).toBe(200)
  const latest = await saved.json()
  expect(latest).toMatchObject({ id: initial.id, title: 'Saved on A', enabled: false, version: '2' })

  at('stale-save-click-on-b')
  // Arm both listeners before clicking. Gate on the response event itself, not
  // a later promise continuation or the completion of an earlier GET from A.
  let conflictSeen = false
  const stale = page.waitForResponse(response => {
    if (response.url() !== b + item || response.request().method() !== 'PATCH') return false
    expect(response.status()).toBe(409)
    conflictSeen = true
    at('stale-save-get-on-b')
    return true
  })
  const [refresh] = await Promise.all([
    page.waitForRequest(request => conflictSeen && request.url() === b + path && request.method() === 'GET'),
    stale.then(async conflict => {
      expect(conflict.request().postDataJSON()).toMatchObject({ expectedVersion: initial.version, title: 'Draft on B' })
      expect((await conflict.json()).code).toBe('version_conflict')
    }),
    dialog.getByRole('button', { name: 'Save' }).click().then(() => {
      if (!conflictSeen) at('stale-save-patch-on-b')
    }),
  ])

  at('verify-refresh')
  const refreshed = await refresh.response()
  expect(refreshed.status()).toBe(200)
  expect(await refreshed.json()).toEqual([latest])
  await expect(dialog.getByRole('alert')).toContainText('This schedule changed. Your edits are still here.')
  await expect(title).toHaveValue('Draft on B')
  await dialog.getByRole('button', { name: 'Cancel' }).click()
  await expect(page.getByRole('article').getByText(latest.title, { exact: true })).toBeVisible()
  await edit.click()
  await expect(title).toHaveValue(latest.title)

  at('read-back-on-a')
  const persisted = await writer.request.get(a + path)
  expect(persisted.status()).toBe(200)
  expect(await persisted.json()).toEqual([latest])
})
