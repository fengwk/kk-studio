import { expect, test } from '@playwright/test'

for (const width of [720, 320]) {
  test(`interaction actions align right without clipping at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 })
    await page.goto('/browser-tests/interaction-actions.html')
    for (const selector of ['.interaction-approval-footer', '.interaction-questionnaire-card:not(.is-invalid)', '.interaction-questionnaire-card.is-invalid']) {
      const container = page.locator(selector)
      const buttons = container.locator('.interaction-actions-bar button')
      await expect(buttons).toHaveCount(selector.endsWith('.is-invalid') ? 1 : 2)
      for (const button of await buttons.all()) {
        await expect(button).toBeVisible()
        await expect(button).toBeInViewport({ ratio: 1 })
      }
      const bounds = await container.evaluate(element => {
        const box = element.getBoundingClientRect()
        const actions = Array.from(element.querySelectorAll('.interaction-actions-bar button'), button => button.getBoundingClientRect())
        return { left: actions[0].left - box.left, right: box.right - actions[actions.length - 1].right }
      })
      expect(bounds.left).toBeGreaterThanOrEqual(0)
      expect(Math.abs(bounds.right), selector).toBeLessThan(1)
    }
  })
}
