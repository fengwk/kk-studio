import { expect, test } from './fixture'

const HARNESS_URL = '/browser-tests/subagent-receipt-harness.html'

for (const width of [1440, 390]) {
  test(`structured job receipts retain independent navigation and disclosure at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 })
    await page.goto(HARNESS_URL)
    const cards = page.locator('[data-notification-kind="JOB_RESULT"].thread-subagent-receipt')
    await expect(cards.first()).toBeVisible()
    const first = cards.first()
    await expect(first.locator('.thread-disclosure-body')).toHaveCount(0)
    const source = first.getByRole('button', { name: '查看执行' })
    await expect(source).toBeVisible()
    await source.click()
    await expect(first.locator('.thread-disclosure-body')).toHaveCount(0)
    const toggle = first.getByRole('button', { name: '展开详情' })
    await toggle.focus()
    await page.keyboard.press('Enter')
    await expect(first.locator('.thread-disclosure-body')).toBeVisible()
    await expect(first.locator('.thread-disclosure-body')).not.toContainText('<subagent_result')
    expect(await first.evaluate((element) => element.scrollWidth <= element.clientWidth + 1)).toBe(true)
    await expect(page.locator('.thread-subagent-receipt.is-error .thread-disclosure-error').first()).toBeVisible()
  })
}
