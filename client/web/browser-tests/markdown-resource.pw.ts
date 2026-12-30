import { readFile } from 'node:fs/promises'
import { expect, test } from './fixture'

test('downloads the Markdown file resource with its original bytes and filename', async ({ page }) => {
  const token = '12345678-1234-1234-1234-123456789abc'
  const body = Buffer.from('A note from the resource stream.\n')
  await page.route(url => url.pathname === '/api/harness/files', async route => {
    const { searchParams } = new URL(route.request().url())
    expect(route.request().method()).toBe('GET')
    expect(searchParams.get('fileToken')).toBe(token)
    expect(searchParams.get('download')).toBe('true')
    await route.fulfill({ contentType: 'text/plain', body })
  })

  await page.goto(`/browser-tests/markdown-table-harness.html?locale=en-US&resource=${token}`)
  const [download] = await Promise.all([
    page.waitForEvent('download'),
    page.getByRole('button', { name: 'Download', exact: true }).click(),
  ])
  expect(download.suggestedFilename()).toBe('notes.txt')
  expect(await readFile(await download.path())).toEqual(body)
})
