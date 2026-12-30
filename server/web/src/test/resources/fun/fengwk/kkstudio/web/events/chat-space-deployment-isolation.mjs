import { once } from 'node:events'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { createConnection, createServer } from 'node:net'

const at = stage => process.stdout.write(`stage ${stage}\n`)

// Keep the origin fixed. Each connection is pinned to one Jetty for its entire lifetime.
async function deploymentLink() {
  const sockets = new Set()
  let target
  const server = createServer(client => {
    if (!target) {
      client.destroy()
      return
    }
    const upstream = createConnection({ host: target.hostname, port: Number(target.port) })
    for (const [socket, peer] of [[client, upstream], [upstream, client]]) {
      sockets.add(socket)
      socket.on('error', () => peer.destroy())
      socket.once('close', () => {
        sockets.delete(socket)
        peer.destroy()
      })
      socket.pipe(peer)
    }
  })
  const listening = once(server, 'listening')
  server.listen(0, '127.0.0.1')
  await listening
  function disconnect() {
    target = undefined
    for (const socket of sockets) socket.destroy()
  }
  return {
    origin: `http://127.0.0.1:${server.address().port}`,
    connect(base) { target = new URL(base) },
    disconnect,
    async close() {
      disconnect()
      await new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()))
    },
  }
}

async function run() {
  at('config')
  const { playwright, a, b, cookieName, space, title } = JSON.parse(readFileSync(0, 'utf8'))
  const { chromium, expect: assertions } = createRequire(import.meta.url)(playwright)
  const expect = assertions.configure({ timeout: 12_000 })
  at('launch')
  const browser = await chromium.launch()
  let link
  try {
    link = await deploymentLink()
    const { origin } = link
    const context = await browser.newContext({ locale: 'en-US', viewport: { width: 1440, height: 960 } })
    context.setDefaultTimeout(12_000)

    async function visit(deployment, expectedWidth, key) {
      // The previous page, sockets and cookie are gone before the next backend is reachable.
      await context.addCookies([{ url: origin, name: cookieName, value: deployment.token, httpOnly: true, sameSite: 'Lax' }])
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
    const first = await visit(a, undefined, 'ArrowRight')
    at('narrow-second-from-default')
    const second = await visit(b, first.width, 'ArrowLeft')
    at('restore-first')
    await visit(a, first.changed)
    at('restore-second')
    await visit(b, second.changed)
  } finally {
    try {
      await browser.close()
    } finally {
      await link?.close()
    }
  }
  at('done')
}

// Only stage names and script locations may reach the test report.
try {
  await run()
} catch (error) {
  const name = ['Error', 'TimeoutError', 'AssertionError', 'TypeError', 'SyntaxError'].includes(error?.name)
    ? error.name : 'Error'
  const position = /chat-space-deployment-isolation\.mjs:(\d+:\d+)/.exec(error?.stack ?? '')?.[1] ?? '0:0'
  process.stdout.write(`failure ${name} ${position}\n`)
  process.exitCode = 1
}
