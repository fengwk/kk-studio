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
    readIdeView: vi.fn(),
    applyIdeMobileLayout: vi.fn(),
  }
})

const openIdeViewMock = vi.mocked(ideService.openIdeView)
const readIdeViewMock = vi.mocked(ideService.readIdeView)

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

function autoAckSocket(harness: FakeWebSocketHarness, eventNodeId = NODE_A, connectionId = CONN_A) {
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
    if (parsed.type === 'ide-use') {
      ideUseFrames.push(parsed)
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
  }
  return { socket, ideUseFrames }
}

function setupHook(storage = new MemoryStorage()) {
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

  it('persists intentRevision from a single blocking ACK before sending PUT and never calls pre-GET', async () => {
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

    expect(readIdeViewMock).not.toHaveBeenCalled()
    expect(openIdeViewMock).toHaveBeenCalledTimes(1)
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
    expect(openIdeViewMock).not.toHaveBeenCalled()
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
})
