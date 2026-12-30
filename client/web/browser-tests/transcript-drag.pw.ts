import { expect, test } from './fixture'

test.use({ launchOptions: { ignoreDefaultArgs: ['--hide-scrollbars'] } })

for (const hold of [false, true]) {
  test(`native transcript thumb pauses following (hold=${hold})`, async ({ page }) => {
    await page.clock.install()
    await page.goto('/browser-tests/tool-card-harness.html')
    await page.evaluate(() => window.toolCardHarness.streaming(40))
    const body = page.locator('[data-following]')
    const blocks = body.locator('.thread-blocks')
    await blocks.evaluate(el => { el.style.minHeight = '1600px' })
    const gap = () => body.evaluate(el => el.scrollHeight - el.clientHeight - el.scrollTop)
    await expect.poll(gap).toBeLessThanOrEqual(1)
    await expect(body).toHaveAttribute('data-following', 'true')
    const { x, y, gutter } = await body.evaluate((el: HTMLElement) => {
      const rect = el.getBoundingClientRect()
      const gutter = el.offsetWidth - el.clientWidth
      return { x: rect.right - gutter / 2, y: rect.bottom - 32, gutter }
    })
    expect(gutter).toBeGreaterThan(0)
    await page.mouse.move(x, y)
    await page.mouse.down()
    try {
      if (hold) await page.clock.fastForward(1000)
      await page.mouse.move(x, y - 90, { steps: 6 })
      await expect.poll(gap).toBeGreaterThan(32)
    } finally {
      await page.mouse.up()
    }
    const top = await body.evaluate(el => el.scrollTop)
    const before = await gap()
    await blocks.evaluate(el => { el.style.minHeight = '2100px' })
    await page.evaluate(() => new Promise<void>(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve()))))
    expect(await body.evaluate(el => el.scrollTop)).toBe(top)
    expect(await gap()).toBe(before + 500)
    await expect(body).toHaveAttribute('data-following', 'false')
    // 松开后程序定位到底部不能被误认为用户恢复跟随。
    await body.evaluate(el => new Promise<void>(resolve => {
      el.addEventListener('scroll', () => resolve(), { once: true })
      el.scrollTop = el.scrollHeight
    }))
    await expect(body).toHaveAttribute('data-following', 'false')
  })
}
