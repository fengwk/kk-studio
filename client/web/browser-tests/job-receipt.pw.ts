import { expect, test } from './fixture'

const HARNESS_URL = '/browser-tests/job-receipt-harness.html'
const BUDGET_TEXT = { 'zh-CN': '已用 49 / 50 步', 'en-US': 'Used 49 of 50 steps' }

for (const locale of ['zh-CN', 'en-US'] as const) {
  for (const width of [1440, 390]) {
    test(`structured job receipts retain identity and disclosure at ${width}px in ${locale}`, async ({ page }) => {
      await page.setViewportSize({ width, height: 900 })
      await page.goto(`${HARNESS_URL}?locale=${locale}`)
      const cards = page.locator('[data-notification-kind="JOB_RESULT"].thread-job-receipt')
      await expect(cards.first()).toBeVisible()
      const first = cards.first()
      await expect(first.locator('.thread-job-receipt-agent')).toHaveText('coder')
      await expect(first.locator('.thread-disclosure-body')).toHaveCount(0)
      const source = first.getByRole('button', { name: locale === 'zh-CN' ? '查看执行' : 'View execution' })
      await expect(source).toBeVisible()
      await source.click()
      await expect(first.locator('.thread-disclosure-body')).toHaveCount(0)
      const toggle = first.getByRole('button', { name: locale === 'zh-CN' ? '展开详情' : 'Expand details' })
      await toggle.focus()
      await page.keyboard.press('Enter')
      await expect(first.locator('.thread-disclosure-body')).toBeVisible()
      await expect(first.locator('.thread-disclosure-body')).not.toContainText('<job_result')
      expect(await cards.evaluateAll((elements) => elements.every((element) => element.scrollWidth <= element.clientWidth + 1))).toBe(true)
      await expect(page.locator('.thread-job-receipt.is-error .thread-disclosure-error').first()).toBeVisible()
      const budget = page.locator('[data-notification-kind="TASK_BUDGET"]')
      await expect(budget).toBeVisible()
      await budget.getByRole('button', { name: locale === 'zh-CN' ? '展开详情' : 'Expand details' }).click()
      await expect(budget.locator('.thread-disclosure-preview')).toContainText(BUDGET_TEXT[locale])
      expect(await budget.evaluate((element) => element.scrollWidth <= element.clientWidth + 1)).toBe(true)
    })
  }
}
