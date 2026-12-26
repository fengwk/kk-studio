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

  test('renders controlled upload progress and transitions to ready', async ({ page }, testInfo) => {
    await page.locator('input[type="file"]').setInputFiles(textFile('progress.txt'))

    const attachment = page.locator('[role="listitem"][data-filename="progress.txt"]')
    await expect(attachment).toHaveClass(/is-uploading/)
    await expect(attachment.locator('.attachment-reference-status')).toHaveText('Uploading… 42%')
    await expect(attachment.locator('.attachment-reference-route')).toHaveText('Transfer · P2P')
    await page.screenshot({ path: testInfo.outputPath('transfer-route.png') })
    expect(await attachment.locator('.attachment-reference-progress > span').evaluate((el) => (el as HTMLElement).style.width))
      .toBe('42%')

    await page.evaluate(() => window.completeProgressTempUpload?.())
    await expect(attachment).toHaveClass(/is-ready/)
    await expect(attachment.locator('.attachment-reference-progress')).toHaveCount(0)
  })

  test('cancels an in-flight upload when removed from the strip', async ({ page }) => {
    await page.locator('input[type="file"]').setInputFiles(textFile('progress.txt'))

    const attachment = page.locator('[role="listitem"][data-filename="progress.txt"]')
    await expect(attachment).toHaveClass(/is-uploading/)
    await expect(page.locator('.composer-pill')).toHaveCount(1)

    await attachment.getByRole('button', { name: 'Remove attachment progress.txt' }).click()
    await expect(attachment).toHaveCount(0)
    await expect(page.locator('.composer-pill')).toHaveCount(0)
    expect(await page.evaluate(() => window.tempUploadCalls[0]?.aborted)).toBe(true)

    await page.evaluate(() => window.completeProgressTempUpload?.())
    await expect(page.locator('[role="listitem"]')).toHaveCount(0)
  })

  test('opens a Temp image thumbnail at its original resolution in the lightbox', async ({ page }) => {
    await page.locator('input[type="file"]').setInputFiles({
      name: 'preview.svg',
      mimeType: 'image/svg+xml',
      buffer: Buffer.from('<svg xmlns="http://www.w3.org/2000/svg" width="800" height="400"><rect width="800" height="400" fill="teal"/></svg>'),
    })

    const preview = page.getByRole('button', { name: 'Preview preview.svg' })
    const thumbnail = preview.locator('img')
    await expect(thumbnail).toBeVisible()
    await expect(thumbnail).toHaveJSProperty('naturalWidth', 800)
    const url = await thumbnail.getAttribute('src')
    expect(url).toMatch(/^blob:/)

    await preview.click()
    const dialog = page.getByRole('dialog', { name: 'Preview preview.svg' })
    await expect(dialog.locator('img')).toHaveAttribute('src', url!)
    await expect(dialog.locator('img')).toHaveJSProperty('naturalWidth', 800)
    await page.keyboard.press('Escape')
    await expect(dialog).toHaveCount(0)
    await expect(preview).toBeFocused()
  })

  test('renders the offline TempFileError status and succeeds on retry with the same operation id', async ({ page }) => {
    await page.locator('input[type="file"]').setInputFiles(textFile('offline.txt'))

    const attachment = page.locator('[role="listitem"][data-filename="offline.txt"]')
    await expect(attachment).toHaveClass(/is-failed/)
    await expect(attachment.locator('.attachment-reference-status')).toHaveText('Offline')

    await attachment.getByRole('button', { name: 'Retry uploading offline.txt' }).click()
    await expect(attachment).toHaveClass(/is-ready/)
    await expect(attachment.locator('.attachment-reference-route')).toHaveText('Transfer · Relay')

    const calls = await page.evaluate(() => window.tempUploadCalls)
    expect(calls).toHaveLength(2)
    expect(calls[0]?.operationId).toBe(calls[1]?.operationId)
    expect(calls[0]?.reconcile).toBe(false)
    expect(calls[1]?.reconcile).toBe(true)
  })

  test('renders expired TempFileError as unavailable', async ({ page }) => {
    await page.locator('input[type="file"]').setInputFiles(textFile('expired.txt'))

    const attachment = page.locator('[role="listitem"][data-filename="expired.txt"]')
    await expect(attachment).toHaveClass(/is-failed/)
    await expect(attachment.locator('.attachment-reference-status')).toHaveText('Resource unavailable')
  })

  test('isolates draft and aborts in-flight uploads when switching sessions', async ({ page }) => {
    const editor = page.locator('.composer-editor')
    await editor.click()
    await page.keyboard.type('session a draft')
    await page.locator('input[type="file"]').setInputFiles(textFile('progress.txt'))

    const attachment = page.locator('[role="listitem"][data-filename="progress.txt"]')
    await expect(attachment).toHaveClass(/is-uploading/)
    await expect(page.locator('.composer-pill')).toHaveCount(1)

    await page.click('#switch-session-btn')
    await expect(attachment).toHaveCount(0)
    await expect(page.locator('.composer-pill')).toHaveCount(0)
    await expect(editor).toHaveText('')
    expect(await page.evaluate(() => window.tempUploadCalls[0]?.aborted)).toBe(true)

    await page.evaluate(() => window.completeProgressTempUpload?.())
    await expect(page.locator('[role="listitem"]')).toHaveCount(0)
  })

  test('shows uploadPlacementUnavailable toast when no Environment placement is available', async ({ page }) => {
    await page.uncheck('#placement-toggle')
    await page.locator('input[type="file"]').setInputFiles(textFile('blocked.txt'))

    const alert = page.getByRole('alert')
    await expect(alert).toContainText('blocked.txt')
    await expect(alert).toContainText('The session’s Environment is unavailable for uploads')
    await expect(page.locator('[role="listitem"]')).toHaveCount(0)
    await expect(page.locator('.composer-pill')).toHaveCount(0)
  })
})
