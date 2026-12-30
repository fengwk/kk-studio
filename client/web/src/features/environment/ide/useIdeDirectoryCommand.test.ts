import { renderHook } from '@testing-library/react'
import { expect, it, vi } from 'vitest'
import { useIdeDirectoryCommand } from '@/features/environment/ide/useIdeDirectoryCommand'
import type { IdeViewState } from '@/features/environment/ide/ide-view-state'

const changeIdeViewDirectory = vi.hoisted(() => vi.fn())
vi.mock('@/features/environment/ide/environment-ide-service', () => ({ changeIdeViewDirectory }))

const viewId = 'c1000000-0000-4000-8000-000000000001'
const browserSessionId = 'b1000000-0000-4000-8000-000000000001'
const identity = {
  eventNodeId: 'e1000000-0000-4000-8000-000000000001',
  connectionId: 'f1000000-0000-4000-8000-000000000001',
  heartbeatIntervalMillis: '20000',
}
const view: IdeViewState = {
  ...identity,
  viewId,
  environmentId: '2701131776000000001',
  chatSpaceId: '2852126720000000001',
  claimId: 'a1000000-0000-4000-8000-000000000001',
  daemonInstanceId: 'd1000000-0000-4000-8000-000000000001',
  bindingEpoch: '7',
  workspacePath: '/srv/workspace',
  mode: 'resume',
  status: 'ready',
  attempt: 1,
  iframeLoaded: true,
  workbenchReady: true,
}

it.each(['removed', 'attempt', 'epoch', 'closing', 'connection', 'unchanged'])(
  'checks the directory target after usage ACK: %s', async (scenario) => {
    changeIdeViewDirectory.mockReset().mockResolvedValue({ ...view, browserSessionId, directory: '/next', state: 'OPEN' })
    let acknowledge!: () => void
    const pending = new Promise<void>((resolve) => { acknowledge = resolve })
    const viewsRef = { current: { [viewId]: view } as Record<string, IdeViewState> }
    const identityRef = { current: identity }
    const { result } = renderHook(() => useIdeDirectoryCommand({
      viewsRef,
      identityRef,
      sessionRef: { current: { browserSessionId, status: 'ready', sessionSaved: true } },
      registerUsageNow: () => pending,
      updateView: vi.fn(),
      writeSession: () => true,
      reconcile: vi.fn(),
    }))
    const command = result.current.changeDirectory(viewId, '/next')
    expect(changeIdeViewDirectory).not.toHaveBeenCalled()
    switch (scenario) {
      case 'removed': viewsRef.current = {}; break
      case 'attempt': viewsRef.current[viewId] = { ...view, attempt: 2 }; break
      case 'epoch': viewsRef.current[viewId] = { ...view, bindingEpoch: '8' }; break
      case 'closing': viewsRef.current[viewId] = { ...view, closeInFlight: true }; break
      case 'connection': identityRef.current = { ...identity, connectionId: 'f1000000-0000-4000-8000-000000000002' }; break
      case 'unchanged': viewsRef.current[viewId] = { ...view }; break
    }
    acknowledge()
    const outcome = await command
    if (scenario === 'unchanged') {
      expect(changeIdeViewDirectory).toHaveBeenCalledTimes(1)
      expect(outcome.ok).toBe(true)
    } else {
      expect(changeIdeViewDirectory).not.toHaveBeenCalled()
      expect(outcome).toEqual({ ok: false, message: 'binding-changed' })
    }
  },
)
