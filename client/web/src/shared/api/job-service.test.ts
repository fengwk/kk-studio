import { afterEach, expect, it, vi } from 'vitest'
import { cancelJob } from './job-service'

afterEach(() => vi.unstubAllGlobals())
it('encodes local job ids and sends the active turn, accepting 204', async () => {
  const fetch = vi.fn().mockResolvedValue(new Response(null, { status: 204 }))
  vi.stubGlobal('fetch', fetch)
  await expect(cancelJob('thread', 'local/a?b#c', 'turn')).resolves.toBeUndefined()
  expect(fetch).toHaveBeenCalledWith('/api/harness/threads/thread/jobs/local%2Fa%3Fb%23c/cancel', expect.objectContaining({ method: 'POST', body: JSON.stringify({ controlId: 'turn' }) }))
})
it('translates unsupported native Job cancellation without hiding other failures', async () => {
  const fetch = vi.fn().mockResolvedValue(new Response(JSON.stringify({ title: 'Conflict', status: 409, code: 'conflict', reason: 'JOB_STOP_UNSUPPORTED' }), { status: 409, headers: { 'Content-Type': 'application/problem+json' } }))
  vi.stubGlobal('fetch', fetch)
  await expect(cancelJob('thread', 'native', 'turn')).rejects.toThrow('当前运行程序不支持单独停止此后台任务。')
  fetch.mockResolvedValue(new Response(JSON.stringify({ title: 'Other failure', status: 409, code: 'conflict', reason: 'TURN_TARGET_INACTIVE' }), { status: 409, headers: { 'Content-Type': 'application/problem+json' } }))
  await expect(cancelJob('thread', 'native', 'turn')).rejects.toThrow('Other failure')
})
