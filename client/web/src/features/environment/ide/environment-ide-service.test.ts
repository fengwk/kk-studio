import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  closeIdeView,
  openIdeAttachment,
  openIdeView,
  probeIdeViewSession,
  renewIdeViewSession,
} from '@/features/environment/ide/environment-ide-service'
import { ApiError, request } from '@/shared/api/client'

vi.mock('@/shared/api/client', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/shared/api/client')>(),
  request: vi.fn(),
}))

const requestMock = vi.mocked(request)
const fetchMock = vi.fn()

beforeEach(() => {
  fetchMock.mockReset()
  fetchMock.mockResolvedValue({
    ok: true,
    json: async () => ({ serverTime: 1, expiresAt: 2 }),
  })
  vi.stubGlobal('fetch', fetchMock)
  requestMock.mockReset()
  requestMock.mockResolvedValue(undefined)
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('environmentIdeService', () => {
  /** 普通关闭等待 IDE 内用户确认，不施加客户端超时；只有 discard 关闭才走有界超时。 */
  it('waits without a client timeout unless the close discards', async () => {
    await closeIdeView('env-1', 'view-1', {
      browserSessionId: 'browser-1',
      bindingEpoch: '7',
      expectedDaemonInstanceId: 'daemon-1',
      discard: false,
    })
    expect(requestMock).toHaveBeenLastCalledWith(
      'POST /api/ide/environments/{environmentId}/views/{viewId}/close',
      { path: { environmentId: 'env-1', viewId: 'view-1' }, body: expect.objectContaining({ discard: false }) },
      { timeoutMs: 0 },
    )

    await closeIdeView('env-1', 'view-1', {
      browserSessionId: 'browser-1',
      bindingEpoch: '7',
      expectedDaemonInstanceId: 'daemon-1',
      discard: true,
    })
    expect(requestMock).toHaveBeenLastCalledWith(
      'POST /api/ide/environments/{environmentId}/views/{viewId}/close',
      { path: { environmentId: 'env-1', viewId: 'view-1' }, body: expect.objectContaining({ discard: true }) },
      undefined,
    )
  })

  it('posts only the existing view binding and resource identity to the attachment route', async () => {
    const binding = {
      browserSessionId: 'browser-session',
      bindingEpoch: '7',
      expectedDaemonInstanceId: 'daemon-instance',
    }
    await openIdeAttachment(
      'environment/id',
      'view id',
      'session-id',
      'resource-id',
      binding,
    )

    expect(requestMock).toHaveBeenCalledWith(
      'POST /api/ide/environments/{environmentId}/views/{viewId}/attachments/{sessionId}/{resourceId}',
      {
        path: { environmentId: 'environment/id', viewId: 'view id', sessionId: 'session-id', resourceId: 'resource-id' },
        body: binding,
      },
    )
  })

  it('uses credentialed no-store fetch requests for the view session probe and renewal', async () => {
    const body = {
      action: 'recover' as const,
      browserSessionId: 'b1000000-0000-4000-8000-000000000001',
      eventNodeId: 'f1000000-0000-4000-8000-000000000001',
      connectionId: 'f2000000-0000-4000-8000-000000000002',
      claimId: 'e1000000-0000-4000-8000-000000000001',
      intentRevision: '1',
      originalClaimId: 'e1000000-0000-4000-8000-000000000002',
      originalEventNodeId: 'f1000000-0000-4000-8000-000000000002',
      originalConnectionId: 'f2000000-0000-4000-8000-000000000003',
      expectedDaemonInstanceId: 'd1000000-0000-4000-8000-000000000001',
    }
    await openIdeView('env/1', 'view/1', body)
    expect(requestMock).toHaveBeenCalledWith(
      'PUT /api/ide/environments/{environmentId}/views/{viewId}',
      { path: { environmentId: 'env/1', viewId: 'view/1' }, body },
    )

    const sessionUrl = 'https://ide.example.test/ide/env/view/__ide/session'
    await probeIdeViewSession(sessionUrl)
    expect(fetchMock).toHaveBeenNthCalledWith(1, sessionUrl, expect.objectContaining({
      method: 'GET',
      credentials: 'include',
      cache: 'no-store',
    }))

    await renewIdeViewSession(sessionUrl)
    expect(fetchMock).toHaveBeenNthCalledWith(2, sessionUrl, expect.objectContaining({
      method: 'POST',
      credentials: 'include',
      cache: 'no-store',
    }))
    expect(fetchMock.mock.calls[1][1]).not.toHaveProperty('body')
    expect(fetchMock.mock.calls[1][1]).not.toHaveProperty('headers')
  })

  it('throws ApiError with reason for problem+json failures and never SyntaxError for malformed bodies', async () => {
    const sessionUrl = 'https://ide.example.test/ide/env/view/__ide/session'
    fetchMock.mockResolvedValueOnce(new Response(JSON.stringify({
      title: 'Forbidden', status: 403, code: 'conflict', reason: 'CHAT_SPACE_ACCESS_REVOKED', detail: 'Access revoked',
    }), { status: 403, headers: { 'content-type': 'application/problem+json' } }))
    const revoked = await probeIdeViewSession(sessionUrl).catch((error: unknown) => error)
    expect(revoked).toBeInstanceOf(ApiError)
    expect(revoked).toMatchObject({ status: 403, code: 'conflict', reason: 'CHAT_SPACE_ACCESS_REVOKED' })

    fetchMock.mockResolvedValueOnce(new Response('{broken', {
      status: 502, headers: { 'content-type': 'application/problem+json; charset=utf-8' },
    }))
    const malformed = await renewIdeViewSession(sessionUrl).catch((error: unknown) => error)
    expect(malformed).toBeInstanceOf(ApiError)
    expect(malformed).toMatchObject({ status: 502, reason: undefined })
  })
})
