import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { renderHook, waitFor } from '@testing-library/react'
import type { PropsWithChildren } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { useThreadLocalModels } from '@/features/thread/runtime/queries/useThreadLocalModels'

describe('useThreadLocalModels', () => {
  afterEach(() => vi.unstubAllGlobals())

  it('waits until the menu is enabled and sends the generated route parameters with the query signal', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({
      kind: 'OK', models: [], detail: null,
    }), { status: 200, headers: { 'Content-Type': 'application/json' } }))
    vi.stubGlobal('fetch', fetchMock)
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    function wrapper({ children }: PropsWithChildren) {
      return <QueryClientProvider client={client}>{children}</QueryClientProvider>
    }

    const hook = renderHook(({ enabled }) => useThreadLocalModels('thread-1', 'agent-1', enabled), {
      initialProps: { enabled: false },
      wrapper,
    })
    expect(fetchMock).not.toHaveBeenCalled()

    hook.rerender({ enabled: true })
    await waitFor(() => expect(hook.result.current.data?.kind).toBe('OK'))
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/harness/threads/thread-1/local-models?agentId=agent-1',
      expect.objectContaining({ signal: expect.any(AbortSignal) }),
    )
    client.clear()
  })
})
