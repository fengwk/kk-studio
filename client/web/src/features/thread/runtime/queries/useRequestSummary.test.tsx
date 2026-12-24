import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, renderHook, waitFor } from '@testing-library/react'
import type { ReactNode } from 'react'
import { describe, expect, it, vi, beforeEach } from 'vitest'
import { useRequestSummary, useHistoricalRequestPreview } from '@/features/thread/runtime/queries/useRequestSummary'
import { harnessService } from '@/shared/api/harness-service'
import type {
  HarnessProviderRequestPreviewDTO,
  HarnessRequestSummaryDTO,
} from '@/shared/api/generated/contracts'

vi.mock('@/shared/api/harness-service', () => ({
  harnessService: {
    getRequestSummary: vi.fn(),
    previewHistoricalRequest: vi.fn(),
  },
}))

function sampleSummary(): HarnessRequestSummaryDTO {
  return {
    messages: [{ role: 'USER', contentCount: 1 }],
  }
}

describe('useRequestSummary', () => {
  let queryClient: QueryClient

  beforeEach(() => {
    vi.clearAllMocks()
    queryClient = new QueryClient({
      defaultOptions: {
        queries: { retry: false, gcTime: 0 },
      },
    })
    vi.mocked(harnessService.getRequestSummary).mockResolvedValue(sampleSummary())
  })

  function wrapper({ children }: { children: ReactNode }) {
    return <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
  }

  it('follows invocation identity while execution stays continuously working', async () => {
    const { result, rerender } = renderHook(
      ({ revision }) => useRequestSummary('thread-1', true, revision),
      {
        wrapper,
        initialProps: { revision: 'v1|head-1|model-1' },
      },
    )

    await waitFor(() => {
      expect(result.current.summary?.messages).toEqual([{ role: 'USER', contentCount: 1 }])
    })
    expect(harnessService.getRequestSummary).toHaveBeenCalledTimes(1)

    // 同一调用进入下一阶段：历史未变，不重新读取。
    rerender({ revision: 'v1|head-1|model-1' })
    expect(harnessService.getRequestSummary).toHaveBeenCalledTimes(1)

    // 下一模型调用开始，working 没有经过 false，但调用身份已经改变。
    rerender({ revision: 'v2|head-2|model-2' })
    await waitFor(() => {
      expect(harnessService.getRequestSummary).toHaveBeenCalledTimes(2)
    })
  })

  it('disables query and does not send requests when disabled', () => {
    const { result } = renderHook(
      () => useRequestSummary('thread-1', false, 'v1|head-1|'),
      { wrapper },
    )
    expect(harnessService.getRequestSummary).not.toHaveBeenCalled()
    expect(result.current.summary).toBeNull()
    expect(result.current.loading).toBe(false)
  })

  it('isolates late responses from earlier identities', async () => {
    let finishFirst!: (value: HarnessRequestSummaryDTO) => void
    let finishSecond!: (value: HarnessRequestSummaryDTO) => void
    vi.mocked(harnessService.getRequestSummary)
      .mockImplementationOnce(() => new Promise((resolve) => { finishFirst = resolve }))
      .mockImplementationOnce(() => new Promise((resolve) => { finishSecond = resolve }))

    const { result, rerender } = renderHook(
      ({ revision }) => useRequestSummary('thread-1', true, revision),
      {
        wrapper,
        initialProps: { revision: 'v1|head-1|model-1' },
      },
    )

    expect(harnessService.getRequestSummary).toHaveBeenNthCalledWith(1, 'thread-1')
    expect(result.current.loading).toBe(true)

    rerender({ revision: 'v2|head-2|model-2' })
    expect(harnessService.getRequestSummary).toHaveBeenNthCalledWith(2, 'thread-1')
    expect(result.current.summary).toBeNull()

    await act(async () => {
      finishSecond({ messages: [{ role: 'ASSISTANT', contentCount: 2 }] })
    })
    await waitFor(() => expect(result.current.summary?.messages?.[0]?.role).toBe('ASSISTANT'))

    // 旧身份的慢响应随后到达：只落在已废弃的旧 queryKey 上，绝不覆盖当前数据。
    await act(async () => {
      finishFirst({ messages: [{ role: 'USER', contentCount: 1 }] })
    })
    expect(result.current.summary?.messages).toEqual([{ role: 'ASSISTANT', contentCount: 2 }])
  })
})

describe('useHistoricalRequestPreview', () => {
  let queryClient: QueryClient

  beforeEach(() => {
    vi.clearAllMocks()
    queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false, gcTime: 0 } },
    })
    vi.mocked(harnessService.previewHistoricalRequest).mockResolvedValue(samplePreview())
  })

  function wrapper({ children }: { children: ReactNode }) {
    return <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
  }

  function samplePreview(): HarnessProviderRequestPreviewDTO {
    return {
      recordedAt: 1789948800,
      modelName: 'm',
      messages: [{ role: 'USER', contentCount: 1 }],
      sourceHeadEntryId: 'head-1',
    }
  }

  // 意图：只有显式 request(entryId) 才发 GET；未选中时保持静默（不查询、不写入）。
  it('fetches on demand only and stays silent before any selection', async () => {
    const { result } = renderHook(() => useHistoricalRequestPreview('session-1', 'view-1'), { wrapper })

    expect(harnessService.previewHistoricalRequest).not.toHaveBeenCalled()
    expect(result.current.preview).toBeNull()

    act(() => result.current.request('assistant-1'))
    await waitFor(() => {
      expect(result.current.preview?.recordedAt).toBe(1789948800)
    })
    expect(harnessService.previewHistoricalRequest).toHaveBeenCalledTimes(1)
    expect(harnessService.previewHistoricalRequest).toHaveBeenCalledWith('session-1', 'assistant-1')
    act(() => result.current.request('assistant-1'))
    expect(result.current.preview).toBeNull()
    await waitFor(() => expect(harnessService.previewHistoricalRequest).toHaveBeenCalledTimes(2))

    // 切换到另一条历史 Entry 会发起一次新的只读 GET
    act(() => result.current.request('assistant-2'))
    await waitFor(() => {
      expect(harnessService.previewHistoricalRequest).toHaveBeenCalledTimes(3)
    })

    act(() => result.current.dismiss())
    expect(result.current.preview).toBeNull()
    expect(result.current.entryId).toBeNull()
  })

  // 意图：没有 session 时即使请求也不发 GET（不伪造结果）。
  it('does not fetch without a session id', () => {
    const { result } = renderHook(() => useHistoricalRequestPreview(null, 'view-1'), { wrapper })
    act(() => result.current.request('assistant-1'))
    expect(harnessService.previewHistoricalRequest).not.toHaveBeenCalled()
    expect(result.current.preview).toBeNull()
  })
})
describe('request source fences', () => {
  function setup() {
    vi.clearAllMocks()
    const client = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } })
    const wrapper = ({ children }: { children: ReactNode }) => (
      <QueryClientProvider client={client}>{children}</QueryClientProvider>
    )
    return { client, wrapper }
  }

  it('isolates late invocation results and separates read errors', async () => {
    const { wrapper } = setup()
    let finish!: (value: HarnessRequestSummaryDTO) => void
    vi.mocked(harnessService.getRequestSummary)
      .mockImplementationOnce(() => new Promise((resolve) => { finish = resolve }))
      .mockRejectedValueOnce(new Error('read failed'))
    const { result, rerender } = renderHook(
      ({ id, enabled }) => useRequestSummary(id, enabled, id),
      { wrapper, initialProps: { id: 'old', enabled: true } },
    )
    expect(result.current.loading).toBe(true)
    rerender({ id: 'new', enabled: true })
    await waitFor(() => expect(result.current.error).toBeInstanceOf(Error))
    await act(async () => finish(sampleSummary()))
    expect(result.current.summary).toBeNull()
    rerender({ id: 'new', enabled: false })
    expect(result.current.loading).toBe(false)
    expect(result.current.summary).toBeNull()
  })

  it.each(['session', 'view', 'entry', 'dismiss'])('rejects late historical results after %s changes', async (change) => {
    const { wrapper } = setup()
    const preview: HarnessProviderRequestPreviewDTO = {
      modelName: 'm',
      messages: [{ role: 'USER', contentCount: 1 }],
      sourceHeadEntryId: 'head',
      recordedAt: 1790504400,
    }
    let finish!: (value: HarnessProviderRequestPreviewDTO) => void
    vi.mocked(harnessService.previewHistoricalRequest)
      .mockImplementationOnce(() => new Promise((resolve) => { finish = resolve }))
      .mockResolvedValue({ ...preview, messages: [{ role: 'ASSISTANT', contentCount: 2 }] })
    const { result, rerender } = renderHook(
      ({ session, view }) => useHistoricalRequestPreview(session, view),
      { wrapper, initialProps: { session: 's1', view: 'v1' } },
    )
    act(() => result.current.request('old'))
    expect(result.current.loading).toBe(true)
    if (change === 'session') rerender({ session: 's2', view: 'v1' })
    if (change === 'view') rerender({ session: 's1', view: 'v2' })
    if (change === 'entry') {
      act(() => result.current.request('new'))
      await waitFor(() => expect(result.current.preview?.messages).toEqual([{ role: 'ASSISTANT', contentCount: 2 }]))
    }
    if (change === 'dismiss') act(() => result.current.dismiss())
    await act(async () => finish(preview))
    expect(JSON.stringify(result.current.preview?.messages ?? null)).toBe(
      change === 'entry' ? '[{"role":"ASSISTANT","contentCount":2}]' : 'null',
    )
  })

  it('keeps historical read errors explicit and clears on dismiss', async () => {
    const { wrapper } = setup()
    vi.mocked(harnessService.previewHistoricalRequest).mockRejectedValue(new Error('read failed'))
    const { result } = renderHook(() => useHistoricalRequestPreview('s', 'v'), { wrapper })
    act(() => result.current.request('e'))
    await waitFor(() => expect(result.current.error).toBeInstanceOf(Error))
    expect(result.current.loading).toBe(false)
    act(() => result.current.dismiss())
    expect(result.current.error).toBeNull()
  })
})
