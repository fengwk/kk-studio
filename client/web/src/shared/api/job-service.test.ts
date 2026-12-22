import { afterEach, expect, it, vi } from 'vitest'
import { cancelJob } from './job-service'

afterEach(() => vi.unstubAllGlobals())
it('encodes local job ids and sends the active turn, accepting 204', async () => {
  const fetch = vi.fn().mockResolvedValue(new Response(null, { status: 204 }))
  vi.stubGlobal('fetch', fetch)
  await expect(cancelJob('thread', 'local/a?b#c', 'turn')).resolves.toBeUndefined()
  expect(fetch).toHaveBeenCalledWith('/api/harness/threads/thread/jobs/local%2Fa%3Fb%23c/cancel', expect.objectContaining({ method: 'POST', body: JSON.stringify({ turnId: 'turn' }) }))
})
