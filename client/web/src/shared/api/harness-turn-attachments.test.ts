import { afterEach, expect, it, vi } from 'vitest'
import { harnessService } from '@/shared/api/harness-service'

afterEach(() => { vi.unstubAllGlobals() })

it('serializes both attachment IDs as exact decimal strings beyond safe integer precision', async () => {
  const fetchMock = vi.fn().mockResolvedValue(Response.json({
    sessionId: '11', threadId: '12', commandSequence: '1', controlId: '13',
  }))
  vi.stubGlobal('fetch', fetchMock)

  await harnessService.sendThreadTurn('12', {
    agentId: '14', expectedHeadEntryId: '15',
    contents: [
      { type: 'TEMP_ATTACHMENT', receiptId: '9007199254740993' },
      { type: 'ATTACHMENT', uploadId: '9223372036854775807' },
    ],
  }, 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee')

  expect(fetchMock).toHaveBeenCalledExactlyOnceWith('/api/harness/threads/12/turns', expect.objectContaining({
    method: 'POST', body: expect.any(String),
  }))
  expect(JSON.parse(fetchMock.mock.calls[0]![1].body).contents).toEqual([
    { type: 'TEMP_ATTACHMENT', receiptId: '9007199254740993' },
    { type: 'ATTACHMENT', uploadId: '9223372036854775807' },
  ])
})
