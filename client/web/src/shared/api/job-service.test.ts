import { afterEach, expect, it, vi } from 'vitest'
import { cancelJob } from './job-service'

const threadId = '101'
const controlId = '201'
const native = { source: 'NATIVE', jobId: 'local/a?b#c' } as const

afterEach(() => vi.unstubAllGlobals())
it.each([
  native,
  { source: 'NATIVE', jobId: '.' },
  { source: 'NATIVE', jobId: '..' },
  { source: 'NATIVE', jobId: ' ../job-1 ' },
  { source: 'KK', jobId: '9007199254740993' },
  { source: 'NATIVE', jobId: '9007199254740993' },
] as const)('posts $source identity exactly for job $jobId', async ({ source, jobId }) => {
  const fetch = vi.fn().mockResolvedValue(new Response(null, { status: 204 }))
  vi.stubGlobal('fetch', fetch)
  await expect(cancelJob(threadId, { source, jobId }, controlId)).resolves.toBeUndefined()
  expect(fetch).toHaveBeenCalledExactlyOnceWith(`/api/harness/threads/${threadId}/jobs/cancel`, expect.objectContaining({ method: 'POST', body: JSON.stringify({ controlId, source, jobId }) }))
})

it('does not send a noncanonical KK job ID', async () => {
  const fetch = vi.fn()
  vi.stubGlobal('fetch', fetch)
  await expect(cancelJob(threadId, { source: 'KK', jobId: '01' }, controlId)).rejects.toThrow('Invalid job identity')
  expect(fetch).not.toHaveBeenCalled()
})

it.each(['a\u0000b', 'a\u0085b', '界'.repeat(86)])('does not send a native ID with control characters or too many UTF-8 bytes (%#)', async (jobId) => {
  const fetch = vi.fn()
  vi.stubGlobal('fetch', fetch)
  await expect(cancelJob(threadId, { source: 'NATIVE', jobId }, controlId)).rejects.toThrow('Invalid job identity')
  expect(fetch).not.toHaveBeenCalled()
})

it('translates unsupported native Job cancellation without hiding other failures', async () => {
  const fetch = vi.fn().mockResolvedValue(new Response(JSON.stringify({ title: 'Conflict', status: 409, code: 'conflict', reason: 'JOB_STOP_UNSUPPORTED' }), { status: 409, headers: { 'Content-Type': 'application/problem+json' } }))
  vi.stubGlobal('fetch', fetch)
  await expect(cancelJob(threadId, native, controlId)).rejects.toThrow('当前运行程序不支持单独停止此后台任务。')
  fetch.mockResolvedValue(new Response(JSON.stringify({ title: 'Other failure', status: 409, code: 'conflict', reason: 'TURN_TARGET_INACTIVE' }), { status: 409, headers: { 'Content-Type': 'application/problem+json' } }))
  await expect(cancelJob(threadId, native, controlId)).rejects.toThrow('Other failure')
})
