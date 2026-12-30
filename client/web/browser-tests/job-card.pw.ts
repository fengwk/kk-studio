import { expect, test } from './fixture'

const CANCEL = '**/api/harness/threads/101/jobs/cancel'
for (const width of [1440, 390]) {
  test(`job card truncates title and preserves keyboard controls at ${width}px`, async ({ page }, testInfo) => {
    await page.setViewportSize({ width, height: 900 })
    await page.route(CANCEL, async (route) => route.fulfill({ status: 204 }))
    await page.goto('/browser-tests/job-card-harness.html')
    const card = page.locator('.thread-job-card').filter({ hasText: 'Coder' })
    await expect(card).toBeVisible()
    await expect(card).toContainText('Coder')
    await expect(card).toContainText('读取组件 · test-model · 2 轮 · 3 次工具')
    const stop = card.getByRole('button', { name: '停止', exact: true })
    await expect(stop).toBeVisible()
    const bounds = await stop.boundingBox()
    expect(bounds!.x + bounds!.width).toBeLessThanOrEqual(width)
    expect(await card.evaluate((element) => element.scrollWidth <= element.clientWidth + 1)).toBe(true)
    await stop.focus()
    const request = page.waitForRequest(CANCEL)
    await page.keyboard.press('Enter')
    expect((await request).postDataJSON()).toEqual({ controlId: '201', source: 'KK', jobId: '301' })
    await card.getByRole('button', { name: '展开详情' }).click()
    await expect(card).toContainText('检查任务卡片')
    await page.screenshot({ path: testInfo.outputPath(`job-card-${width}.png`) })
  })
}

test('equal job IDs cancel independently and access loss is shown only on the rejected card', async ({ page }) => {
  await page.route(CANCEL, async route => {
    if (route.request().postDataJSON().source === 'NATIVE') {
      return route.fulfill({ status: 403, contentType: 'application/problem+json', json: { status: 403, title: 'Job access revoked' } })
    }
    return route.fulfill({ status: 204 })
  })
  await page.goto('/browser-tests/job-card-harness.html')
  const kk = page.locator('.thread-job-card').filter({ hasText: 'Coder' })
  await page.locator('.thread-live-jobs > summary').click()
  const native = page.locator('.thread-job-card').filter({ hasText: 'Native Agent' })
  const nativeRequest = page.waitForRequest(CANCEL)
  await native.getByRole('button', { name: '停止', exact: true }).click()
  expect((await nativeRequest).postDataJSON()).toEqual({ controlId: '201', source: 'NATIVE', jobId: '301' })
  await expect(native.getByRole('alert')).toHaveText('Job access revoked')
  await expect(kk.getByRole('alert')).toHaveCount(0)
  const kkRequest = page.waitForRequest(CANCEL)
  await kk.getByRole('button', { name: '停止', exact: true }).click()
  expect((await kkRequest).postDataJSON()).toEqual({ controlId: '201', source: 'KK', jobId: '301' })
  await expect(native.getByRole('alert')).toHaveText('Job access revoked')
})
