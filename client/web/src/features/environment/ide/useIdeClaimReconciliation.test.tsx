import { act, renderHook, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { PropsWithChildren } from 'react'
import { ApplicationEventProvider } from '@/platform/app-events'
import { ApiError } from '@/shared/api/client'
import type { EnvironmentIdeViewDTO, EnvironmentStatus } from '@/shared/api/generated/contracts'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import {
  ideSessionStorageKey,
  initializeIdeSession,
  saveIdeSession,
  type IdeSessionStorage,
} from '@/features/environment/ide/ide-session-state'
import type { IdeBrowserSessionState } from '@/features/environment/ide/ide-browser-session'
import { useIdeClaimReconciliation } from '@/features/environment/ide/useIdeClaimReconciliation'
import * as ideService from '@/features/environment/ide/environment-ide-service'

vi.mock('@/features/environment/ide/environment-ide-service', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/features/environment/ide/environment-ide-service')>()
  return {
    ...actual,
    openIdeView: vi.fn(),
    applyIdeMobileLayout: vi.fn(),
    probeIdeViewSession: vi.fn(),
    renewIdeViewSession: vi.fn(),
  }
})

const openIdeViewMock = vi.mocked(ideService.openIdeView)
const probeSessionMock = vi.mocked(ideService.probeIdeViewSession)

const USER = '101'
const ENV = '2701131776000000001'
const VIEW = 'c1000000-0000-4000-8000-000000000001'
const DAEMON = 'd1000000-0000-4000-8000-000000000001'
const NODE_A = 'e1000000-0000-4000-8000-000000000001'
const NODE_B = 'e1000000-0000-4000-8000-000000000002'
const CONN_A = 'f1000000-0000-4000-8000-000000000001'
const CONN_B = 'f1000000-0000-4000-8000-000000000002'
const BROWSER = 'b1000000-0000-4000-8000-000000000001'
const IDE_ORIGIN = `${new URL(window.location.origin).protocol}//ide.example.test:8443`

class MemoryStorage implements IdeSessionStorage {
  values = new Map<string, string>()
  failWrites = false
  get sessionStorage() { return this }
  getItem(key: string) { return this.values.get(key) ?? null }
  setItem(key: string, value: string) {
    if (this.failWrites) {
      throw new Error('quota exceeded')
    }
    this.values.set(key, value)
  }
}

function makeEnvMap(): Map<string, { status: EnvironmentStatus }> {
  return new Map([[ENV, { status: 'READY' }]])
}

function connectSocket(
  harness: FakeApplicationEventChannelHarness,
  eventNodeId = NODE_A,
  connectionId = CONN_A,
  { autoAck = true }: { autoAck?: boolean } = {},
) {
  const socket = harness.openLatest()
  const ideUseFrames: Array<Record<string, unknown>> = []
  socket.emitServer({
    type: 'connected',
    eventNodeId,
    connectionId,
    heartbeatIntervalMillis: '20000',
  })
  socket.onSend = (message) => {
    if (message.type !== 'ide-use') return
    ideUseFrames.push(message as unknown as Record<string, unknown>)
    if (!autoAck) return
    const intents = message.views
      .filter((item) => 'action' in item)
      .map((item) => ({
        viewId: item.viewId,
        claimId: item.claimId,
        intentRevision: message.revision,
      }))
    socket.emitServer({ type: 'ide-use-accepted', revision: message.revision, intents })
  }
  return { socket, ideUseFrames }
}

function autoAckSocket(harness: FakeApplicationEventChannelHarness, eventNodeId = NODE_A, connectionId = CONN_A) {
  return connectSocket(harness, eventNodeId, connectionId, { autoAck: true })
}

function viewDto(
  envId: string,
  viewId: string,
  body: Parameters<typeof ideService.openIdeView>[2],
  overrides: Partial<EnvironmentIdeViewDTO> = {},
): EnvironmentIdeViewDTO {
  const bindingEpoch = overrides.bindingEpoch ?? '1'
  return {
    viewId,
    environmentId: envId,
    browserSessionId: body.browserSessionId,
    eventNodeId: body.eventNodeId,
    connectionId: body.connectionId,
    claimId: body.claimId,
    daemonInstanceId: DAEMON,
    bindingEpoch,
    directory: null,
    daemonPublicKey: null,
    p2p: null,
    workspacePath: `/srv/ide/${viewId}.code-workspace`,
    state: 'OPEN',
    requiresResume: false,
    entryUrl: `${IDE_ORIGIN}/ide/${envId}/${viewId}/__ide/bootstrap?token=t${bindingEpoch}`,
    ...overrides,
  }
}

function setupHook(
  storage = new MemoryStorage(),
  extraOptions: Partial<Parameters<typeof useIdeClaimReconciliation>[0]> = {},
) {
  const harness = new FakeApplicationEventChannelHarness()
  const initial = initializeIdeSession(USER, storage)
  const session: IdeBrowserSessionState = {
    browserSessionId: initial.browserSessionId,
    status: 'ready',
    sessionSaved: true,
  }
  const envMap = makeEnvMap()
  const wrapper = ({ children }: PropsWithChildren) => (
    <ApplicationEventProvider url="ws://test/ws/client" channelFactory={harness.factory}>
      {children}
    </ApplicationEventProvider>
  )
  const hook = renderHook(
    () => useIdeClaimReconciliation({
      userId: USER,
      storage,
      initial,
      session,
      getEnvironmentMap: () => envMap,
      onStorageStatusChange: () => {},
      ...extraOptions,
    }),
    { wrapper },
  )
  return { ...hook, harness, storage, initial }
}

describe('useIdeClaimReconciliation (single ACK + PUT + strict recover)', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('keeps an implicit layout view detached without issuing a create request', () => {
    const { result, harness } = setupHook()
    autoAckSocket(harness)

    act(() => result.current.ensureView(ENV, VIEW))

    expect(result.current.views[VIEW]).toMatchObject({ status: 'detached', environmentId: ENV, viewId: VIEW })
    expect(openIdeViewMock).not.toHaveBeenCalled()
  })

  it('does not resume the second restored pane when environment readiness overlaps queued creates', async () => {
    const second = 'c1000000-0000-4000-8000-000000000002'
    const { result, harness } = setupHook()
    act(() => { autoAckSocket(harness) })
    openIdeViewMock.mockImplementation(async (envId, viewId, body) => viewDto(envId, viewId, body))

    await act(async () => {
      result.current.ensureView(ENV, VIEW, {})
      result.current.ensureView(ENV, second, {})
      expect(result.current.viewsRef.current[second]?.status).toBe('waiting-ready')
      result.current.reconcileEnvironments(new Set([ENV]))
    })

    expect(openIdeViewMock.mock.calls.map(([, id, body]) => [id, body.action])).toEqual([
      [VIEW, 'create'], [second, 'create'],
    ])
    expect(result.current.views[second]?.status).toBe('ready')
  })

  it('creates a mounted pane still waiting when its environment becomes ready', async () => {
    const environments = makeEnvMap()
    environments.clear()
    const { result, harness } = setupHook(undefined, { getEnvironmentMap: () => environments })
    act(() => { autoAckSocket(harness) })
    openIdeViewMock.mockImplementation(async (envId, viewId, body) => viewDto(envId, viewId, body))
    act(() => result.current.ensureView(ENV, VIEW, {}))
    expect(openIdeViewMock).not.toHaveBeenCalled()

    environments.set(ENV, { status: 'READY' })
    await act(async () => result.current.reconcileEnvironments(new Set([ENV])))
    expect(openIdeViewMock).toHaveBeenCalledExactlyOnceWith(ENV, VIEW, expect.objectContaining({ action: 'create' }))
    expect(result.current.views[VIEW]?.status).toBe('ready')
  })

  it('waits after VIEW_IN_USE and automatically retries with a fresh resume claim', async () => {
    vi.useFakeTimers()
    const storage = new MemoryStorage()
    saveIdeSession(USER, BROWSER, {
      [VIEW]: { environmentId: ENV, viewId: VIEW, daemonInstanceId: DAEMON, bindingEpoch: '4' },
    }, storage)
    const { result, harness } = setupHook(storage)
    autoAckSocket(harness)
    openIdeViewMock
      .mockRejectedValueOnce(new ApiError('in use', 409, 'conflict', undefined, 'VIEW_IN_USE'))
      .mockImplementationOnce(async (envId, viewId, body) => viewDto(envId, viewId, body, { bindingEpoch: '5' }))

    await act(async () => result.current.ensureView(ENV, VIEW))
    expect(result.current.views[VIEW]?.status).toBe('waiting-release')
    const first = openIdeViewMock.mock.calls[0]?.[2]

    await act(async () => vi.advanceTimersByTimeAsync(499))
    expect(openIdeViewMock).toHaveBeenCalledTimes(1)
    await act(async () => vi.advanceTimersByTimeAsync(1))
    expect(result.current.views[VIEW]?.status).toBe('ready')
    expect(openIdeViewMock).toHaveBeenCalledTimes(2)
    const second = openIdeViewMock.mock.calls[1]?.[2]
    expect(second).toMatchObject({ action: 'resume', expectedBindingEpoch: '4' })
    expect(second?.claimId).not.toBe(first?.claimId)
    expect(second?.intentRevision).not.toBe(first?.intentRevision)
  })

  it('caps the release retry delay and cancels it when the user abandons the waiting pane', async () => {
    vi.useFakeTimers()
    const storage = new MemoryStorage()
    saveIdeSession(USER, BROWSER, {
      [VIEW]: { environmentId: ENV, viewId: VIEW, daemonInstanceId: DAEMON, bindingEpoch: '4' },
    }, storage)
    const { result, harness } = setupHook(storage)
    autoAckSocket(harness)
    openIdeViewMock.mockRejectedValue(new ApiError('in use', 409, 'conflict', undefined, 'VIEW_IN_USE'))

    await act(async () => result.current.ensureView(ENV, VIEW))
    for (const [index, delay] of [500, 1000, 2000, 4000, 8000, 8000].entries()) {
      await act(async () => vi.advanceTimersByTimeAsync(delay - 1))
      expect(openIdeViewMock).toHaveBeenCalledTimes(index + 1)
      await act(async () => vi.advanceTimersByTimeAsync(1))
      expect(openIdeViewMock).toHaveBeenCalledTimes(index + 2)
    }

    await act(async () => { expect(await result.current.closeEnvironment(VIEW, false)).toMatchObject({ ok: true }) })
    await act(async () => vi.advanceTimersByTimeAsync(16000))
    expect(result.current.views[VIEW]).toBeUndefined()
    expect(openIdeViewMock).toHaveBeenCalledTimes(7)
  })

  it('persists intentRevision from a single blocking ACK before sending one PUT', async () => {
    const storage = new MemoryStorage()
    const { result, harness } = setupHook(storage)
    const { ideUseFrames } = autoAckSocket(harness, NODE_A, CONN_A)

    let persistedBeforePut: unknown = null
    openIdeViewMock.mockImplementationOnce(async (envId, viewId, body) => {
      const saved = JSON.parse(storage.getItem(ideSessionStorageKey(USER)) ?? '{}')
      persistedBeforePut = saved.recoveryByView?.[viewId]?.pending
      return {
        viewId,
        environmentId: envId,
        browserSessionId: body.browserSessionId,
        eventNodeId: body.eventNodeId,
        connectionId: body.connectionId,
        claimId: body.claimId,
        daemonInstanceId: DAEMON,
        bindingEpoch: '1',
        directory: null,
        daemonPublicKey: null,
        p2p: null,
        workspacePath: `/srv/ide/${viewId}.code-workspace`,
        state: 'OPEN',
        requiresResume: false,
        entryUrl: `${IDE_ORIGIN}/ide/${envId}/${viewId}/__ide/bootstrap?token=t1`,
      }
    })

    act(() => {
      result.current.ensureView(ENV, VIEW, {})
    })

    await waitFor(() => {
      expect(result.current.views[VIEW]?.status).toBe('ready')
    })

    act(() => {
      result.current.ensureView(ENV, VIEW, {})
    })
    expect(openIdeViewMock).toHaveBeenCalledTimes(1)
    expect(openIdeViewMock.mock.calls[0]?.[2]).toMatchObject({ action: 'create', intentRevision: '1' })
    expect(persistedBeforePut).toMatchObject({
      action: 'create',
      viewId: VIEW,
      eventNodeId: NODE_A,
      connectionId: CONN_A,
      intentRevision: '1',
    })
    // 1st ide-use: pending create; 2nd ide-use (background non-blocking): bound item with bindingEpoch
    expect(ideUseFrames).toHaveLength(2)
    expect(ideUseFrames[0]?.views).toEqual([
      expect.objectContaining({ environmentId: ENV, viewId: VIEW, action: 'create' }),
    ])
    expect(ideUseFrames[1]?.views).toEqual([
      expect.objectContaining({ environmentId: ENV, viewId: VIEW, bindingEpoch: '1' }),
    ])
  })

  it.each([null, '/invalid'])('keeps the registered intent without replaying PUT for entryUrl %s', async (entryUrl) => {
    const { result, harness } = setupHook()
    autoAckSocket(harness)
    openIdeViewMock.mockImplementation(async (envId, viewId, body) => viewDto(envId, viewId, body, { entryUrl }))

    await act(async () => result.current.ensureView(ENV, VIEW, {}))

    expect(openIdeViewMock).toHaveBeenCalledTimes(1)
    expect(result.current.views[VIEW]).toMatchObject({
      status: 'error',
      pending: { action: 'create', claimId: openIdeViewMock.mock.calls[0]![2].claimId, intentRevision: '1' },
    })
  })

  it('refuses to send PUT if persisting intentRevision fails', async () => {
    const storage = new MemoryStorage()
    const { result, harness } = setupHook(storage)
    const socket = harness.openLatest()
    socket.emitServer({
      type: 'connected',
      eventNodeId: NODE_A,
      connectionId: CONN_A,
      heartbeatIntervalMillis: '20000',
    })
    socket.onSend = (message) => {
      if (message.type !== 'ide-use') return
      const view = message.views[0]!
      // Write fails right when persisting intentRevision after ACK.
      storage.failWrites = true
      socket.emitServer({
        type: 'ide-use-accepted',
        revision: message.revision,
        intents: [{ viewId: view.viewId, claimId: view.claimId, intentRevision: message.revision }],
      })
    }

    act(() => {
      result.current.ensureView(ENV, VIEW, {})
    })

    await waitFor(() => {
      expect(result.current.views[VIEW]?.status).toBe('error')
    })
    expect(result.current.views[VIEW]?.errorMessage).toBe('storageUnavailable')
    expect(openIdeViewMock).not.toHaveBeenCalled()
  })

  // 意图：等待 ACK 时实际断线重连（尚未拿到 intentRevision，确定未发出 PUT），应在断开期间保持 waiting-ready，
  //       并在新连接保留原 action/view/claim 重新登记 ACK 且全链路只发一次 PUT。
  it.each([
    {
      label: 'create',
      initialRecovery: undefined,
      expectedAction: 'create' as const,
      expectedPutFields: {},
      expectedEpoch: '1',
    },
    {
      label: 'resume',
      initialRecovery: {
        environmentId: ENV,
        viewId: VIEW,
        daemonInstanceId: DAEMON,
        bindingEpoch: '5',
      },
      expectedAction: 'resume' as const,
      expectedPutFields: {
        expectedDaemonInstanceId: DAEMON,
        expectedBindingEpoch: '5',
      },
      expectedEpoch: '6',
    },
  ])(
    're-registers the same $label claim on a replacement socket when disconnected before ACK without sending an earlier PUT',
    async ({ initialRecovery, expectedAction, expectedPutFields, expectedEpoch }) => {
      vi.useFakeTimers()
      const storage = new MemoryStorage()
      if (initialRecovery != null) {
        saveIdeSession(USER, BROWSER, { [VIEW]: initialRecovery }, storage)
      }
      const { result, harness } = setupHook(storage)
      const { socket: firstSocket, ideUseFrames: firstFrames } = connectSocket(
        harness,
        NODE_A,
        CONN_A,
        { autoAck: false },
      )

      await act(async () => {
        result.current.ensureView(ENV, VIEW, {})
      })
      expect(firstFrames).toHaveLength(1)
      const firstIntent = (firstFrames[0]?.views as Array<Record<string, unknown>>)?.[0]
      expect(firstIntent).toMatchObject({ environmentId: ENV, viewId: VIEW, action: expectedAction })
      const firstClaimId = String(firstIntent?.claimId)
      expect(openIdeViewMock).not.toHaveBeenCalled()

      const savedBeforeDisconnect = JSON.parse(storage.getItem(ideSessionStorageKey(USER)) ?? '{}')
      expect(savedBeforeDisconnect.recoveryByView?.[VIEW]?.pending).toMatchObject({
        action: expectedAction,
        viewId: VIEW,
        claimId: firstClaimId,
        eventNodeId: NODE_A,
        connectionId: CONN_A,
        intentRevision: null,
      })

      await act(async () => {
        firstSocket.fail()
      })
      expect(result.current.views[VIEW]?.status).toBe('waiting-ready')
      expect(openIdeViewMock).not.toHaveBeenCalled()

      await act(async () => {
        await vi.advanceTimersByTimeAsync(500)
      })
      openIdeViewMock.mockImplementationOnce(async (envId, viewId, body) =>
        viewDto(envId, viewId, body, { bindingEpoch: expectedEpoch }),
      )

      let secondFrames!: Array<Record<string, unknown>>
      await act(async () => {
        ({ ideUseFrames: secondFrames } = autoAckSocket(harness, NODE_B, CONN_B))
      })

      expect(result.current.views[VIEW]?.status).toBe('ready')
      expect(secondFrames[0]?.views).toEqual([
        expect.objectContaining({
          environmentId: ENV,
          viewId: VIEW,
          claimId: firstClaimId,
          action: expectedAction,
          ...expectedPutFields,
        }),
      ])
      expect(openIdeViewMock).toHaveBeenCalledTimes(1)
      expect(openIdeViewMock.mock.calls[0]?.[0]).toBe(ENV)
      expect(openIdeViewMock.mock.calls[0]?.[1]).toBe(VIEW)
      expect(openIdeViewMock.mock.calls[0]?.[2]).toMatchObject({
        action: expectedAction,
        claimId: firstClaimId,
        eventNodeId: NODE_B,
        connectionId: CONN_B,
        intentRevision: '1',
        ...expectedPutFields,
      })
    },
  )

  // 意图：跨刷新加载无 intentRevision 的 create 时，保留原 action 与 claimId 重新登记且只发一次 PUT。
  it('re-registers persisted pre-ACK create without intentRevision using the same claimId', async () => {
    const storage = new MemoryStorage()
    const origClaim = 'e9000000-0000-4000-8000-000000000009'
    saveIdeSession(USER, BROWSER, {
      [VIEW]: {
        environmentId: ENV,
        viewId: VIEW,
        directory: '/srv/work',
        pending: {
          action: 'create',
          viewId: VIEW,
          claimId: origClaim,
          eventNodeId: NODE_A,
          connectionId: CONN_A,
          directory: '/srv/work',
        },
      },
    }, storage)

    const { result, harness } = setupHook(storage)
    const { ideUseFrames } = autoAckSocket(harness, NODE_B, CONN_B)
    openIdeViewMock.mockImplementationOnce(async (envId, viewId, body) =>
      viewDto(envId, viewId, body, { bindingEpoch: '4', directory: '/srv/work' }),
    )

    act(() => {
      result.current.ensureView(ENV, VIEW, {})
    })
    await waitFor(() => {
      expect(result.current.views[VIEW]?.status).toBe('ready')
    })

    expect(ideUseFrames[0]?.views).toEqual([
      expect.objectContaining({ environmentId: ENV, viewId: VIEW, claimId: origClaim, action: 'create' }),
    ])
    expect(openIdeViewMock).toHaveBeenCalledTimes(1)
    expect(openIdeViewMock.mock.calls[0]?.[2]).toMatchObject({
      action: 'create',
      claimId: origClaim,
      eventNodeId: NODE_B,
      connectionId: CONN_B,
      directory: '/srv/work',
    })
  })

  // 意图：无 intentRevision 的 recover 在 preparePending 写盘失败时不得被清除，防止重试退化为旧绑定 resume 而丢失原 claim。
  it('retains pre-ACK recover across preparePending storage failure instead of falling back to resume', async () => {
    const storage = new MemoryStorage()
    const origClaim = 'e9000000-0000-4000-8000-000000000012'
    saveIdeSession(USER, BROWSER, {
      [VIEW]: {
        environmentId: ENV,
        viewId: VIEW,
        daemonInstanceId: DAEMON,
        bindingEpoch: '3',
        pending: {
          action: 'recover',
          viewId: VIEW,
          claimId: 'e9000000-0000-4000-8000-000000000011',
          eventNodeId: NODE_A,
          connectionId: CONN_A,
          originalClaimId: origClaim,
          originalEventNodeId: NODE_A,
          originalConnectionId: CONN_A,
          expectedDaemonInstanceId: DAEMON,
        },
      },
    }, storage)

    const { result, harness } = setupHook(storage)
    autoAckSocket(harness, NODE_B, CONN_B)

    storage.failWrites = true
    act(() => {
      result.current.ensureView(ENV, VIEW, {})
    })
    await waitFor(() => {
      expect(result.current.views[VIEW]?.status).toBe('error')
    })
    expect(result.current.views[VIEW]?.errorMessage).toBe('storageUnavailable')
    expect(result.current.views[VIEW]?.pending).toMatchObject({
      action: 'recover',
      originalClaimId: origClaim,
    })
    expect(openIdeViewMock).not.toHaveBeenCalled()

    storage.failWrites = false
    openIdeViewMock
      .mockImplementationOnce(async (envId, viewId, body) =>
        viewDto(envId, viewId, body, {
          eventNodeId: NODE_A,
          connectionId: CONN_A,
          claimId: origClaim,
          bindingEpoch: '3',
          requiresResume: true,
          entryUrl: null,
        }),
      )
      .mockImplementationOnce(async (envId, viewId, body) =>
        viewDto(envId, viewId, body, { bindingEpoch: '4' }),
      )

    act(() => {
      result.current.retryClaim(VIEW)
    })
    await waitFor(() => {
      expect(result.current.views[VIEW]?.status).toBe('ready')
    })
    expect(openIdeViewMock.mock.calls.map(([, , body]) => body.action)).toEqual(['recover', 'resume'])
    expect(openIdeViewMock.mock.calls[0]?.[2]).toMatchObject({
      action: 'recover',
      originalClaimId: origClaim,
      originalEventNodeId: NODE_A,
      originalConnectionId: CONN_A,
    })
  })

  it('converts persisted pending create from an older connection into recover -> explicit resume after refresh', async () => {
    const storage = new MemoryStorage()
    const origClaim = 'e9000000-0000-4000-8000-000000000009'
    saveIdeSession(USER, BROWSER, {
      [VIEW]: {
        environmentId: ENV,
        viewId: VIEW,
        pending: {
          action: 'create',
          viewId: VIEW,
          claimId: origClaim,
          eventNodeId: NODE_A,
          connectionId: CONN_A,
          intentRevision: '5',
          directory: '/srv/work',
        },
      },
    }, storage)

    const { result, harness } = setupHook(storage)
    autoAckSocket(harness, NODE_B, CONN_B)

    openIdeViewMock
      .mockResolvedValueOnce({
        viewId: VIEW,
        environmentId: ENV,
        browserSessionId: BROWSER,
        eventNodeId: NODE_A,
        connectionId: CONN_A,
        claimId: origClaim,
        daemonInstanceId: DAEMON,
        bindingEpoch: '3',
        directory: '/srv/work',
        daemonPublicKey: null,
        p2p: null,
        workspacePath: `/srv/ide/${VIEW}.code-workspace`,
        state: 'OPEN',
        requiresResume: true,
        entryUrl: null,
      })
      .mockImplementationOnce(async (envId, viewId, body) => ({
        viewId,
        environmentId: envId,
        browserSessionId: body.browserSessionId,
        eventNodeId: body.eventNodeId,
        connectionId: body.connectionId,
        claimId: body.claimId,
        daemonInstanceId: DAEMON,
        bindingEpoch: '4',
        directory: '/srv/work',
        daemonPublicKey: null,
        p2p: null,
        workspacePath: `/srv/ide/${viewId}.code-workspace`,
        state: 'OPEN',
        requiresResume: false,
        entryUrl: `${IDE_ORIGIN}/ide/${envId}/${viewId}/__ide/bootstrap?token=t4`,
      }))

    act(() => {
      result.current.ensureView(ENV, VIEW, {})
    })

    await waitFor(() => {
      expect(result.current.views[VIEW]?.status).toBe('ready')
    })

    expect(openIdeViewMock).toHaveBeenCalledTimes(2)
    expect(openIdeViewMock.mock.calls[0]?.[2]).toMatchObject({
      action: 'recover',
      originalClaimId: origClaim,
      originalEventNodeId: NODE_A,
      originalConnectionId: CONN_A,
    })
    expect(openIdeViewMock.mock.calls[0]?.[2]).not.toHaveProperty('expectedDaemonInstanceId')
    expect(openIdeViewMock.mock.calls[1]?.[2]).toMatchObject({
      action: 'resume',
      expectedDaemonInstanceId: DAEMON,
      expectedBindingEpoch: '3',
    })
    expect(result.current.views[VIEW]?.bindingEpoch).toBe('4')
  })

  it('recovers a committed resume with a lost receipt after WebSocket replacement', async () => {
    vi.useFakeTimers()
    const storage = new MemoryStorage()
    saveIdeSession(USER, BROWSER, {
      [VIEW]: { environmentId: ENV, viewId: VIEW, daemonInstanceId: DAEMON, bindingEpoch: '5' },
    }, storage)
    const { result, harness } = setupHook(storage)
    const { socket } = autoAckSocket(harness, NODE_A, CONN_A)
    let dropReceipt!: (error: ApiError) => void
    const lostReceipt = new Promise<never>((_, reject) => { dropReceipt = reject })
    const committed = {
      viewId: VIEW,
      environmentId: ENV,
      browserSessionId: BROWSER,
      eventNodeId: NODE_A,
      connectionId: CONN_A,
      daemonInstanceId: DAEMON,
      directory: null,
      daemonPublicKey: null,
      p2p: null,
      workspacePath: `/srv/ide/${VIEW}.code-workspace`,
      state: 'OPEN' as const,
      entryUrl: null,
    }
    openIdeViewMock
      .mockReturnValueOnce(lostReceipt)
      .mockImplementationOnce(async (_envId, _viewId, body) => {
        // The server confirms the original claim at epoch 8 only with a matching read-only intent.
        expect(body).toMatchObject({ action: 'recover', ...originalFence })
        expect(body).not.toHaveProperty('expectedBindingEpoch')
        return { ...committed, claimId: originalFence.originalClaimId, bindingEpoch: '8', requiresResume: true }
      })
      .mockImplementationOnce(async (_envId, _viewId, body) => ({
        ...committed,
        claimId: body.claimId,
        eventNodeId: body.eventNodeId,
        connectionId: body.connectionId,
        bindingEpoch: '12',
        requiresResume: false,
        entryUrl: `${IDE_ORIGIN}/ide/${ENV}/${VIEW}/__ide/bootstrap?token=t12`,
      }))

    await act(async () => { result.current.ensureView(ENV, VIEW, {}) })
    expect(openIdeViewMock).toHaveBeenCalledTimes(1)
    const original = openIdeViewMock.mock.calls[0]![2]
    expect(original).toMatchObject({
      action: 'resume', eventNodeId: NODE_A, connectionId: CONN_A, expectedBindingEpoch: '5',
    })
    const originalFence = {
      originalClaimId: original.claimId,
      originalEventNodeId: NODE_A,
      originalConnectionId: CONN_A,
      expectedDaemonInstanceId: DAEMON,
    }

    await act(async () => {
      socket.closeWith(1012)
      await vi.advanceTimersByTimeAsync(0)
    })
    const { ideUseFrames } = autoAckSocket(harness, NODE_B, CONN_B)
    await act(async () => { dropReceipt(new ApiError('Request timeout', undefined, 'timeout')) })

    expect(result.current.views[VIEW]).toMatchObject({ status: 'ready', bindingEpoch: '12' })
    expect(Object.keys(result.current.views)).toEqual([VIEW])
    const requests = openIdeViewMock.mock.calls
    expect(requests.map(([envId, viewId, body]) => [envId, viewId, body.action])).toEqual([
      [ENV, VIEW, 'resume'], [ENV, VIEW, 'recover'], [ENV, VIEW, 'resume'],
    ])
    expect(requests[2]![2]).toMatchObject({
      eventNodeId: NODE_B, connectionId: CONN_B, expectedDaemonInstanceId: DAEMON, expectedBindingEpoch: '8',
    })
    expect(requests[2]![2].claimId).not.toBe(original.claimId)
    const recoverIntent = ideUseFrames.flatMap(({ views }) => views as Array<Record<string, unknown>>)
      .find(({ action }) => action === 'recover')
    expect(recoverIntent).toMatchObject({ ...originalFence, claimId: requests[1]![2].claimId, viewId: VIEW })
    expect(recoverIntent).not.toHaveProperty('expectedBindingEpoch')
  })

  it('replays PUT once on lost HTTP receipt on the same WS and preserves recover pending on IDE_OUTCOME_UNKNOWN', async () => {
    const storage = new MemoryStorage()
    const { result, harness } = setupHook(storage)
    autoAckSocket(harness, NODE_A, CONN_A)

    // 1. Timeout on create PUT -> replays exact same PUT once on same WS
    openIdeViewMock
      .mockRejectedValueOnce(new ApiError('Request timeout', undefined, 'timeout'))
      .mockImplementationOnce(async (envId, viewId, body) => ({
        viewId,
        environmentId: envId,
        browserSessionId: body.browserSessionId,
        eventNodeId: body.eventNodeId,
        connectionId: body.connectionId,
        claimId: body.claimId,
        daemonInstanceId: DAEMON,
        bindingEpoch: '1',
        directory: null,
        daemonPublicKey: null,
        p2p: null,
        workspacePath: `/srv/ide/${viewId}.code-workspace`,
        state: 'OPEN',
        requiresResume: false,
        entryUrl: `${IDE_ORIGIN}/ide/${envId}/${viewId}/__ide/bootstrap?token=t1`,
      }))

    act(() => {
      result.current.ensureView(ENV, VIEW, {})
    })
    await waitFor(() => {
      expect(result.current.views[VIEW]?.status).toBe('ready')
    })
    expect(openIdeViewMock).toHaveBeenCalledTimes(2)
    expect(openIdeViewMock.mock.calls[0]?.[2]).toEqual(openIdeViewMock.mock.calls[1]?.[2])
  })

  it('escalates IDE_OUTCOME_UNKNOWN to recover, preserves original identity on double unknown, and never turns into create', async () => {
    const storage = new MemoryStorage()
    const { result, harness } = setupHook(storage)
    autoAckSocket(harness, NODE_A, CONN_A)

    openIdeViewMock
      .mockRejectedValueOnce(new ApiError('unknown', 503, 'unavailable', undefined, 'IDE_OUTCOME_UNKNOWN'))
      .mockRejectedValueOnce(new ApiError('still unknown', 503, 'unavailable', undefined, 'IDE_OUTCOME_UNKNOWN'))

    act(() => {
      result.current.ensureView(ENV, VIEW, {})
    })
    await waitFor(() => {
      expect(result.current.views[VIEW]?.status).toBe('error')
    })

    const firstCreateCall = openIdeViewMock.mock.calls[0]?.[2]
    const recoverCall = openIdeViewMock.mock.calls[1]?.[2]
    expect(firstCreateCall?.action).toBe('create')
    expect(recoverCall).toMatchObject({
      action: 'recover',
      originalClaimId: firstCreateCall?.claimId,
      originalEventNodeId: NODE_A,
      originalConnectionId: CONN_A,
    })
    // Pending recover stays persisted for explicit retry or reload
    expect(result.current.views[VIEW]?.pending).toMatchObject({
      action: 'recover',
      originalClaimId: firstCreateCall?.claimId,
    })

    // Manual retry uses recover with a new claimId, still preserving originalClaimId
    openIdeViewMock.mockImplementationOnce(async (envId, viewId, body) => ({
      viewId,
      environmentId: envId,
      browserSessionId: body.browserSessionId,
      eventNodeId: body.eventNodeId,
      connectionId: body.connectionId,
      claimId: firstCreateCall!.claimId,
      daemonInstanceId: DAEMON,
      bindingEpoch: '2',
      directory: null,
      daemonPublicKey: null,
      p2p: null,
      workspacePath: `/srv/ide/${viewId}.code-workspace`,
      state: 'OPEN',
      requiresResume: false,
      entryUrl: `${IDE_ORIGIN}/ide/${envId}/${viewId}/__ide/bootstrap?token=t2`,
    }))

    act(() => {
      result.current.retryClaim(VIEW)
    })
    await waitFor(() => {
      expect(result.current.views[VIEW]?.status).toBe('ready')
    })
    expect(openIdeViewMock.mock.calls[2]?.[2]).toMatchObject({
      action: 'recover',
      originalClaimId: firstCreateCall?.claimId,
      originalEventNodeId: NODE_A,
      originalConnectionId: CONN_A,
    })
  })

  it('never creates a replacement view on VIEW_GONE after reconnect', async () => {
    const storage = new MemoryStorage()
    saveIdeSession(USER, BROWSER, {
      [VIEW]: {
        environmentId: ENV,
        viewId: VIEW,
        daemonInstanceId: DAEMON,
        bindingEpoch: '5',
      },
    }, storage)

    const { result, harness } = setupHook(storage)
    autoAckSocket(harness, NODE_A, CONN_A)
    openIdeViewMock.mockRejectedValueOnce(new ApiError('gone', 404, 'not_found', undefined, 'VIEW_GONE'))

    act(() => {
      result.current.ensureView(ENV, VIEW, {})
    })
    await waitFor(() => {
      expect(result.current.views[VIEW]?.status).toBe('gone')
    })
    expect(openIdeViewMock).toHaveBeenCalledTimes(1)
    expect(openIdeViewMock.mock.calls[0]?.[2]).toMatchObject({
      action: 'resume',
      expectedDaemonInstanceId: DAEMON,
      expectedBindingEpoch: '5',
    })
    expect(result.current.views[VIEW]?.pending).toBeUndefined()
  })

  it('collects T0-T4 timing metrics, logs only sanitized IDs/durations, and rejects mismatched T4 epoch', async () => {
    const storage = new MemoryStorage()
    const metrics: Array<Record<string, unknown>> = []
    const infoSpy = vi.spyOn(console, 'info').mockImplementation(() => {})
    const { result, harness } = setupHook(storage, {
      onTimingMetric: (metric) => metrics.push(metric as unknown as Record<string, unknown>),
    })
    autoAckSocket(harness, NODE_A, CONN_A)
    probeSessionMock.mockResolvedValue({ serverTime: 1_000_000, expiresAt: 1_000_000 + 3600_000 })

    openIdeViewMock.mockImplementationOnce(async (envId, viewId, body) => ({
      viewId,
      environmentId: envId,
      browserSessionId: body.browserSessionId,
      eventNodeId: body.eventNodeId,
      connectionId: body.connectionId,
      claimId: body.claimId,
      daemonInstanceId: DAEMON,
      bindingEpoch: '7',
      directory: '/srv/secret-host-dir',
      daemonPublicKey: null,
      p2p: null,
      workspacePath: `/srv/ide/${viewId}.code-workspace`,
      state: 'OPEN',
      requiresResume: false,
      entryUrl: `${IDE_ORIGIN}/ide/${envId}/${viewId}/__ide/bootstrap?token=secret-ticket`,
    }))

    act(() => {
      result.current.ensureView(ENV, VIEW, {})
    })
    await waitFor(() => {
      expect(result.current.views[VIEW]?.status).toBe('ready')
    })
    const entryUrl = result.current.views[VIEW]!.entryUrl!

    act(() => {
      result.current.handleIframeLoaded(VIEW, entryUrl)
    })
    expect(result.current.views[VIEW]?.iframeLoaded).toBe(true)
    expect(result.current.views[VIEW]?.workbenchReady).toBe(false)

    // Wrong epoch T4 is ignored
    act(() => {
      result.current.handleWorkbenchReady(VIEW, entryUrl, '6')
    })
    expect(result.current.views[VIEW]?.workbenchReady).toBe(false)

    // Matching T4 completes timing trace
    act(() => {
      result.current.handleWorkbenchReady(VIEW, entryUrl, '7')
    })
    expect(result.current.views[VIEW]?.workbenchReady).toBe(true)
    expect(metrics).toHaveLength(1)
    expect(metrics[0]).toMatchObject({
      environmentId: ENV,
      viewId: VIEW,
      bindingEpoch: '7',
      action: 'create',
      t1MinusT0Ms: expect.any(Number),
      t2MinusT1Ms: expect.any(Number),
      t3MinusT2Ms: expect.any(Number),
      t4MinusT3Ms: expect.any(Number),
      totalMs: expect.any(Number),
    })

    const timingLog = infoSpy.mock.calls.find(([tag]) => tag === '[ide-timing]')
    expect(timingLog).toBeDefined()
    const logSerialized = JSON.stringify(timingLog?.[1])
    expect(logSerialized).not.toContain('secret-ticket')
    expect(logSerialized).not.toContain('secret-host-dir')
    expect(logSerialized).not.toContain('code-workspace')
    infoSpy.mockRestore()
  })

  it('tears down the revoked workbench and resumes the same mounted view only on explicit retry', async () => {
    const { result, harness } = setupHook()
    const { ideUseFrames } = autoAckSocket(harness, NODE_A, CONN_A)
    openIdeViewMock.mockImplementationOnce(async (envId, viewId, body) => ({
      viewId,
      environmentId: envId,
      browserSessionId: body.browserSessionId,
      eventNodeId: body.eventNodeId,
      connectionId: body.connectionId,
      claimId: body.claimId,
      daemonInstanceId: DAEMON,
      bindingEpoch: '7',
      directory: null,
      daemonPublicKey: null,
      p2p: null,
      workspacePath: `/srv/ide/${viewId}.code-workspace`,
      state: 'OPEN',
      requiresResume: false,
      entryUrl: `${IDE_ORIGIN}/ide/${envId}/${viewId}/__ide/bootstrap?token=t7`,
    }))
    probeSessionMock
      .mockRejectedValueOnce(new ApiError('generic forbidden', 403, 'unauthorized'))
      .mockRejectedValueOnce(
        new ApiError(
          'access revoked',
          403,
          'unauthorized',
          undefined,
          'ENVIRONMENT_ACCESS_REVOKED',
        ),
      )

    act(() => result.current.ensureView(ENV, VIEW, {}))
    await waitFor(() => expect(result.current.views[VIEW]?.status).toBe('ready'))
    expect(result.current.views[VIEW]).toMatchObject({ daemonPublicKey: null, p2p: null })
    const entryUrl = result.current.views[VIEW]!.entryUrl!
    act(() => result.current.handleIframeLoaded(VIEW, entryUrl))
    await waitFor(() => expect(result.current.views[VIEW]?.cookieStatus).toBe('probe-error'))
    act(() => result.current.handleWorkbenchReady(VIEW, entryUrl, '7'))
    expect(result.current.views[VIEW]).toMatchObject({
      entryUrl,
      iframeLoaded: true,
      workbenchReady: true,
      cookieStatus: 'probe-error',
    })

    act(() => result.current.reprobeSession(VIEW))
    await waitFor(() => expect(result.current.views[VIEW]?.errorMessage).toBe('ENVIRONMENT_ACCESS_REVOKED'))
    expect(result.current.views[VIEW]).toMatchObject({
      status: 'error',
      iframeLoaded: false,
      workbenchReady: false,
      cookieStatus: 'idle',
    })
    expect(result.current.views[VIEW]?.entryUrl).toBeUndefined()
    expect(ideUseFrames.at(-1)?.views).toEqual([])

    await act(async () => result.current.reconcileAll())
    expect(result.current.views[VIEW]?.errorMessage).toBe('ENVIRONMENT_ACCESS_REVOKED')
    expect(openIdeViewMock).toHaveBeenCalledTimes(1)

    openIdeViewMock.mockRejectedValueOnce(new ApiError('temporarily unavailable', 503, 'unavailable'))
    await act(async () => result.current.retryClaim(VIEW))
    expect(openIdeViewMock).toHaveBeenCalledTimes(2)
    expect(result.current.views[VIEW]?.status).toBe('error')

    openIdeViewMock.mockImplementationOnce(async (envId, viewId, body) => (
      viewDto(envId, viewId, body, { bindingEpoch: '8' })
    ))
    await act(async () => result.current.retryClaim(VIEW))
    expect(openIdeViewMock).toHaveBeenCalledTimes(3)
    expect(openIdeViewMock).toHaveBeenLastCalledWith(ENV, VIEW, expect.objectContaining({
      action: 'resume',
      expectedDaemonInstanceId: DAEMON,
      expectedBindingEpoch: '7',
    }))
    const resumed = result.current.views[VIEW]!
    expect(resumed.status).toBe('ready')
    expect(resumed.entryUrl).not.toBe(entryUrl)
    act(() => result.current.handleWorkbenchReady(VIEW, entryUrl, '7'))
    expect(result.current.views[VIEW]?.workbenchReady).toBe(false)
    act(() => result.current.handleWorkbenchReady(VIEW, resumed.entryUrl!, '8'))
    expect(result.current.views[VIEW]?.workbenchReady).toBe(true)
  })

  it('reveals on late T4 before load, measures both events and recovers a 503 cookie probe', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'performance'] })
    const storage = new MemoryStorage()
    const onTimingMetric = vi.fn()
    const { result, harness } = setupHook(storage, { workbenchReadyTimeoutMs: 5000, onTimingMetric })
    autoAckSocket(harness, NODE_A, CONN_A)

    openIdeViewMock.mockImplementationOnce(async (envId, viewId, body) => ({
      viewId,
      environmentId: envId,
      browserSessionId: body.browserSessionId,
      eventNodeId: body.eventNodeId,
      connectionId: body.connectionId,
      claimId: body.claimId,
      daemonInstanceId: DAEMON,
      bindingEpoch: '3',
      directory: null,
      daemonPublicKey: null,
      p2p: null,
      workspacePath: `/srv/ide/${viewId}.code-workspace`,
      state: 'OPEN',
      requiresResume: false,
      entryUrl: `${IDE_ORIGIN}/ide/${envId}/${viewId}/__ide/bootstrap?token=t3`,
    }))

    act(() => {
      result.current.ensureView(ENV, VIEW, {})
    })
    await act(async () => {
      await Promise.resolve()
      await Promise.resolve()
      await Promise.resolve()
    })
    expect(result.current.views[VIEW]?.status).toBe('ready')
    const entryUrl = result.current.views[VIEW]!.entryUrl!

    // Advance past T4 timeout -> explicit workbench-timeout without infinite spinning
    await act(async () => {
      vi.advanceTimersByTime(5000)
      await Promise.resolve()
    })
    expect(result.current.views[VIEW]?.workbenchError).toBe('workbench-timeout')
    expect(result.current.views[VIEW]?.workbenchReady).toBe(false)

    // T4 arriving later still reveals cleanly; 503 on probe recovers when environments refreshes
    probeSessionMock
      .mockRejectedValueOnce(new ApiError('no ready route', 503, 'unavailable'))
      .mockResolvedValueOnce({ serverTime: 1000, expiresAt: 1000 + 3600_000 })

    act(() => result.current.handleWorkbenchReady(VIEW, entryUrl, '3'))
    expect(result.current.views[VIEW]?.workbenchReady).toBe(true)
    expect(result.current.views[VIEW]?.timing?.t4MinusT3Ms).toBeUndefined()
    expect(onTimingMetric).not.toHaveBeenCalled()

    act(() => {
      vi.advanceTimersByTime(25)
      result.current.handleIframeLoaded(VIEW, entryUrl)
    })
    expect(onTimingMetric).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ t4MinusT3Ms: -25 }))
    await act(async () => {
      await Promise.resolve()
      await Promise.resolve()
    })
    expect(result.current.views[VIEW]?.workbenchReady).toBe(true)
    expect(result.current.views[VIEW]?.cookieStatus).toBe('unavailable')

    act(() => {
      result.current.reconcileEnvironments(new Set([ENV]))
    })
    await act(async () => {
      await Promise.resolve()
      await Promise.resolve()
    })
    expect(result.current.views[VIEW]?.cookieStatus).toBe('active')
    expect(result.current.views[VIEW]?.entryUrl).toBe(entryUrl)
  })

  // 环境从目录移除时，被丢弃视图的工作台超时与会话续期定时器一起清掉。
  it('cancels the timers of a view evicted with its environment', async () => {
    vi.useFakeTimers()
    const { result, harness } = setupHook()
    autoAckSocket(harness)
    openIdeViewMock.mockImplementation(async (envId, viewId, body) => viewDto(envId, viewId, body))
    probeSessionMock.mockResolvedValue({ serverTime: 1000, expiresAt: 1000 + 3600_000 })
    const idle = vi.getTimerCount()
    await act(async () => result.current.ensureView(ENV, VIEW, {}))
    const entryUrl = result.current.views[VIEW]!.entryUrl!
    await act(async () => result.current.handleIframeLoaded(VIEW, entryUrl))
    expect(vi.getTimerCount()).toBeGreaterThan(idle)

    await act(async () => result.current.reconcileEnvironments(new Set()))

    expect(result.current.views[VIEW]).toBeUndefined()
    expect(vi.getTimerCount()).toBe(idle)
  })
})
