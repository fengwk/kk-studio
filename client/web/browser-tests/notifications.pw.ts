import { expect, test } from '@playwright/test'

test('notification preference, permission, cross-tab claim and click', async ({ context, page }) => {
  // Controlled permission/display fixture; Web Locks and localStorage remain native.
  await context.addInitScript(() => {
    const sent: { title: string; body?: string; onclick?: () => void; close: () => void }[] = []
    Object.assign(window, { sent })
    class DisplayNotification {
      static get permission() { return localStorage.getItem('fixture-permission') === 'granted' ? 'granted' : 'default' }
      static requests = 0
      static async requestPermission() { this.requests++; localStorage.setItem('fixture-permission', 'granted'); return 'granted' }
      onclick?: () => void
      close() {}
      constructor(public title: string, options: NotificationOptions) {
        Object.assign(this, { body: options.body }); sent.push(this)
        const output = document.createElement('p')
        output.textContent = `${title}: ${options.body}`
        output.setAttribute('role', 'status')
        document.getElementById('root')!.append(output)
      }
    }
    Object.assign(window, { Notification: DisplayNotification })
    Object.defineProperty(document, 'hasFocus', { value: () => false })
  })
  await page.goto('/browser-tests/notifications-harness.html')
  const toggle = page.getByRole('switch')
  await expect(toggle).toHaveAttribute('aria-checked', 'false')
  const other = await context.newPage()
  await other.goto('/browser-tests/notifications-harness.html')
  const peer = other.getByRole('switch')
  await expect(peer).toHaveAttribute('aria-checked', 'false')
  await toggle.click()
  await expect(toggle).toHaveAttribute('aria-checked', 'true')
  await expect(peer).toHaveAttribute('aria-checked', 'true')
  const requests = () => (Notification as typeof Notification & { requests: number }).requests
  expect(await other.evaluate(requests)).toBe(0)
  await peer.click()
  await expect(toggle).toHaveAttribute('aria-checked', 'false')
  await page.getByText('触发审批').click()
  await page.evaluate(() => navigator.locks.request('kk-studio:abc00000-0000-4000-8000-000000000001:notifications:1', () => {}))
  expect(await page.evaluate(() => (window as unknown as TestWindow).sent.length)).toBe(0)
  expect(await page.evaluate(requests)).toBe(1)
  await peer.click()
  await expect(toggle).toHaveAttribute('aria-checked', 'true')
  expect(await page.evaluate(requests)).toBe(1)
  expect(await other.evaluate(requests)).toBe(1)
  await other.reload()
  await expect(peer).toHaveAttribute('aria-checked', 'true')
  expect(await other.evaluate(requests)).toBe(0)
  await Promise.all([page.getByText('触发审批').evaluate((button: HTMLButtonElement) => button.click()), other.getByText('触发审批').evaluate((button: HTMLButtonElement) => button.click())])
  type TestWindow = Window & { sent: { onclick: () => void }[] }
  await expect.poll(async () => (await page.evaluate(() => (window as unknown as TestWindow).sent.length)) + (await other.evaluate(() => (window as unknown as TestWindow).sent.length))).toBe(1)
  const winner = await page.evaluate(() => (window as unknown as TestWindow).sent.length) ? page : other
  await winner.evaluate(() => (window as unknown as TestWindow).sent[0].onclick())
  await expect(winner).toHaveURL(/#conversation$/)
  await winner.screenshot({ path: test.info().outputPath('notification-enabled.png') })
  for (const outcome of ['COMPLETED', 'FAILED']) {
    await winner.getByText(outcome, { exact: true }).click()
    await expect.poll(() => winner.evaluate(() => (window as unknown as TestWindow).sent.length)).toBe(outcome === 'COMPLETED' ? 2 : 3)
    await winner.evaluate(() => (window as unknown as TestWindow).sent.at(-1)!.onclick())
    await expect(winner).toHaveURL(new RegExp(`#${outcome}$`))
    await expect(winner.getByRole('status').last()).toHaveText(`Fixture conversation: ${outcome === 'FAILED' ? '执行失败' : '执行完成'}`)
    const loser = winner === page ? other : page
    await loser.getByText(outcome, { exact: true }).evaluate((button: HTMLButtonElement) => button.click())
    await loser.evaluate(() => navigator.locks.request('kk-studio:abc00000-0000-4000-8000-000000000001:notifications:1', () => {}))
    expect(await loser.evaluate(() => (window as unknown as TestWindow).sent.length)).toBe(0)
    await winner.screenshot({ path: test.info().outputPath(`execution-${outcome.toLowerCase()}.png`) })
  }
  await winner.getByRole('switch').click()
  await expect(winner.getByRole('switch')).toHaveAttribute('aria-checked', 'false')
  await expect((winner === page ? other : page).getByRole('switch')).toHaveAttribute('aria-checked', 'false')
  await winner.screenshot({ path: test.info().outputPath('notification-disabled.png') })
})
