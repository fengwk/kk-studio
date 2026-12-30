import { once } from 'node:events'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { createConnection, createServer } from 'node:net'

export const at = stage => process.stdout.write(`stage ${stage}\n`)

// Fixed browser origin, byte-for-byte TCP forwarding to one loopback Jetty at a time.
async function tcpLink() {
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
    connect(origin) {
      if (target) throw new Error('disconnect before switching nodes')
      target = new URL(origin)
    },
    disconnect,
    async close() {
      disconnect()
      await new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()))
    },
  }
}

export async function runBrowser(scenario) {
  try {
    at('config')
    const config = JSON.parse(readFileSync(0, 'utf8'))
    const { chromium, expect: assertions } = createRequire(import.meta.url)(process.argv[2])
    const expect = assertions.configure({ timeout: 12_000 })
    at('launch')
    const browser = await chromium.launch()
    let link
    try {
      link = await tcpLink()
      async function newContext() {
        const context = await browser.newContext({ locale: 'en-US', viewport: { width: 1440, height: 960 } })
        context.setDefaultTimeout(12_000)
        return context
      }
      async function setSession(context, origin, token) {
        await context.addCookies([{ url: origin, name: config.cookieName, value: token, httpOnly: true, sameSite: 'Lax' }])
      }
      await scenario({ config, expect, link, newContext, setSession })
    } finally {
      try {
        await browser.close()
      } finally {
        await link?.close()
      }
    }
    at('done')
  } catch (error) {
    // Never emit error messages, Playwright call logs, response bodies or raw stacks.
    const name = ['Error', 'TimeoutError', 'AssertionError', 'TypeError', 'SyntaxError'].includes(error?.name)
      ? error.name : 'Error'
    const location = /chat-space-(browser|collaboration|deployment-isolation|schedule-conflict)\.mjs:(\d+:\d+)/.exec(error?.stack ?? '')
    const source = location?.[1] === 'browser' ? 'support' : 'scenario'
    process.stdout.write(`failure ${name} ${source} ${location?.[2] ?? '0:0'}\n`)
    process.exitCode = 1
  }
}
