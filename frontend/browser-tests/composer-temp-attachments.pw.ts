import { test, expect, type Page } from './fixture'

const textFile = (name: string) => ({
  name,
  mimeType: 'text/plain',
  buffer: Buffer.from('temporary attachment'),
})

async function openComposer(page: Page) {
  await page.goto('/browser-tests/composer-temp-harness.html')
  await expect(page.locator('.composer-editor')).toBeVisible()
}

test.describe('Temp Composer uploads', () => {
  test.beforeEach(async ({ page }) => {
    await openComposer(page)
  })

  test('renders controlled upload progress and transitions to ready', async ({ page }) => {
    await page.locator('input[type="file"]').setInputFiles(textFile('progress.txt'))

    const attachment = page.locator('[role="listitem"][data-filename="progress.txt"]')
    await expect(attachment).toHaveClass(/is-uploading/)
    await expect(attachment.locator('.attachment-reference-status')).toHaveText('Uploading… 42%')
    expect(await attachment.locator('.attachment-reference-progress > span').evaluate((el) => (el as HTMLElement).style.width))
      .toBe('42%')

    await page.evaluate(() => window.completeProgressTempUpload?.())
    await expect(attachment).toHaveClass(/is-ready/)
    await expect(attachment.locator('.attachment-reference-progress')).toHaveCount(0)
  })

  test('renders the offline TempFileError status', async ({ page }) => {
    await page.locator('input[type="file"]').setInputFiles(textFile('offline.txt'))

    const attachment = page.locator('[role="listitem"][data-filename="offline.txt"]')
    await expect(attachment).toHaveClass(/is-failed/)
    await expect(attachment.locator('.attachment-reference-status')).toHaveText('Offline')
  })

  test('renders expired TempFileError as unavailable', async ({ page }) => {
    await page.locator('input[type="file"]').setInputFiles(textFile('expired.txt'))

    const attachment = page.locator('[role="listitem"][data-filename="expired.txt"]')
    await expect(attachment).toHaveClass(/is-failed/)
    await expect(attachment.locator('.attachment-reference-status')).toHaveText('Resource unavailable')
  })
})
