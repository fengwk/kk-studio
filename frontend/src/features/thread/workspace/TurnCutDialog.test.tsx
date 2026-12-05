import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { TurnCutDialog } from '@/features/thread/workspace/TurnCutDialog'
import { ApiError, request } from '@/shared/api/client'

vi.mock('@/shared/api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/shared/api/client')>()
  return { ...actual, request: vi.fn() }
})

const mockedRequest = vi.mocked(request)

function renderDialog(kind: 'branch' | 'fork', props: Partial<Parameters<typeof TurnCutDialog>[0]> = {}) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const onCreated = vi.fn()
  const onClose = vi.fn()
  const result = render(
    <QueryClientProvider client={queryClient}>
      <TurnCutDialog
        kind={kind}
        initialName={kind === 'branch' ? '分支 1' : '会话 · 分叉'}
        spaceId="space-1"
        sessionId="sess-1"
        sourceThreadId="thread-1"
        turnEndEntryId="entry-1"
        placement={kind === 'fork' ? { environmentId: 'env-1', cwd: '/workspace' } : undefined}
        hasUnsent={false}
        onCreated={onCreated}
        onClose={onClose}
        {...props}
      />
    </QueryClientProvider>,
  )
  return { ...result, onCreated, onClose }
}

describe('TurnCutDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  afterEach(() => {
    cleanup()
  })

  it('creates a branch, handles name conflict, resets error on input, and succeeds on retry', async () => {
    const user = userEvent.setup()
    mockedRequest
      .mockRejectedValueOnce(new ApiError('exists', 409, 'THREAD_NAME_EXISTS', undefined, 'THREAD_NAME_EXISTS'))
      .mockResolvedValueOnce({ sessionId: 'sess-1', threadId: 'branch-2' })

    const { onCreated } = renderDialog('branch')
    expect(screen.getByRole('heading', { name: '从此处分支' })).toBeInTheDocument()

    const input = screen.getByLabelText('分支名称') as HTMLInputElement
    expect(input.value).toBe('分支 1')

    await user.click(screen.getByRole('button', { name: '创建' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('此会话已有同名 Thread 或草稿，请换一个名称。')

    await user.clear(input)
    // Empty name disables submit
    expect(screen.getByRole('button', { name: '创建' })).toBeDisabled()
    expect(screen.queryByRole('alert')).toBeNull()

    await user.type(input, '  新分支  ')
    await user.click(screen.getByRole('button', { name: '创建' }))
    await waitFor(() => expect(onCreated).toHaveBeenCalledWith('branch-2'))
    expect(mockedRequest).toHaveBeenLastCalledWith(
      'POST /api/workspaces/{workspaceId}/sessions/{id}/branches',
      {
        path: { workspaceId: 'space-1', id: 'sess-1' },
        body: { title: '新分支', sourceThreadId: 'thread-1', turnEndEntryId: 'entry-1' },
      },
      { idempotencyKey: expect.any(String) },
    )
  })

  it('disables fork creation without a current source placement', async () => {
    renderDialog('fork', { placement: null })
    expect(screen.getByRole('button', { name: '创建' })).toBeDisabled()
    expect(mockedRequest).not.toHaveBeenCalled()
  })

  it('retries an unknown fork result with the same request and lets the user close the dialog', async () => {
    const user = userEvent.setup()
    mockedRequest.mockRejectedValue(new Error('server error'))

    const { onClose } = renderDialog('fork')
    expect(screen.getByRole('heading', { name: '从此处新建会话' })).toBeInTheDocument()
    expect(screen.getByLabelText('会话名称')).toHaveValue('会话 · 分叉')

    await user.click(screen.getByRole('button', { name: '创建' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('未收到创建回执')
    expect(mockedRequest).toHaveBeenCalledWith(
      'POST /api/chat-spaces/{spaceId}/forks',
      {
        path: { spaceId: 'space-1' },
        body: {
          sourceSessionId: 'sess-1', sourceThreadId: 'thread-1', turnEndEntryId: 'entry-1',
          title: '会话 · 分叉', environmentId: 'env-1', cwd: '/workspace',
        },
      },
      { idempotencyKey: expect.any(String) },
    )

    expect(screen.getByLabelText('会话名称')).toBeDisabled()
    await user.click(screen.getByRole('button', { name: '重试创建' }))
    await screen.findByRole('alert')
    expect(mockedRequest.mock.calls).toHaveLength(2)
    expect(mockedRequest.mock.calls[1]).toEqual(mockedRequest.mock.calls[0])

    await user.click(screen.getByRole('button', { name: '取消' }))
    expect(onClose).toHaveBeenCalledTimes(1)
  })
})
