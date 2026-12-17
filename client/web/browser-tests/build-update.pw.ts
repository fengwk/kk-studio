import { readFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { test, expect } from './fixture'

const packageJson = JSON.parse(readFileSync(
  path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../package.json'),
  'utf8',
)) as { version: string }
const HARNESS = '/browser-tests/build-update-harness.html'

test('Studio build mismatch stops reconnecting, keeps the refresh prompt through provider toggles, and refreshes', async ({ page }, testInfo) => {
  await page.goto(HARNESS)
  await page.waitForFunction(() => window.__buildChannelCount?.() === 1)

  const connectionUrl = new URL(await page.evaluate(() => window.__buildConnectionUrls[0]!))
  expect(connectionUrl.pathname).toBe('/ws/client')
  expect(connectionUrl.searchParams.get('build')).toBe(packageJson.version)

  await page.evaluate(() => window.__forceBuildMismatch())
  const prompt = page.getByRole('alert')
  await expect(prompt).toContainText('A new Studio version is available. Refresh this page to continue.')
  const refresh = page.getByRole('button', { name: 'Refresh' })
  await expect(refresh).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('build-update-prompt.png') })

  await page.evaluate(() => window.__toggleBuildEvents())
  await page.waitForFunction(() => window.__buildEventsEnabled === false)
  await page.evaluate(() => window.__toggleBuildEvents())
  await page.waitForFunction(() => window.__buildEventsEnabled === true)
  await expect(prompt).toBeVisible()
  expect(await page.evaluate(() => window.__buildChannelCount())).toBe(1)

  await refresh.click()
  await expect(page.getByRole('alert')).toHaveCount(0)
})
