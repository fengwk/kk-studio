import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { agentService } from '@/shared/api/agent-service'
import type { ChatSpaceSessionCreateDTO } from '@/shared/api/generated/contracts'
import { SessionCreationDialog } from '@/features/chat-space/SessionCreationDialog'
import * as chatSpaceApi from '@/features/chat-space/chat-space-api'
import { ApplicationEventProvider } from '@/shared/app-events'
import { TempFileError } from '@/platform/mux/tempFile'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'

let queryClient: QueryClient
let sockets: FakeApplicationEventChannelHarness

type UploadTarget = { chatSpaceId: string; environmentId: string; cwd: string; createKey?: string; sessionId?: string }

beforeEach(() => {
  queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } })
  sockets = new FakeApplicationEventChannelHarness()
  vi.spyOn(agentService, 'listAgents').mockResolvedValue([
    { id: 'agent-id', name: 'Agent', archived: false },
  ] as never)
  vi.spyOn(chatSpaceApi, 'listChatSpaceAgents').mockResolvedValue([])
  vi.spyOn(chatSpaceApi, 'listChatSpaceEnvironments').mockResolvedValue([
    { id: 'environment-id', name: 'Environment', ownerId: 'user-id', sharedInSpace: false, status: 'READY', ready: true, statusExpiresAt: null },
  ])
})

afterEach(() => {
  cleanup()
  queryClient.clear()
  vi.restoreAllMocks()
})

function renderDialog(onCreate: (body: ChatSpaceSessionCreateDTO, key: string) => Promise<void>) {
  return render(<MemoryRouter initialEntries={['/spaces/space-id']}><QueryClientProvider client={queryClient}>
    <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
      <SessionCreationDialog spaceId="space-id" userId="user-id" onCreate={onCreate} onCancel={vi.fn()} />
    </ApplicationEventProvider>
  </QueryClientProvider></MemoryRouter>)
}

describe('SessionCreationDialog', () => {
  it('shows the no-agent hint and links to Agent settings when both catalogs are empty', async () => {
    vi.spyOn(agentService, 'listAgents').mockResolvedValue([])
    renderDialog(vi.fn())

    // The empty catalogs give a way to set up an Agent without changing the form labels.
    expect(await screen.findByRole('alert')).toHaveTextContent('没有可用的 Agent。')
    expect(screen.getByRole('link', { name: '打开 Agent 设置' })).toHaveAttribute('href', '/settings/agents')
  })

  it('uploads with the creation binding and reuses the receipt, key, and frozen request on retries', async () => {
    const user = userEvent.setup()
    const uploadCalls: { operationId: string; target: UploadTarget; reconcile: boolean }[] = []
    const bindSpy = vi.spyOn(await import('@/platform/mux/temp-attachments'), 'bindTempAttachmentUpload')
      .mockImplementation((_events, target) => async (operationId, _file, _progress, _signal, reconcile) => {
        uploadCalls.push({ operationId, target, reconcile })
        if (!reconcile) throw new TempFileError('CONNECTION_LOST')
        return 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee'
      })
    const onCreate = vi.fn()
      .mockRejectedValueOnce(new Error('unknown create outcome'))
      .mockResolvedValue(undefined)
    renderDialog(onCreate)
    await waitFor(() => expect(screen.getByLabelText('环境')).toHaveAttribute('data-value', 'environment-id'))

    const file = new File(['payload'], 'notes.txt', { type: 'text/plain' })
    fireEvent.change(screen.getByLabelText('附件'), { target: { files: [file] } })
    const retryUpload = await screen.findByRole('button', { name: '重试上传 notes.txt' })
    await user.click(retryUpload)
    await screen.findByText('已上传')

    await user.type(screen.getByLabelText('标题'), 'New session')
    await user.click(screen.getByRole('button', { name: '创建会话' }))
    await screen.findByRole('button', { name: '重试创建' })
    await user.click(screen.getByRole('button', { name: '重试创建' }))

    await waitFor(() => expect(onCreate).toHaveBeenCalledTimes(2))
    const firstCall = onCreate.mock.calls[0]!
    const retryCall = onCreate.mock.calls[1]!
    expect(retryCall).toEqual(firstCall)
    expect(retryCall[0]).toMatchObject({
      title: 'New session',
      environmentId: 'environment-id',
      cwd: '/',
      agentId: 'agent-id',
      contents: [{ type: 'TEMP_ATTACHMENT', receiptId: 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee' }],
    })
    expect(uploadCalls).toHaveLength(2)
    expect(uploadCalls[1]!.operationId).toBe(uploadCalls[0]!.operationId)
    expect(uploadCalls.map(call => call.reconcile)).toEqual([false, true])
    expect(uploadCalls[0]!.target).toMatchObject({
      chatSpaceId: 'space-id', environmentId: 'environment-id', cwd: '/',
    })
    expect(uploadCalls[1]!.target).toEqual(uploadCalls[0]!.target)
    expect(uploadCalls[0]!.target.createKey).toBe(firstCall[1])
    expect(bindSpy).toHaveBeenCalledTimes(2)
  })
})
