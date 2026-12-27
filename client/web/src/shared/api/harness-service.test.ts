import { afterEach, describe, expect, it, vi } from 'vitest'
import { harnessService } from '@/shared/api/harness-service'

const THREAD_ID = '11111111-2222-4333-8444-555555555555'
const IDEMPOTENCY_KEY = 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee'

afterEach(() => {
  vi.unstubAllGlobals()
})

// Typed routes must preserve the execution-scope IDs and the exact command payload on the wire.
describe('turn-scoped harness mutations', () => {
  const yolo = { controlId: 'turn-1', yoloEnabled: true }
  const stop = { controlId: 'turn-1', stopRequestId: 'stop-1', expectedVersion: '5' }
  const approval = { controlId: 'turn-1', decision: 'ALLOW' as const, decisionId: 'decision-1' }
  const invocationId = 'tool-1'

  it.each([
    ['PUT', 'yolo', yolo, () => harnessService.setThreadYolo(THREAD_ID, yolo)],
    ['POST', 'stop', stop, () => harnessService.stopThread(THREAD_ID, stop)],
    ['PUT', `tool-invocations/${invocationId}/approval`, approval, () => harnessService.decideApproval(THREAD_ID, invocationId, approval)],
  ] as const)('sends %s %s with the turn-scoped body', async (method, suffix, body, invoke) => {
    const fetchMock = vi.fn().mockImplementation(async () => new Response('{}', { headers: { 'Content-Type': 'application/json' } }))
    vi.stubGlobal('fetch', fetchMock)

    await invoke()

    expect(fetchMock).toHaveBeenCalledExactlyOnceWith(`/api/harness/threads/${THREAD_ID}/${suffix}`, expect.objectContaining({
      method,
      body: JSON.stringify(body),
    }))
  })
})

describe('harnessService.sendThreadTurn', () => {
  it.each([
    { type: 'BUILTIN', modelId: '11111111-1111-4111-8111-111111111111', variant: 'v1' },
    { type: 'LOCAL', effort: 'high' },
  ] as const)('posts $type overrides unchanged with the Idempotency-Key header', async modelOverride => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({
      sessionId: 'session-1', threadId: THREAD_ID, commandSequence: '1', controlId: 'turn-1',
    }), { headers: { 'Content-Type': 'application/json' } }))
    vi.stubGlobal('fetch', fetchMock)
    const body = {
      expectedHeadEntryId: 'entry-1',
      agentId: 'agent-1',
      modelOverride,
      contents: [{ type: 'TEXT' as const, text: 'hello' }],
    }

    await expect(harnessService.sendThreadTurn(THREAD_ID, body, IDEMPOTENCY_KEY)).resolves.toEqual({
      sessionId: 'session-1', threadId: THREAD_ID, commandSequence: '1', controlId: 'turn-1',
    })
    expect(fetchMock).toHaveBeenCalledWith(`/api/harness/threads/${THREAD_ID}/turns`, expect.objectContaining({
      method: 'POST',
      body: JSON.stringify(body),
      headers: expect.objectContaining({ 'Idempotency-Key': IDEMPOTENCY_KEY }),
    }))
  })

  it('posts an untagged append request without an inferred agent id', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({
      sessionId: 'session-1', threadId: THREAD_ID, commandSequence: '2', controlId: 'turn-1',
    }), { headers: { 'Content-Type': 'application/json' } }))
    vi.stubGlobal('fetch', fetchMock)
    const body = { controlId: 'turn-1', contents: [{ type: 'TEXT' as const, text: 'next' }] }

    await harnessService.sendThreadTurn(THREAD_ID, body, IDEMPOTENCY_KEY)
    expect(JSON.parse((fetchMock.mock.calls[0]?.[1] as RequestInit).body as string)).toEqual(body)
    expect(body).not.toHaveProperty('agentId')
  })
})
