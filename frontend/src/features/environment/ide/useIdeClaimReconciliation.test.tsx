import { act, renderHook, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { PropsWithChildren } from 'react'
import { ApplicationEventProvider } from '@/shared/app-events'
import { ApiError } from '@/shared/api/client'
import type { EnvironmentSummaryDTO } from '@/shared/api/generated/contracts'
import { FakeWebSocketHarness } from '@/test-support/fake-websocket'
import type { TabStorage } from '@/shared/lib/tab-storage'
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

const USER = 'u-test'
const ENV = 'a1000000-0000-4000-8000-000000000001'
const VIEW = 'c1000000-0000-4000-8000-000000000001'
const DAEMON = 'd1000000-0000-4000-8000-000000000001'
const NODE_A = 'e1000000-0000-4000-8000-000000000001'
const NODE_B = 'e1000000-0000-4000-8000-000000000002'
const CONN_A = 'f1000000-0000-4000-8000-000000000001'
const CONN_B = 'f1000000-0000-4000-8000-000000000002'
const BROWSER = 'b1000000-0000-4000-8000-000000000001'

class MemoryStorage implements TabStorage, IdeSessionStorage {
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

function makeEnvMap(): Map<string, EnvironmentSummaryDTO> {
  return new Map([
    [ENV, { id: ENV, name: 'dev', status: 'READY', ready: true, capabilities: [] }],
  ])
}

function connectSocket(
  harness: FakeWebSocketHarness,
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
  const origSend = socket.send.bind(socket)
  socket.send = (raw: string) => {
    origSend(raw)
    const parsed = JSON.parse(raw) as Record<string, unknown>
    if (parsed.type !== 'ide-use') {
      return
    }
    ideUseFrames.push(parsed)
    if (!autoAck) {
      return
    }
    const views = (parsed.views as Array<Record<string, unknown>>) ?? []
    const intents = views
      .filter((item) => typeof item.action === 'string')
      .map((item) => ({
        viewId: String(item.viewId),
        claimId: String(item.claimId),
        intentRevision: String(parsed.revision),
      }))
    socket.emitServer({
      type: 'ide-use-accepted',
      revision: String(parsed.revision),
      intents,
    })
  }
  return { socket, ideUseFrames }
}

function autoAckSocket(harness: FakeWebSocketHarness, eventNodeId = NODE_A, connectionId = CONN_A) {
  return connectSocket(harness, eventNodeId, connectionId, { autoAck: true })
}

function readyViewDto(
  envId: string,
  viewId: string,
  body: Parameters<typeof ideService.openIdeView>[2],
  { bindingEpoch = '1', directory = null as string | null }: { bindingEpoch?: string; directory?: string | null } = {},
) {
  return {
    viewId,
    environmentId: envId,
    browserSessionId: body.browserSessionId,
    eventNodeId: body.eventNodeId,
    connectionId: body.connectionId,
    claimId: body.claimId,
    daemonInstanceId: DAEMON,
    bindingEpoch,
    directory,
    workspacePath: `/srv/ide/${viewId}.code-workspace`,
    state: 'OPEN' as const,
    requiresResume: false,
    entryUrl: `/ide/${envId}/${viewId}/__ide/bootstrap?token=t${bindingEpoch}`,
    entryExpiresAt: 1767225630000,
  }
}

function setupHook(
  storage = new MemoryStorage(),
  extraOptions: Partial<Parameters<typeof useIdeClaimReconciliation>[0]> = {},
) {
  const harness = new FakeWebSocketHarness()
  const initial = initializeIdeSession(USER, storage)
  const session: IdeBrowserSessionState = {
    browserSessionId: initial.browserSessionId,
    status: 'ready',
    sessionSaved: true,
  }
  const envMap = makeEnvMap()
  const wrapper = ({ children }: PropsWithChildren) => (
    <ApplicationEventProvider url="ws://test/ws/events" socketFactory={harness.factory}>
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
        workspacePath: `/srv/ide/${viewId}.code-workspace`,
        state: 'OPEN',
        requiresResume: false,
        entryUrl: `/ide/${envId}/${viewId}/__ide/bootstrap?token=t1`,
        entryExpiresAt: 1767225630000,
      }
    })

    act(() => {
      result.current.ensureView(ENV, VIEW)
    })

    await waitFor(() => {
      expect(result.current.views[VIEW]?.status).toBe('ready')
    })

    act(() => {
      result.current.ensureView(ENV, VIEW)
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
    const origSend = socket.send.bind(socket)
    socket.send = (raw: string) => {
      origSend(raw)
      const parsed = JSON.parse(raw) as Record<string, unknown>
      if (parsed.type === 'ide-use') {
        const view = (parsed.views as Array<Record<string, unknown>>)[0]!
        // Write fails right when persisting intentRevision after ACK.
        storage.failWrites = true
        socket.emitServer({
          type: 'ide-use-accepted',
          revision: String(parsed.revision),
          intents: [{ viewId: String(view.viewId), claimId: String(view.claimId), intentRevision: String(parsed.revision) }],
        })
      }
    }

    act(() => {
      result.current.ensureView(ENV, VIEW)
    })

    await waitFor(() => {
      expect(result.current.views[VIEW]?.status).toBe('error')
    })
    expect(result.current.views[VIEW]?.errorMessage).toBe('storageUnavailable')
    expect(result.current.views[VIEW]?.pending).toMatchObject({
      action: 'create',
      viewId: VIEW,
      intentRevision: '1',
    })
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
        result.current.ensureView(ENV, VIEW)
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
        readyViewDto(envId, viewId, body, { bindingEpoch: expectedEpoch }),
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

  // 意图：跨页面刷新时，无 intentRevision 的 create/resume 保持原操作与 claimId 重新登记；
  //       已处于 recover 的意图即使尚未持久化新连接 ACK 也绝不降级回 create/resume。
  it.each([
    {
      label: 'create without intentRevision keeps create and claimId',
      pending: {
        action: 'create' as const,
        viewId: VIEW,
        claimId: 'e9000000-0000-4000-8000-000000000009',
        eventNodeId: NODE_A,
        connectionId: CONN_A,
        directory: '/srv/work',
      },
      expectedAction: 'create' as const,
      expectedOpenMatch: {
        action: 'create',
        claimId: 'e9000000-0000-4000-8000-000000000009',
        eventNodeId: NODE_B,
        connectionId: CONN_B,
        directory: '/srv/work',
      },
      followUpResume: false,
    },
    {
      label: 'resume without intentRevision keeps resume and claimId',
      pending: {
        action: 'resume' as const,
        viewId: VIEW,
        claimId: 'e9000000-0000-4000-8000-000000000010',
        eventNodeId: NODE_A,
        connectionId: CONN_A,
        expectedDaemonInstanceId: DAEMON,
        expectedBindingEpoch: '3',
      },
      expectedAction: 'resume' as const,
      expectedOpenMatch: {
        action: 'resume',
        claimId: 'e9000000-0000-4000-8000-000000000010',
        eventNodeId: NODE_B,
        connectionId: CONN_B,
        expectedDaemonInstanceId: DAEMON,
        expectedBindingEpoch: '3',
      },
      followUpResume: false,
    },
    {
      label: 'recover without intentRevision stays read-only recover and never downgrades',
      pending: {
        action: 'recover' as const,
        viewId: VIEW,
        claimId: 'e9000000-0000-4000-8000-000000000011',
        eventNodeId: NODE_A,
        connectionId: CONN_A,
        originalClaimId: 'e9000000-0000-4000-8000-000000000012',
        originalEventNodeId: NODE_A,
        originalConnectionId: CONN_A,
        expectedDaemonInstanceId: DAEMON,
      },
      expectedAction: 'recover' as const,
      expectedOpenMatch: {
        action: 'recover',
        eventNodeId: NODE_B,
        connectionId: CONN_B,
        originalClaimId: 'e9000000-0000-4000-8000-000000000012',
        originalEventNodeId: NODE_A,
        originalConnectionId: CONN_A,
        expectedDaemonInstanceId: DAEMON,
      },
      followUpResume: true,
    },
  ])(
    'handles persisted pre-ACK refresh boundary: $label',
    async ({ pending, expectedAction, expectedOpenMatch, followUpResume }) => {
      const storage = new MemoryStorage()
      saveIdeSession(USER, BROWSER, {
        [VIEW]: {
          environmentId: ENV,
          viewId: VIEW,
          ...(pending.action === 'create' && pending.directory != null ? { directory: pending.directory } : {}),
          ...(pending.action !== 'create' ? { daemonInstanceId: DAEMON } : {}),
          ...(pending.action === 'resume' ? { bindingEpoch: pending.expectedBindingEpoch } : {}),
          pending,
        },
      }, storage)

      const { result, harness } = setupHook(storage)
      const { ideUseFrames } = autoAckSocket(harness, NODE_B, CONN_B)

      if (followUpResume) {
        openIdeViewMock
          .mockResolvedValueOnce({
            viewId: VIEW,
            environmentId: ENV,
            browserSessionId: BROWSER,
            eventNodeId: NODE_A,
            connectionId: CONN_A,
            claimId: 'e9000000-0000-4000-8000-000000000012',
            daemonInstanceId: DAEMON,
            bindingEpoch: '3',
            directory: null,
            workspacePath: `/srv/ide/${VIEW}.code-workspace`,
            state: 'OPEN',
            requiresResume: true,
            entryUrl: null,
            entryExpiresAt: null,
          })
          .mockImplementationOnce(async (envId, viewId, body) =>
            readyViewDto(envId, viewId, body, { bindingEpoch: '4' }),
          )
      } else {
        openIdeViewMock.mockImplementationOnce(async (envId, viewId, body) =>
          readyViewDto(envId, viewId, body, {
            bindingEpoch: '4',
            directory: pending.action === 'create' ? (pending.directory ?? null) : null,
          }),
        )
      }

      act(() => {
        result.current.ensureView(ENV, VIEW)
      })

      await waitFor(() => {
        expect(result.current.views[VIEW]?.status).toBe('ready')
      })

      expect(ideUseFrames[0]?.views).toEqual([
        expect.objectContaining({ environmentId: ENV, viewId: VIEW, action: expectedAction }),
      ])
      expect(openIdeViewMock).toHaveBeenCalledTimes(followUpResume ? 2 : 1)
      expect(openIdeViewMock.mock.calls[0]?.[2]).toMatchObject(expectedOpenMatch)
      if (expectedAction === 'recover') {
        expect(openIdeViewMock.mock.calls[0]?.[2]?.claimId).not.toBe(pending.claimId)
        expect(openIdeViewMock.mock.calls[1]?.[2]).toMatchObject({
          action: 'resume',
          expectedDaemonInstanceId: DAEMON,
          expectedBindingEpoch: '3',
        })
      }
    },
  )

  // 意图：送 PUT 前持久化 intentRevision 失败时，内存围栏保守保留已领取的 revision（不得清除），
  //       即使后续存储恢复并换代重连也保守进入只读 recover，绝不重新 create。
  it('keeps conservative in-memory intentRevision fence across reconnect after pre-PUT persistence failure', async () => {
    vi.useFakeTimers()
    const storage = new MemoryStorage()
    const { result, harness } = setupHook(storage)
    const { socket: firstSocket, ideUseFrames: firstFrames } = connectSocket(
      harness,
      NODE_A,
      CONN_A,
      { autoAck: false },
    )
    const origSend = firstSocket.send.bind(firstSocket)
    firstSocket.send = (raw: string) => {
      origSend(raw)
      const parsed = JSON.parse(raw) as Record<string, unknown>
      if (parsed.type === 'ide-use') {
        const view = (parsed.views as Array<Record<string, unknown>>)[0]!
        storage.failWrites = true
        firstSocket.emitServer({
          type: 'ide-use-accepted',
          revision: String(parsed.revision),
          intents: [{ viewId: String(view.viewId), claimId: String(view.claimId), intentRevision: String(parsed.revision) }],
        })
      }
    }

    await act(async () => {
      result.current.ensureView(ENV, VIEW)
    })
    expect(result.current.views[VIEW]?.status).toBe('error')
    expect(result.current.views[VIEW]?.errorMessage).toBe('storageUnavailable')
    expect(result.current.views[VIEW]?.pending?.intentRevision).toBe('1')
    expect(openIdeViewMock).not.toHaveBeenCalled()

    const firstClaimId = String((firstFrames[0]?.views as Array<Record<string, unknown>>)?.[0]?.claimId)
    storage.failWrites = false
    await act(async () => {
      firstSocket.closeWith(1012)
      await vi.advanceTimersByTimeAsync(0)
    })

    openIdeViewMock.mockRejectedValueOnce(new ApiError('gone', 404, 'not_found', undefined, 'VIEW_GONE'))
    await act(async () => {
      autoAckSocket(harness, NODE_B, CONN_B)
    })

    expect(result.current.views[VIEW]?.status).toBe('gone')
    expect(openIdeViewMock).toHaveBeenCalledTimes(1)
    expect(openIdeViewMock.mock.calls[0]?.[2]).toMatchObject({
      action: 'recover',
      originalClaimId: firstClaimId,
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
        workspacePath: `/srv/ide/${VIEW}.code-workspace`,
        state: 'OPEN',
        requiresResume: true,
        entryUrl: null,
        entryExpiresAt: null,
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
        workspacePath: `/srv/ide/${viewId}.code-workspace`,
        state: 'OPEN',
        requiresResume: false,
        entryUrl: `/ide/${envId}/${viewId}/__ide/bootstrap?token=t4`,
        entryExpiresAt: 1767225640000,
      }))

    act(() => {
      result.current.ensureView(ENV, VIEW)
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
      workspacePath: `/srv/ide/${VIEW}.code-workspace`,
      state: 'OPEN' as const,
      entryUrl: null,
      entryExpiresAt: null,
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
        entryUrl: `/ide/${ENV}/${VIEW}/__ide/bootstrap?token=t12`,
        entryExpiresAt: 1767225640000,
      }))

    await act(async () => { result.current.ensureView(ENV, VIEW) })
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
        workspacePath: `/srv/ide/${viewId}.code-workspace`,
        state: 'OPEN',
        requiresResume: false,
        entryUrl: `/ide/${envId}/${viewId}/__ide/bootstrap?token=t1`,
        entryExpiresAt: 1767225630000,
      }))

    act(() => {
      result.current.ensureView(ENV, VIEW)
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
      result.current.ensureView(ENV, VIEW)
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
      workspacePath: `/srv/ide/${viewId}.code-workspace`,
      state: 'OPEN',
      requiresResume: false,
      entryUrl: `/ide/${envId}/${viewId}/__ide/bootstrap?token=t2`,
      entryExpiresAt: 1767225630000,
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
      result.current.ensureView(ENV, VIEW)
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
      workspacePath: `/srv/ide/${viewId}.code-workspace`,
      state: 'OPEN',
      requiresResume: false,
      entryUrl: `/ide/${envId}/${viewId}/__ide/bootstrap?token=secret-ticket`,
      entryExpiresAt: 1767225630000,
    }))

    act(() => {
      result.current.ensureView(ENV, VIEW)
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
      workspacePath: `/srv/ide/${viewId}.code-workspace`,
      state: 'OPEN',
      requiresResume: false,
      entryUrl: `/ide/${envId}/${viewId}/__ide/bootstrap?token=t3`,
      entryExpiresAt: 1767225630000,
    }))

    act(() => {
      result.current.ensureView(ENV, VIEW)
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
})
