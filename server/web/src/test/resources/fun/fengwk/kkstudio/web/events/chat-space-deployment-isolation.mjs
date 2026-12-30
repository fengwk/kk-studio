import { at, runBrowser } from './chat-space-browser.mjs'

await runBrowser(async ({ config, expect, link, newContext, setSession }) => {
  const { a, b, space, title } = config
  const { origin } = link
  // Keep same-origin localStorage intact across deployments, but never reuse a login.
  const context = await newContext()

  async function visit(deployment, token, expectedWidth, key) {
    await setSession(context, origin, token)
    link.connect(deployment.base)
    const page = await context.newPage()
    try {
      const url = `${origin}/spaces/${space}`
      const [me, identity] = await Promise.all([
        page.waitForResponse(`${origin}/api/auth/me`),
        page.waitForResponse(`${origin}/api/auth/deployment`),
        page.goto(url),
      ])
      expect(me.status()).toBe(200)
      expect(identity.status()).toBe(200)
      expect((await me.json()).id).toBe(deployment.id)
      expect((await identity.json()).deploymentId).toBe(deployment.deploymentId)
      await expect(page.getByRole('button', { name: title, exact: true })).toBeVisible()
      await expect(page).toHaveURL(url)
      const resize = page.getByRole('separator', { name: 'Resize sidebar' })
      const sidebar = page.getByRole('complementary').filter({ has: resize })
      await expect(resize).toBeVisible()
      const width = Number(await resize.getAttribute('aria-valuenow'))
      expect(width).toBeGreaterThan(0)
      if (expectedWidth !== undefined) expect(width).toBe(expectedWidth)
      await expect(sidebar).toHaveCSS('width', `${width}px`)
      if (!key) return

      await resize.press(key)
      await expect(resize).not.toHaveAttribute('aria-valuenow', String(width))
      const changed = Number(await resize.getAttribute('aria-valuenow'))
      if (key === 'ArrowRight') expect(changed).toBeGreaterThan(width)
      else expect(changed).toBeLessThan(width)
      await expect(sidebar).toHaveCSS('width', `${changed}px`)
      return { width, changed }
    } finally {
      await page.close()
      link.disconnect()
      await context.clearCookies()
      expect((await context.cookies(origin)).length).toBe(0)
    }
  }

  at('widen-first')
  const first = await visit(a, a.token, undefined, 'ArrowRight')
  at('narrow-second-from-default')
  const second = await visit(b, b.token, first.width, 'ArrowLeft')
  at('restore-first')
  await visit(a, a.revisitToken, first.changed)
  at('restore-second')
  await visit(b, b.revisitToken, second.changed)
})
