import { afterEach, describe, expect, it, vi } from 'vitest'
import { harnessService } from '@/shared/api/harness-service'

const THREAD_ID = '11111111-2222-4333-8444-555555555555'
const IDEMPOTENCY_KEY = 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee'

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('harnessService.sendThreadTurn', () => {
  it('posts an untagged start request with the Idempotency-Key header', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({
      sessionId: 'session-1', threadId: THREAD_ID, commandSequence: '1', turnId: 'turn-1',
    }), { headers: { 'Content-Type': 'application/json' } }))
    vi.stubGlobal('fetch', fetchMock)
    const body = {
      expectedHeadEntryId: 'entry-1',
      agentId: 'agent-1',
      modelOverride: { modelName: 'model', variant: 'v1' },
      contents: [{ type: 'TEXT' as const, text: 'hello' }],
    }

    await expect(harnessService.sendThreadTurn(THREAD_ID, body, IDEMPOTENCY_KEY)).resolves.toEqual({
      sessionId: 'session-1', threadId: THREAD_ID, commandSequence: '1', turnId: 'turn-1',
    })
    expect(fetchMock).toHaveBeenCalledWith(`/api/harness/threads/${THREAD_ID}/turns`, expect.objectContaining({
      method: 'POST',
      body: JSON.stringify({ ...body, modelOverride: { driver: 'builtin', settings: body.modelOverride } }),
      headers: expect.objectContaining({ 'Idempotency-Key': IDEMPOTENCY_KEY }),
    }))
  })

  it('posts an untagged append request without an inferred agent id', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({
      sessionId: 'session-1', threadId: THREAD_ID, commandSequence: '2', turnId: 'turn-1',
    }), { headers: { 'Content-Type': 'application/json' } }))
    vi.stubGlobal('fetch', fetchMock)
    const body = { turnId: 'turn-1', contents: [{ type: 'TEXT' as const, text: 'next' }] }

    await harnessService.sendThreadTurn(THREAD_ID, body, IDEMPOTENCY_KEY)
    expect(JSON.parse((fetchMock.mock.calls[0]?.[1] as RequestInit).body as string)).toEqual(body)
    expect(body).not.toHaveProperty('agentId')
  })
})
