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
      constructor(public title: string, options: NotificationOptions) { Object.assign(this, { body: options.body }); sent.push(this) }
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
  await winner.getByRole('switch').click()
  await expect(winner.getByRole('switch')).toHaveAttribute('aria-checked', 'false')
  await winner.screenshot({ path: '/home/fengwk/proj/kk-studio/.workspace/rt110-notify/screens/notification-disabled.png' })
})
