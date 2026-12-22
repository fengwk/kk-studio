import { expect, it, vi } from 'vitest'
import { getSystemSection } from './system-context-service'

it('encodes the session, entry and section independently and reads JSON', async () => {
  const fetch = vi.fn().mockResolvedValue(new Response(JSON.stringify({ text: 'plain text' }), { headers: { 'Content-Type': 'application/json' } }))
  vi.stubGlobal('fetch', fetch)
  try {
    expect(await getSystemSection('session/a', 'entry b', 'host/rules')).toEqual({ text: 'plain text' })
    expect(fetch.mock.calls[0][0]).toBe('/api/harness/sessions/session%2Fa/entries/entry%20b/system/host%2Frules')
  } finally { vi.unstubAllGlobals() }
})
