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
const SESSION_ID = '11111111-2222-3333-4444-555555555555'
const BLOB_ID = '22222222-3333-4444-5555-666666666666'
const THREAD_ID = '33333333-4444-5555-6666-777777777777'

describe('ThreadPane session blob URL resolution', () => {
  beforeEach(() => {
    setLocale('zh-CN')
    apiRequest.mockReset()
  })

  it('signs session attachments via the projection sessionId', async () => {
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
        entryId: 'entry-call',
        sessionId: SESSION_ID,
        parentEntryId: null,
        entryType: 'MESSAGE',
        payload: {
          message: {
            role: 'ASSISTANT',
            contents: [{
              type: 'tool_call',
              toolCallId: 'call-diagram',
              toolName: 'read',
              rendererKey: 'read',
              argumentsJson: '{}',
            }],
          },
        },
        createdAt: 1774958400000,
        usageCost: null,
      },
      {
        entryId: 'entry-1',
        sessionId: SESSION_ID,
        parentEntryId: 'entry-call',
        entryType: 'MESSAGE',
        payload: {
          message: {
            role: 'TOOL',
            contents: [{
              type: 'tool_result',
              toolCallId: 'call-diagram',
              toolName: 'read',
              rendererKey: 'read',
              error: false,
              detailsJson: '{}',
              contents: [{
                type: 'resource',
                blobId: BLOB_ID,
                name: 'diagram.png',
                mediaType: 'image/png',
              }],
            }],
          },
          toolResultMetadata: {
            assistantEntryId: 'entry-call',
            callIndex: 0,
            status: 'SUCCEEDED',
          },
        },
        createdAt: 1774958400001,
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

    const user = userEvent.setup()
    await user.click(screen.getByRole('button', { name: '展开详情' }))
    const image = await screen.findByRole('img', { name: 'diagram.png' })
    expect(image).toHaveAttribute('src', 'https://s3.test/prev.webp')
    await user.click(screen.getByRole('button', { name: '权限模式' }))
    await user.click(screen.getByRole('option', { name: '默认' }))
    expect(permissionChange).toHaveBeenCalledExactlyOnceWith(false)
    expect(apiRequest).toHaveBeenCalledWith(
      'POST /api/harness/sessions/{sessionId}/blobs/{blobId}/download-url',
      { path: { sessionId: SESSION_ID, blobId: BLOB_ID } },
      { signal: undefined },
    )
    expect(apiRequest).toHaveBeenCalledWith(
      'POST /api/harness/sessions/{sessionId}/blobs/{blobId}/preview-url',
      { path: { sessionId: SESSION_ID, blobId: BLOB_ID } },
      { signal: undefined },
    )
  })
})
