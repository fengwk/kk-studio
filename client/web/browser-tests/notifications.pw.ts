import { expect, test } from '@playwright/test'

test('notification preference, permission, cross-tab claim and click', async ({ context, page }) => {
  // Controlled permission/display fixture; Web Locks and localStorage remain native.
  await context.addInitScript(() => {
    const sent: { title: string; body?: string; onclick?: () => void; close: () => void }[] = []
    Object.assign(window, { sent })
    class DisplayNotification {
      static get permission() { return localStorage.getItem('fixture-permission') === 'granted' ? 'granted' : 'default' }
      static async requestPermission() { localStorage.setItem('fixture-permission', 'granted'); return 'granted' }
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
  await toggle.click()
  await expect(toggle).toHaveAttribute('aria-checked', 'true')
  const other = await context.newPage()
  await other.goto('/browser-tests/notifications-harness.html')
  await expect(other.getByRole('switch')).toHaveAttribute('aria-checked', 'true')
  await Promise.all([page.getByText('触发审批').evaluate((button: HTMLButtonElement) => button.click()), other.getByText('触发审批').evaluate((button: HTMLButtonElement) => button.click())])
  type TestWindow = Window & { sent: { onclick: () => void }[] }
  await expect.poll(async () => (await page.evaluate(() => (window as unknown as TestWindow).sent.length)) + (await other.evaluate(() => (window as unknown as TestWindow).sent.length))).toBe(1)
  const winner = await page.evaluate(() => (window as unknown as TestWindow).sent.length) ? page : other
  await winner.evaluate(() => (window as unknown as TestWindow).sent[0].onclick())
  await expect(winner).toHaveURL(/#conversation$/)
  await winner.screenshot({ path: '/home/fengwk/proj/kk-studio/.workspace/rt110-notify/screens/notification-enabled.png' })
  for (const outcome of ['COMPLETED', 'FAILED']) {
    await winner.getByText(outcome, { exact: true }).click()
    await expect.poll(() => winner.evaluate(() => (window as unknown as TestWindow).sent.length)).toBe(outcome === 'COMPLETED' ? 2 : 3)
    await winner.evaluate(() => (window as unknown as TestWindow).sent.at(-1)!.onclick())
    await expect(winner).toHaveURL(new RegExp(`#${outcome}$`))
    await expect(winner.getByRole('status').last()).toHaveText(`Fixture conversation: ${outcome === 'FAILED' ? '执行失败' : '执行完成'}`)
    const loser = winner === page ? other : page
    await loser.getByText(outcome, { exact: true }).evaluate((button: HTMLButtonElement) => button.click())
    await loser.evaluate(() => navigator.locks.request('kk-studio:notifications', () => {}))
    expect(await loser.evaluate(() => (window as unknown as TestWindow).sent.length)).toBe(0)
    await winner.screenshot({ path: `/home/fengwk/proj/kk-studio/.workspace/rt110-notify/screens/execution-${outcome.toLowerCase()}.png` })
  }
  await winner.getByRole('switch').click()
  await expect(winner.getByRole('switch')).toHaveAttribute('aria-checked', 'false')
  await winner.screenshot({ path: '/home/fengwk/proj/kk-studio/.workspace/rt110-notify/screens/notification-disabled.png' })
})
