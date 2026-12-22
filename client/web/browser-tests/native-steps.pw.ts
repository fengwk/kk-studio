import { test, expect } from './fixture'
for (const width of [1440, 390]) for (const locale of ['zh-CN', 'en-US']) {
  test(`native step timeline ${width} ${locale}`, async ({ page }) => {
    await page.setViewportSize({ width, height: 1000 })
    await page.goto(`/browser-tests/native-steps-harness.html?locale=${locale}`)
    await expect(page.getByText(locale === 'zh-CN' ? '部分过程记录缺失' : 'Some process records are missing', { exact: true })).toHaveCount(1)
    await expect(page.getByText(locale === 'zh-CN' ? '此步骤内容不完整' : 'This step is incomplete', { exact: true })).toHaveCount(1)
    await expect(page.locator('.thread-turn-model-attempt-failure')).toHaveCount(5)
    await expect(page.locator('.thread-turn-assistant')).toHaveCount(5)
    for (const detail of await page.locator('.thread-attempt-error-details summary').all()) {
      await detail.scrollIntoViewIfNeeded(); await detail.focus(); await page.keyboard.press('Enter')
    }
    await expect(page.getByText('Original runtime detail: RUNTIME_EXITED', { exact: false })).toBeVisible()
    const body = page.locator('.thread-dialogue')
    await body.evaluate(el => { el.scrollTop = 0 })
    await page.screenshot({ path: test.info().outputPath(`native-steps-top-${width}-${locale}.png`) })
    await body.evaluate(el => { el.scrollTop = el.scrollHeight })
    await page.screenshot({ path: test.info().outputPath(`native-steps-bottom-${width}-${locale}.png`) })
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  })
}
