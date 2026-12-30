import { expect, test } from './fixture'

const HARNESS_URL = '/browser-tests/job-receipt-harness.html'
const REMINDER_TEXT = { 'zh-CN': '已等待任务 15 分钟', 'en-US': 'Waiting for jobs for 15 min' }

for (const locale of ['zh-CN', 'en-US'] as const) {
  for (const width of [1440, 390]) {
    test(`structured job receipts retain identity and disclosure at ${width}px in ${locale}`, async ({ page }) => {
      await page.setViewportSize({ width, height: 900 })
      await page.goto(`${HARNESS_URL}?locale=${locale}`)
      const cards = page.locator('[data-notification-kind="JOB_RESULT"].thread-job-receipt')
      await expect(cards.first()).toBeVisible()
      const first = cards.first()
      const sameAgent = cards.filter({ has: page.locator('.thread-job-receipt-agent', { hasText: /^coder$/ }) })
      await expect(sameAgent.filter({ hasText: 'FINAL_TASK_TAIL_MARKER' })).toHaveCount(1)
      const second = sameAgent.filter({ hasText: 'second run of the same subagent' })
      await expect(second).toHaveCount(1)
      await expect(first.locator('.thread-job-receipt-agent')).toHaveText('coder')
      await expect(first.locator('.thread-disclosure-body')).toHaveCount(0)
      const source = first.getByRole('button', { name: locale === 'zh-CN' ? '查看执行' : 'View execution' })
      await expect(source).toBeVisible()
      await source.click()
      await expect(page.getByLabel('selected thread')).toHaveText('201')
      await expect(first.locator('.thread-disclosure-body')).toHaveCount(0)
      const toggle = first.getByRole('button', { name: locale === 'zh-CN' ? '展开详情' : 'Expand details' })
      await toggle.focus()
      await page.keyboard.press('Enter')
      await expect(first.locator('.thread-disclosure-body')).toBeVisible()
      await expect(first.locator('.thread-disclosure-body')).toContainText('delivered the change')
      await expect(second.locator('.thread-disclosure-body')).toHaveCount(0)
      await expect(first.locator('.thread-disclosure-body')).not.toContainText('<job_result')
      expect(await cards.evaluateAll((elements) => elements.every((element) => element.scrollWidth <= element.clientWidth + 1))).toBe(true)
      await expect(page.locator('.thread-job-receipt.is-error .thread-disclosure-error').first()).toBeVisible()
      const reminder = page.locator('[data-notification-kind="JOB_WAIT_REMINDER"]')
      await expect(reminder).toBeVisible()
      await reminder.getByRole('button', { name: locale === 'zh-CN' ? '展开详情' : 'Expand details' }).click()
      await expect(reminder.locator('.thread-disclosure-preview')).toContainText(REMINDER_TEXT[locale])
      expect(await reminder.evaluate((element) => element.scrollWidth <= element.clientWidth + 1)).toBe(true)
    })
  }
}
