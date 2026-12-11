import { expect, test } from './fixture'

test('owner capability blocks attachments and Local Agent send at desktop and mobile sizes', async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto('/browser-tests/composer-owner-gating-harness.html')
  const editor = page.getByRole('textbox', { name: 'Send a message to AI' })
  await expect(editor).toBeVisible()
  await editor.fill('Owner capability check')
  await expect(page.getByRole('button', { name: 'Send message' })).toBeDisabled()
  await expect(page.getByRole('status')).toContainText('Upgrade this Environment’s Daemon to use Local Agent.')

  await page.getByRole('button', { name: 'Open commands' }).click()
  const upload = page.getByRole('option', { name: /^upload\b/i })
  await expect(upload).toBeDisabled()
  await expect(upload).toContainText('Upgrade this Environment’s Daemon to upload attachments')
  await page.screenshot({ path: testInfo.outputPath('attachments-unavailable-1440x900.png') })
  await page.keyboard.press('Escape')
  await page.screenshot({ path: testInfo.outputPath('owner-capability-desktop-1440x900.png') })

  await page.setViewportSize({ width: 390, height: 844 })
  await expect(editor).toBeVisible()
  await expect(page.getByRole('button', { name: 'Send message' })).toBeDisabled()
  await expectNoHorizontalOverflow(page)
  await page.screenshot({ path: testInfo.outputPath('owner-capability-mobile-390x844.png') })
  await page.getByRole('button', { name: 'Open commands' }).click()
  await expect(upload).toBeDisabled()
  await expectNoHorizontalOverflow(page)
  await page.screenshot({ path: testInfo.outputPath('attachments-unavailable-390x844.png') })
})

async function expectNoHorizontalOverflow(page: import('@playwright/test').Page): Promise<void> {
  const dimensions = await page.evaluate(() => ({
    viewportWidth: window.innerWidth,
    documentWidth: document.documentElement.scrollWidth,
  }))
  expect(dimensions.documentWidth).toBeLessThanOrEqual(dimensions.viewportWidth)
}
