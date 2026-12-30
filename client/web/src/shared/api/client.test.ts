import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  ApiError, apiErrorDetail, executeFetch, isConflictError, isConflictReason, isNotFoundError, request, url,
} from './client'
import { bindPageAccount, releasePageAccount, sessionExpiry } from './session-expiry'
import { agentService } from './agent-service'
import type { SingleModelCreateDTO } from './generated/contracts'
import { setLocale } from '@/shared/i18n'

afterEach(() => {
  releasePageAccount()
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

describe('HTTP client', () => {
  it('drops late data and 401s across same-account relogin and blocks locked writes', async () => {
    const expired = vi.fn()
    sessionExpiry.addEventListener('expired', expired)
    try {
      bindPageAccount('A')
      const fetchMock = vi.fn().mockResolvedValueOnce(Response.json({ old: true }))
        .mockResolvedValueOnce(Response.json({ reason: 'NOT_AUTHENTICATED' }, {
          status: 401, headers: { 'Content-Type': 'application/problem+json' },
        }))
      vi.stubGlobal('fetch', fetchMock)
      const pending = [executeFetch('/api/data'), executeFetch('/api/data')]
      expect(fetchMock.mock.calls[0]![1].headers['X-Studio-Account']).toBe('A')
      bindPageAccount(null)
      await expect(executeFetch('/api/data', { method: 'PUT' })).rejects.toMatchObject({ name: 'AbortError' })
      expect(fetchMock).toHaveBeenCalledTimes(2)
      bindPageAccount('A')
      for (const result of pending) await expect(result).rejects.toMatchObject({ name: 'AbortError' })
      expect(expired).not.toHaveBeenCalled()
    } finally {
      sessionExpiry.removeEventListener('expired', expired)
    }
  })

  // 类型与编码都来自实际生成的路由；通配符只保留段间斜线。
  it('builds typed URLs with path and query encoding', () => {
    expect(url('DELETE /api/platform/models/{*name}', {
      path: { name: 'a/b c' }, query: { expectedVersion: '1' },
    })).toBe('/api/platform/models/a/b%20c?expectedVersion=1')
    expect(url('GET /api/chat-spaces/{spaceId}/tree', { path: { spaceId: 'a/b c' } }))
      .toBe('/api/chat-spaces/a%2Fb%20c/tree')
    // 类型断言由 tsc 检查，不执行无效请求。
    // eslint-disable-next-line no-constant-condition
    if (false) {
      // @ts-expect-error 卸载脚本必须指定操作系统。
      request('GET /api/platform/environments/{environmentId}/uninstall-script', { path: { environmentId: '1' }, query: {} })
      // @ts-expect-error 未知路由不能调用。
      request('GET /api/not-a-route', {})
      // @ts-expect-error 必填查询参数不能省略。
      request('DELETE /api/platform/providers/{name}', { path: { name: 'x' } })
      // @ts-expect-error 路径参数类型由路由表约束。
      url('GET /api/chat-spaces/{spaceId}/tree', { path: { spaceId: 1 } })
    }
  })

  // 成功体就是资源，空体无值。
  it('reads resource bodies', async () => {
    setLocale('en-US')
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(new Response('{"title":"A"}', { headers: { 'Content-Type': 'application/json' } }))
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
    vi.stubGlobal('fetch', fetchMock)
    expect(await request('POST /api/chat-spaces', { body: { title: 'A' } }))
      .toEqual({ title: 'A' })
    expect(fetchMock.mock.calls[0]![0]).toBe('/api/chat-spaces')
    expect(fetchMock.mock.calls[0]![1]).toMatchObject({
      method: 'POST', body: '{"title":"A"}',
      headers: { 'Accept-Language': 'en-US', 'Content-Type': 'application/json' },
    })
    await expect(request('DELETE /api/platform/models/{*name}', {
      path: { name: 'a' }, query: { expectedVersion: '1' },
    })).resolves.toBeUndefined()
    expect(fetchMock.mock.calls[1]![0]).toBe('/api/platform/models/a?expectedVersion=1')
    expect(fetchMock.mock.calls[1]![1]).toMatchObject({ method: 'DELETE' })
  })

  it('sends creation idempotency as a request header without changing the JSON body', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response('{}', { headers: { 'Content-Type': 'application/json' } }))
    vi.stubGlobal('fetch', fetchMock)
    const body = { title: 'Space' }
    const idempotencyKey = '51da3dff-990a-47d6-8742-4057699b9374'
    await request('POST /api/chat-spaces', { body }, { idempotencyKey })
    expect(fetchMock).toHaveBeenCalledWith('/api/chat-spaces', expect.objectContaining({
      method: 'POST', body: JSON.stringify(body),
      headers: expect.objectContaining({ 'Idempotency-Key': idempotencyKey }),
    }))
  })

  // problem 扩展字段位于顶层，非 problem 不得被当作错误信封解析。
  it('maps problem details and uses a safe fallback for other responses', async () => {
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce(new Response(JSON.stringify({
        title: 'Conflict', code: 'conflict', reason: 'STALE', detail: 'changed',
        errors: { conflicts: [] },
      }), { status: 409, headers: { 'Content-Type': 'application/problem+json' } }))
      .mockResolvedValueOnce(new Response('{"title":"not a problem"}', {
        status: 502, headers: { 'Content-Type': 'application/json' },
      }))
      .mockResolvedValueOnce(new Response('denied', { status: 401 }))
      .mockResolvedValueOnce(new Response('denied', { status: 403 })))
    let error: unknown
    try {
      await request('GET /api/chat-spaces', {})
    } catch (caught) {
      error = caught
    }
    expect(error).toMatchObject({
      message: 'Conflict', status: 409, code: 'conflict', reason: 'STALE',
      detail: 'changed', errors: { conflicts: [] },
    })
    expect(isConflictReason(error, 'STALE')).toBe(true)
    expect(apiErrorDetail(error)).toBe('changed')
    expect(isConflictReason(new ApiError('x', 409, 'conflict', { reason: 'STALE' }), 'STALE'))
      .toBe(false)
    await expect(request('GET /api/chat-spaces', {})).rejects.toMatchObject({
      status: 502, code: 'upstream_failed',
    })
    // Fallback codes mirror the server's framework mapping.
    await expect(request('GET /api/chat-spaces', {})).rejects.toMatchObject({
      status: 401, code: 'unauthorized',
    })
    await expect(request('GET /api/chat-spaces', {})).rejects.toMatchObject({
      status: 403, code: 'forbidden',
    })
  })

  // 状态分类仅接受对应 HTTP 状态的 ApiError，不把普通错误或相似对象当作服务端回执。
  it('classifies conflict and not-found errors by status', () => {
    const conflict = new ApiError('conflict', 409, 'conflict')
    const notFound = new ApiError('missing', 404, 'not_found')
    expect(isConflictError(conflict)).toBe(true)
    expect(isConflictError(notFound)).toBe(false)
    expect(isNotFoundError(notFound)).toBe(true)
    expect(isNotFoundError(conflict)).toBe(false)
    expect(isConflictError(new ApiError('network'))).toBe(false)
    expect(isNotFoundError(new ApiError('network'))).toBe(false)
    expect(isConflictError({ status: 409 })).toBe(false)
    expect(isNotFoundError({ status: 404 })).toBe(false)
    expect(isConflictError(new Error('conflict'))).toBe(false)
    expect(isNotFoundError(null)).toBe(false)
  })

  // 代理可能用成功状态返回 HTML 等非 JSON 内容，不能当作业务数据交给调用方。
  it.each([
    ['text/html; charset=UTF-8', '<html>Proxy response</html>'],
    ['application/octet-stream', 'bytes'],
    ['text/plain; note=application/json', '[]'],
    [null, '[]'],
  ])('rejects a JSON route success with content type %s', async (contentType, body) => {
    const headers = new Headers()
    if (contentType) headers.set('Content-Type', contentType)
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(new TextEncoder().encode(body), { headers })))

    const error = await request('GET /api/chat-spaces', {}).catch((cause: unknown) => cause)
    expect(error).toBeInstanceOf(ApiError)
    expect(error).toMatchObject({ status: 200, code: 'unexpected_content_type' })
  })

  it('preserves protocol options and exact price strings in model requests and responses', async () => {
    const body: SingleModelCreateDTO = {
      type: 'MODEL', name: 'example', providerName: 'vendor', modelId: 'example',
      config: {
        limit: { context: 128000, output: 8192 },
        abilities: {
          tools: true, reasoning: false, midConversationSystemMessages: false,
          messageLevelEffort: false, inputModalities: ['TEXT'],
        },
        pricing: {
          base: { input: '0.123456789012345678', output: '1', cacheRead: '0', cacheWrite: '0', cacheWriteByTtl: {} },
          rules: [{ type: 'input_token_range', minInputTokens: 100, input: '1.000000000000000001' }],
          changes: [],
        },
        variants: [{ id: 'default', promptCacheRetention: 'NONE', protocolOptionsJson: '{ "seed": 9007199254740993 }' }],
      },
    }
    const transport = vi.fn().mockResolvedValue(Response.json({ ...body, id: 'm', version: '1', createdAt: 1, updatedAt: 1 }))
    vi.stubGlobal('fetch', transport)
    const model = await agentService.createModel(body)
    expect(transport.mock.calls[0]![1].body).toBe(JSON.stringify(body))
    expect(model.config).toEqual(body.config)
  })

  it('handles vendor JSON, text and binary responses', async () => {
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce(new Response('{"n":1}', {
        headers: { 'Content-Type': 'Application/Vnd.Space+JSON; charset=UTF-8' },
      }))
      .mockResolvedValueOnce(new Response('script', { headers: { 'Content-Type': 'application/octet-stream' } }))
      .mockResolvedValueOnce(new Response('bytes', { headers: { 'Content-Type': 'text/plain' } })))
    expect(await request('GET /api/chat-spaces', {})).toEqual({ n: 1 })
    const script: string = await request('GET /api/platform/environments/{environmentId}/uninstall-script', {
      path: { environmentId: '1' }, query: { os: 'linux' },
    })
    expect(script).toBe('script')
    const blob = await request('GET /api/harness/files', {
      query: { fileToken: '12345678-1234-1234-1234-123456789abc', download: true },
    })
    expect(await blob.text()).toBe('bytes')
  })

  it.each([
    [204, null], [205, null], [200, null], [200, ''], [200, '  '], [200, 'null'],
  ] as const)('rejects missing list data (%i, %j)', async (status, body) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(body, {
      status, headers: body === null ? {} : { 'Content-Type': 'application/json' },
    })))
    const result = request('GET /api/chat-spaces', {})
    await expect(result).rejects.toBeInstanceOf(ApiError)
    await expect(result).rejects.toMatchObject({ status, code: 'empty_response' })
  })

  it('allows 204 only for an empty skill selection on the save route', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(null, { status: 204 })))
    const route = 'POST /api/platform/skill-repositories'
    const repositoryId = '1'
    await expect(request(route, { body: { repositoryId, selectedPaths: [] } })).resolves.toBeUndefined()
    await expect(request(route, { body: { repositoryId, selectedPaths: ['skill'] } }))
      .rejects.toMatchObject({ status: 204, code: 'empty_response' })
  })

  it('handles empty and malformed HTTP bodies', async () => {
    const transport = vi.fn()
      .mockResolvedValueOnce(Response.json([]))
      .mockResolvedValueOnce(new Response(null, { status: 200 }))
      .mockResolvedValueOnce(new Response('{', {
        status: 404, headers: { 'Content-Type': 'application/problem+json; charset=utf-8' },
      }))
    vi.stubGlobal('fetch', transport)
    await expect(request('GET /api/chat-spaces', {})).resolves.toEqual([])
    await expect(request('DELETE /api/platform/models/{*name}', {
      path: { name: 'a' }, query: { expectedVersion: '1' },
    })).resolves.toBeUndefined()
    await expect(request('GET /api/chat-spaces', {}))
      .rejects.toMatchObject({ status: 404, code: 'not_found' })
  })

  // 200 空下载是 0 字节文件而非无响应体；204/205 与 200 void 仍无值。
  it('returns 0-byte blobs and empty text for empty 200 responses, undefined only for 204/205 or void JSON', async () => {
    const transport = vi.fn()
      .mockResolvedValueOnce(new Response(new Uint8Array(0), {
        status: 200, headers: { 'Content-Type': 'application/octet-stream', 'Content-Length': '0' },
      }))
      .mockResolvedValueOnce(new Response('', { status: 200, headers: { 'Content-Type': 'text/plain' } }))
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
      .mockResolvedValueOnce(new Response(null, { status: 205 }))
      .mockResolvedValueOnce(new Response(null, { status: 200, headers: { 'Content-Length': '0' } }))
    vi.stubGlobal('fetch', transport)
    const blob = await request('GET /api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive/download', {
      path: { spaceId: '1', sessionId: '2', receiptId: '3' },
    })
    expect(blob).toBeInstanceOf(Blob)
    expect(blob.size).toBe(0)
    const text = await request('GET /api/platform/environments/{environmentId}/uninstall-script', {
      path: { environmentId: '1' }, query: { os: 'linux' },
    })
    expect(text).toBe('')
    await expect(executeFetch('/api/blob', { responseType: 'blob' })).resolves.toBeUndefined()
    await expect(executeFetch('/api/blob', { responseType: 'blob' })).resolves.toBeUndefined()
    await expect(request('PUT /api/chat-spaces/{spaceId}/members/{userId}', {
      path: { spaceId: 's', userId: 'u' }, body: { role: 'MEMBER' },
    })).resolves.toBeUndefined()
  })

  // 底层执行器直接透传二进制体，不误用 JSON.stringify。
  it('preserves binary bodies in the fetch executor', async () => {
    const transport = vi.fn(async (_url: string, _init: RequestInit) =>
      new Response('plain', { headers: { 'Content-Type': 'text/plain' } }))
    vi.stubGlobal('fetch', transport)
    const form = new FormData()
    form.set('field', 'value')
    await expect(executeFetch('/api/form', { method: 'POST', body: form })).resolves.toBe('plain')
    expect(transport.mock.calls[0]![1].body).toBe(form)
    await executeFetch('/api/blob', { method: 'POST', body: new Blob(['data']) })
    await executeFetch('/api/buffer', { method: 'POST', body: new ArrayBuffer(2) })
    await executeFetch('/api/form-url', {
      method: 'POST', body: new URLSearchParams({ a: 'b' }),
    })
    expect(transport.mock.calls[3]![1].body).toBeInstanceOf(URLSearchParams)
  })

  // 本地取消在 fetch 前生效；缺省 problem 成员从状态回退。
  it('handles already-aborted requests and incomplete problem details', async () => {
    const transport = vi.fn().mockResolvedValue(new Response('{}', {
      status: 409, headers: { 'Content-Type': 'application/problem+json' },
    }))
    vi.stubGlobal('fetch', transport)
    await expect(request('GET /api/chat-spaces', {}, { signal: AbortSignal.abort() }))
      .rejects.toMatchObject({ name: 'AbortError' })
    expect(transport).not.toHaveBeenCalled()
    await expect(request('GET /api/chat-spaces', {}))
      .rejects.toMatchObject({ status: 409, code: 'conflict' })
  })

  // 超时和调用方取消在响应体读取期间仍生效。
  it('aborts timed out and externally cancelled requests', async () => {
    vi.useFakeTimers()
    vi.stubGlobal('fetch', vi.fn((_url, init: RequestInit) => new Promise((_resolve, reject) => {
      init.signal?.addEventListener('abort', () => reject(init.signal?.reason))
    })))
    const timed = request('GET /api/chat-spaces', {})
    const assertion = expect(timed).rejects.toMatchObject({ code: 'timeout' })
    await vi.advanceTimersByTimeAsync(60000)
    await assertion
    const controller = new AbortController()
    const aborted = request('GET /api/chat-spaces', {}, { signal: controller.signal, timeoutMs: 0 })
    controller.abort()
    await expect(aborted).rejects.toMatchObject({ name: 'AbortError' })
  })

  // 收到响应头后仍可能等待响应体，超时必须覆盖这段时间。
  it('keeps the timeout active while reading the response body', async () => {
    vi.useFakeTimers()
    vi.stubGlobal('fetch', vi.fn(async (_url: string, init: RequestInit) => ({
      ok: true,
      status: 200,
      headers: new Headers({ 'Content-Type': 'application/json' }),
      text: () => new Promise((_resolve, reject) => {
        init.signal?.addEventListener('abort', () => reject(init.signal?.reason))
      }),
    })))
    const pending = request('GET /api/chat-spaces', {}, { timeoutMs: 5 })
    const assertion = expect(pending).rejects.toMatchObject({ code: 'timeout' })
    await vi.advanceTimersByTimeAsync(5)
    await assertion
  })

  // 网络失败不依赖服务端错误信封。
  it('normalizes network failures', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('offline')))
    await expect(request('GET /api/chat-spaces', {}))
      .rejects.toMatchObject({ name: 'ApiError', code: 'network_error', message: 'offline' })
  })
})
