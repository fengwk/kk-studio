import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ThreadPane } from '@/features/thread/runtime/panes/ThreadPane'
import type { ThreadProjection } from '@/features/thread/runtime/useThreadProjection'
import { buildThreadTimeline } from '@/features/thread/runtime/thread-timeline/thread-timeline'
import { request } from '@/shared/api/client'
import { setLocale } from '@/shared/i18n'

vi.mock('@/shared/api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/shared/api/client')>()
  return { ...actual, request: vi.fn() }
})

const apiRequest = vi.mocked(request)
const SESSION_ID = '286424977992236885'
const FILE_TOKEN = '00000000-0000-0000-0000-000000000001'
const THREAD_ID = '859124813989131639'

describe('ThreadPane', () => {
  beforeEach(() => {
    setLocale('zh-CN')
    apiRequest.mockReset()
  })

  it('only invites sending in an empty pane with input controls', () => {
    const projection = {
      threadId: THREAD_ID, sessionId: SESSION_ID, isRoot: true, bodyRef: { current: null },
      timeline: buildThreadTimeline([], [], []), entries: [], jobs: [], toolInvocations: [],
      messagesLoading: false, messagesError: null, snapshotQuery: {},
    } as unknown as ThreadProjection
    const client = new QueryClient()
    const pane = (editable: boolean) => (
      <QueryClientProvider client={client}>
        <ThreadPane projection={projection} environment={null} activity={{}} views={{ initialConversationScrollTop: null }}
          controls={editable ? <textarea /> : undefined} />
      </QueryClientProvider>
    )
    const { rerender } = render(pane(true))
    expect(screen.getByRole('log')).toHaveTextContent('发送消息，开始对话')
    expect(screen.getByRole('log')).toHaveTextContent('Enter 发送 · Shift+Enter 换行')
    rerender(pane(false))
    expect(screen.getByRole('log')).toHaveTextContent('暂无消息')
    expect(screen.getByRole('log')).not.toHaveTextContent(/发送消息|Enter/)
  })

  it('signs attachments by file token only', async () => {
    apiRequest
      .mockResolvedValueOnce({
        method: 'GET',
        url: 'https://s3.test/orig.png',
        headers: {},
        expiresAt: 1786492800000,
        mediaType: 'image/png',
        sizeBytes: '42',
      })
      .mockResolvedValueOnce({
        method: 'GET',
        url: 'https://s3.test/prev.webp',
        headers: {},
        expiresAt: 1786492800000,
        mediaType: null,
        sizeBytes: null,
      })

    const timeline = buildThreadTimeline([
      {
        entryId: 'entry-1',
        sessionId: SESSION_ID,
        parentEntryId: null,
        entryType: 'CUSTOM_MESSAGE',
        payload: {
          message: {
            role: 'USER',
            contents: [{
              type: 'resource',
              fileToken: FILE_TOKEN,
              name: 'diagram.png',
              mediaType: 'image/png',
            }],
          },
        },
        createdAt: 1774958400000,
        usageCost: null,
      },
    ], [], [], null, new Map(), [], null)

    const projection = {
      threadId: THREAD_ID,
      sessionId: SESSION_ID,
      models: [],
      thread: undefined,
      bound: false,
      unavailable: false,
      isRoot: true,
      title: THREAD_ID,
      timeline,
      events: [],
      contextWindow: undefined,
      branchUsage: null,
      working: false,
      entries: [],
      jobs: [],
      messagesLoading: false,
      messagesError: null,
      retrySnapshotSync: vi.fn(),
      bodyRef: { current: null },
      queuedCommands: [],
      queuedCustomMessages: [],
      stopReceipts: [],
      unconfirmedExecutions: [],
      activeAssistantOutput: null,
      toolInvocations: [],
      generationFailures: [],
      snapshotQuery: {} as ThreadProjection['snapshotQuery'],
    } as unknown as ThreadProjection

    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const permissionChange = vi.fn()
    render(
      <QueryClientProvider client={client}>
        <ThreadPane
          projection={projection}
          environment={null}
          activity={{}}
          views={{ initialConversationScrollTop: null }}
          permission={{ yoloEnabled: true, disabled: false, onChange: permissionChange }}
        />
      </QueryClientProvider>,
    )

    const image = await screen.findByRole('img', { name: 'diagram.png' })
    expect(image).toHaveAttribute('src', 'https://s3.test/prev.webp')
    const user = userEvent.setup()
    await user.click(screen.getByRole('button', { name: '权限模式' }))
    await user.click(screen.getByRole('option', { name: '默认' }))
    expect(permissionChange).toHaveBeenCalledExactlyOnceWith(false)
    expect(apiRequest).toHaveBeenCalledWith(
      'POST /api/harness/files/download-url',
      { query: { fileToken: FILE_TOKEN } },
      { signal: expect.any(AbortSignal) },
    )
    expect(apiRequest).toHaveBeenCalledWith(
      'POST /api/harness/files/preview-url',
      { query: { fileToken: FILE_TOKEN } },
      { signal: expect.any(AbortSignal) },
    )
  })
})
