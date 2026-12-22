import { test, expect } from '@playwright/test'
for (const scheme of ['dark', 'light'] as const) for (const width of [1200, 390]) for (const lang of ['zh', 'en']) {
  test(`footer context ${width} ${lang} ${scheme}`, async ({ page }) => {
    await page.emulateMedia({ colorScheme: scheme })
    await page.setViewportSize({ width, height: 850 })
    await page.route('**/system/*', route => route.fulfill({ json: { text: '<b>plain context</b>\nRole instructions.' } }))
    await page.goto(`/browser-tests/footer-context-harness.html?lang=${lang}`)
    await expect(page.locator('.thread-block-meta')).toHaveCount(3)
    await expect(page.locator('.thread-block-meta').first()).toContainText('Coder')
    await page.screenshot({ path: `/home/fengwk/proj/kk-studio/.workspace/rt110-footer/screens/${width}-${lang}-${scheme}.png`, fullPage: true })
    await page.locator('.thread-system-context > summary').click()
    await page.locator('.thread-system-context details > summary').first().click()
    await expect(page.locator('pre')).toHaveText('<b>plain context</b>\nRole instructions.')
    await page.screenshot({ path: `/home/fengwk/proj/kk-studio/.workspace/rt110-footer/screens/${width}-${lang}-expanded-${scheme}.png`, fullPage: true })
    if (width === 390) {
      for (const selector of ['.thread-meta-text', '.thread-status-line']) {
        const facts = await page.locator(selector).first().evaluate(element => ({
          whiteSpace: getComputedStyle(element).whiteSpace,
          overflow: element.scrollWidth > element.clientWidth,
          height: element.clientHeight,
          lineHeight: parseFloat(getComputedStyle(element).lineHeight),
        }))
        expect(facts.whiteSpace).toBe('normal')
        expect(facts.overflow).toBe(false)
        expect(facts.height).toBeGreaterThan(facts.lineHeight)
      }
    }
    await page.goto(`/browser-tests/footer-context-harness.html?lang=${lang}&delta=1`)
    const summary = page.locator('.thread-system-context > summary')
    await expect(summary).toContainText('−')
    await expect(summary).not.toContainText('−0')
    await page.screenshot({ path: `/home/fengwk/proj/kk-studio/.workspace/rt110-footer/screens/${width}-${lang}-delta-${scheme}.png`, fullPage: true })
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  })
}
