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

  at('stale-save-on-b')
  const stale = page.waitForResponse(response =>
    response.url() === b + item && response.request().method() === 'PATCH')
  // An earlier invalidation from A must not count as the conflict refresh.
  const [conflict, refresh] = await Promise.all([
    stale,
    stale.then(() => page.waitForRequest(request => request.url() === b + path && request.method() === 'GET')),
    dialog.getByRole('button', { name: 'Save' }).click(),
  ])
  expect(conflict.request().postDataJSON()).toMatchObject({ expectedVersion: initial.version, title: 'Draft on B' })
  expect(conflict.status()).toBe(409)
  expect((await conflict.json()).code).toBe('version_conflict')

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
