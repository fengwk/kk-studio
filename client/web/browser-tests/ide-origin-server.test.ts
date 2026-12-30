// @vitest-environment node
import { expect, it } from 'vitest'
import { startIdeTestServer } from './ide-origin-server'

it.each(['throw', 'reject'])('serves subsequent requests after handler %s', async mode => {
  const server = await startIdeTestServer(url => {
    if (url.pathname === '/ready') return { body: 'ready' }
    const error = new Error('bootstrap failed')
    if (mode === 'throw') throw error
    return Promise.reject(error)
  })
  try {
    const failed = await fetch(server.origin, { signal: AbortSignal.timeout(2000) })
    expect(failed.status).toBe(500)
    const next = await fetch(`${server.origin}/ready`)
    expect(next.status).toBe(200)
    expect(await next.text()).toBe('ready')
  } finally {
    await server.close()
  }
})
