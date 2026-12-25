import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { expect, it, vi } from 'vitest'
import { ApplicationEventProvider } from '@/platform/app-events'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import { listChatSpaceEnvironments } from '@/features/chat-space/chat-space-api'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { chatSpaceKeys } from '@/features/chat-space/queries'
import { IdeBrowserSessionProvider } from './IdeBrowserSessionProvider'
import { IdeWorkspaceProvider } from './IdeWorkspaceProvider'
import { useIdeWorkspace } from './ide-workspace-context'
import { saveIdeSession } from './ide-session-state'
import { openIdeView } from './environment-ide-service'

vi.mock('@/features/chat-space/chat-space-api', () => ({ listChatSpaceEnvironments: vi.fn() }))
vi.mock('./environment-ide-service', () => ({ openIdeView: vi.fn() }))

const ENV = 'a1000000-0000-4000-8000-000000000001'
const VIEW = 'c1000000-0000-4000-8000-000000000001'
const CHAT_SPACE = 'aa000000-0000-4000-8000-000000000001'

// 意图：侧栏与 New Window 每次打开都派生独立 UUID，不复用已恢复或已打开的视图，也不提前发起 claim。
it('always derives an independent UUID without reusing recovered views or claiming before placement', async () => {
  const result = vi.fn()
  function Probe() {
    const { resolveTarget, environments } = useIdeWorkspace()
    return environments.length > 0 && <button onClick={() => {
      result(resolveTarget(ENV), resolveTarget(ENV))
    }}>Resolve</button>
  }
  const data = new Map<string, string>()
  const storage = { sessionStorage: { getItem: (key: string) => data.get(key) ?? null,
    setItem: (key: string, value: string) => { data.set(key, value) } } }
  expect(saveIdeSession('u-1', 'b1000000-0000-4000-8000-000000000001', {
    [VIEW]: { environmentId: ENV, viewId: VIEW, chatSpaceId: CHAT_SPACE, daemonInstanceId: 'd1000000-0000-4000-8000-000000000001', bindingEpoch: '1' },
  }, storage)).toBe(true)
  vi.mocked(listChatSpaceEnvironments).mockResolvedValue([{ id: ENV, name: 'Dev', ownerId: 'u-1', sharedInSpace: false, status: 'READY', ready: true, capabilities: [] }])
  const sockets = new FakeApplicationEventChannelHarness()
  render(<QueryClientProvider client={new QueryClient()}>
    <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
      <IdeBrowserSessionProvider userId="u-1" storage={storage}>
        <IdeWorkspaceProvider userId="u-1" chatSpaceId={CHAT_SPACE}><Probe /></IdeWorkspaceProvider>
      </IdeBrowserSessionProvider>
    </ApplicationEventProvider>
  </QueryClientProvider>)
  fireEvent.click(await screen.findByRole('button', { name: 'Resolve' }))
  expect(result).toHaveBeenCalledTimes(1)
  const [first, second] = result.mock.calls[0]!
  expect(first).toMatchObject({ kind: 'vscode', environmentId: ENV })
  expect(second).toMatchObject({ kind: 'vscode', environmentId: ENV })
  expect(isCanonicalUuid(first.viewId)).toBe(true)
  expect(isCanonicalUuid(second.viewId)).toBe(true)
  expect(first.viewId).not.toBe(VIEW)
  expect(second.viewId).not.toBe(VIEW)
  expect(first.viewId).not.toBe(second.viewId)
  expect(openIdeView).not.toHaveBeenCalled()
})


it('reconciles retained environments when access verification ends during a failed refetch', async () => {
  const DAEMON = 'd1000000-0000-4000-8000-000000000001'
  const NODE = 'e1000000-0000-4000-8000-000000000001'
  const CONNECTION = 'f1000000-0000-4000-8000-000000000001'
  const data = new Map<string, string>()
  const storage = { sessionStorage: { getItem: (key: string) => data.get(key) ?? null,
    setItem: (key: string, value: string) => { data.set(key, value) } } }
  saveIdeSession('u-1', 'b1000000-0000-4000-8000-000000000001', {
    [VIEW]: { environmentId: ENV, viewId: VIEW, chatSpaceId: CHAT_SPACE, daemonInstanceId: DAEMON, bindingEpoch: '1' },
  }, storage)
  const environment = { id: ENV, name: 'Dev', ownerId: 'u-1', sharedInSpace: false, status: 'READY' as const, ready: true, capabilities: [] }
  vi.mocked(listChatSpaceEnvironments).mockResolvedValueOnce([environment])
  const sockets = new FakeApplicationEventChannelHarness()
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  function Probe() {
    const workspace = useIdeWorkspace()
    return <>
      <span data-testid="session-status">{workspace.sessionStatus}</span>
      {workspace.environments.length > 0 && <button onClick={() => workspace.ensureView(ENV, VIEW)}>Ensure</button>}
    </>
  }
  function tree(verifyingAccess: boolean) {
    return <QueryClientProvider client={client}>
      <ApplicationEventProvider url="ws://test/ws/client" channelFactory={sockets.factory}>
        <IdeBrowserSessionProvider userId="u-1" storage={storage}>
          <IdeWorkspaceProvider userId="u-1" chatSpaceId={CHAT_SPACE} verifyingAccess={verifyingAccess}>
            <Probe />
          </IdeWorkspaceProvider>
        </IdeBrowserSessionProvider>
      </ApplicationEventProvider>
    </QueryClientProvider>
  }
  const view = render(tree(true))
  await waitFor(() => expect(screen.getByTestId('session-status')).toHaveTextContent('ready'))
  fireEvent.click(await screen.findByRole('button', { name: 'Ensure' }))
  const socket = sockets.openLatest()
  act(() => socket.emitServer({
    type: 'connected',
    eventNodeId: NODE,
    connectionId: CONNECTION,
    heartbeatIntervalMillis: '20000',
  }))

  const environmentsKey = [...chatSpaceKeys.space(CHAT_SPACE), 'environments']
  vi.mocked(listChatSpaceEnvironments).mockRejectedValueOnce(new Error('offline'))
  await act(async () => {
    await client.refetchQueries({ queryKey: environmentsKey })
  })
  await waitFor(() => expect(client.getQueryCache().find({ queryKey: environmentsKey })?.state.status).toBe('error'))
  expect(client.getQueryCache().find({ queryKey: environmentsKey })?.state.data).toEqual([environment])

  view.rerender(tree(false))
  await waitFor(() => expect(socket.sentMessages().some((message) => message.type === 'ide-use')).toBe(true))
})
