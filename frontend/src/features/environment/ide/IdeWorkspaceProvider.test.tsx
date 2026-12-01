import { fireEvent, render, screen } from '@testing-library/react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { expect, it, vi } from 'vitest'
import { ApplicationEventProvider } from '@/shared/app-events'
import { FakeWebSocketHarness } from '@/test-support/fake-websocket'
import { environmentService } from '@/features/environment/environment-service'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { IdeWorkspaceProvider } from './IdeWorkspaceProvider'
import { useIdeWorkspace } from './ide-workspace-context'
import { saveIdeSession } from './ide-session-state'
import { openIdeView, readIdeView } from './environment-ide-service'

vi.mock('@/features/environment/environment-service', () => ({ environmentService: { listEnvironmentSummaries: vi.fn() } }))
vi.mock('./environment-ide-service', () => ({ openIdeView: vi.fn(), readIdeView: vi.fn() }))

const ENV = 'a1000000-0000-4000-8000-000000000001'
const VIEW = 'c1000000-0000-4000-8000-000000000001'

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
    [VIEW]: { environmentId: ENV, viewId: VIEW, daemonInstanceId: 'd1000000-0000-4000-8000-000000000001', bindingEpoch: '1' },
  }, storage)).toBe(true)
  vi.mocked(environmentService.listEnvironmentSummaries).mockResolvedValue([{ id: ENV, name: 'Dev', status: 'READY', ready: true, capabilities: [] }])
  const sockets = new FakeWebSocketHarness()
  render(<QueryClientProvider client={new QueryClient()}>
    <ApplicationEventProvider url="ws://test/ws/events" socketFactory={sockets.factory}>
      <IdeWorkspaceProvider userId="u-1" storage={storage}><Probe /></IdeWorkspaceProvider>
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
  expect(readIdeView).not.toHaveBeenCalled()
  expect(openIdeView).not.toHaveBeenCalled()
})
