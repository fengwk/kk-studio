import { expect, test } from './fixture'
for (const width of [1440, 390]) {
  test(`job card truncates title and preserves keyboard controls at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 })
    await page.route('**/jobs/local%2Fa%3Fb/cancel', async (route) => route.fulfill({ status: 204 }))
    await page.goto('/browser-tests/job-card-harness.html')
    const card = page.locator('.thread-job-card')
    await expect(card).toBeVisible()
    await expect(card).toContainText('Coder')
    await expect(card).toContainText('读取组件 · test-model · 2 轮 · 3 次工具')
    const stop = card.getByRole('button', { name: '停止', exact: true })
    await expect(stop).toBeVisible()
    const bounds = await stop.boundingBox()
    expect(bounds!.x + bounds!.width).toBeLessThanOrEqual(width)
    expect(await card.evaluate((element) => element.scrollWidth <= element.clientWidth + 1)).toBe(true)
    await stop.focus()
    const request = page.waitForRequest('**/jobs/local%2Fa%3Fb/cancel')
    await page.keyboard.press('Enter')
    expect((await request).postDataJSON()).toEqual({ controlId: 'turn' })
    await card.getByRole('button', { name: '展开详情' }).click()
    await expect(card).toContainText('检查任务卡片')
    await page.screenshot({ path: `/tmp/job-card-${width}.png` })
  })
}
