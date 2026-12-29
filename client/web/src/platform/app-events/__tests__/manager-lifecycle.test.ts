import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { relayPublicKey } from '@/platform/mux'
import { ApplicationEventManager } from '@/platform/app-events/manager'
import { SubscriptionRegistry } from '@/platform/app-events/subscriptions'
import {
  PendingRequestLifecycle,
} from '@/platform/app-events/request-lifecycle'
import {
  chatSpaceResumeVersion,
  createTreeRecoveryState,
  reduceTreeMessage,
  startTreeRestart,
} from '@/platform/app-events/tree-recovery'
import type { ApplicationEventServerMessage } from '@/platform/app-events/protocol'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'

const URL = 'ws://test/ws/client'
const THREAD_A = { kind: 'thread', id: 'aaaaaaaa-0000-4000-8000-000000000001' } as const
const THREAD_B = { kind: 'thread', id: 'bbbbbbbb-0000-4000-8000-000000000002' } as const
const TREE_A = { kind: 'thread-tree', id: 'aaaaaaaa-0000-4000-8000-000000000001' } as const
const CHAT_SPACE_TREE_A = { kind: 'chat-space-tree', id: 'aaaaaaaa-0000-4000-8000-000000000001' } as const
const EVENT_NODE_A = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
const EVENT_NODE_B = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaab'
const CONNECTION_A = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
const CONNECTION_B = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbc'
const BROWSER_SESSION_A = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd'
const BROWSER_SESSION_B = 'dddddddd-dddd-4ddd-8ddd-ddddddddddde'
const ENVIRONMENT_A = 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee'
const VIEW_A = 'ffffffff-ffff-4fff-8fff-ffffffffffff'
const CLAIM_A = '99999999-9999-4999-8999-999999999999'
const DAEMON_A = 'd1000000-0000-4000-8000-000000000001'
const BASE_CURSOR = 'a'.repeat(64)
const NEXT_CURSOR = 'b'.repeat(64)
const THIRD_CURSOR = 'c'.repeat(64)

const NODE = {
  threadId: TREE_A.id, kind: 'USER', parentThreadId: null, name: 'Main',
  agentId: '11111111-0000-4000-8000-000000000001', agentName: 'Agent', driver: 'builtin',
  execution: null, modelName: 'model', variant: null,
  status: 'IDLE', executionControl: 'RUNNABLE',
  turnCount: 1, toolCallCount: 0, outcome: null, updatedAt: 1,
} as const

const intent = {
  mode: 'upload', environmentId: ENVIRONMENT_A, chatSpaceId: VIEW_A,
  cwd: '/repo', operationId: CLAIM_A, sessionId: DAEMON_A, threadId: TREE_A.id,
} as const
const daemonTarget = {
  environmentId: ENVIRONMENT_A, daemonInstanceId: DAEMON_A,
  daemonPublicKey: relayPublicKey, p2p: null,
} as const

function usage(browserSessionId = BROWSER_SESSION_A) {
  return {
    browserSessionId,
    views: [{ environmentId: ENVIRONMENT_A, viewId: VIEW_A, claimId: CLAIM_A, action: 'create' as const }],
  }
}

function connectLatest(
  socket: ReturnType<FakeApplicationEventChannelHarness['openLatest']>,
  node = EVENT_NODE_A,
  connection = CONNECTION_A,
): void {
  socket.emitServer({
    type: 'connected',
    eventNodeId: node,
    connectionId: connection,
    heartbeatIntervalMillis: '20000',
  })
}

function treeDelta(cursor: string, fromCursor: string, status: 'IDLE' | 'RUNNING' = 'RUNNING') {
  return {
    type: 'event' as const,
    resource: TREE_A,
    name: 'delta' as const,
    cursor,
    data: { fromCursor, nodes: [{ ...NODE, status }], removedThreadIds: [] },
  }
}

function setup() {
  const harness = new FakeApplicationEventChannelHarness()
  const manager = new ApplicationEventManager({ url: URL, channelFactory: harness.factory })
  manager.connect()
  return { manager, harness }
}

describe('tree-recovery state transitions', () => {
  it('requests one baseline per gap, resets recovering on refresh error, and resumes after snapshot', () => {
    const state = createTreeRecoveryState()
    const refresh = vi.fn(() => true)
    const base: ApplicationEventServerMessage = {
      type: 'event', resource: TREE_A, name: 'snapshot', cursor: BASE_CURSOR, data: { nodes: [NODE] },
    }
    expect(reduceTreeMessage(state, base, refresh)).toEqual({
      type: 'project', projection: { cursor: BASE_CURSOR, nodes: [NODE] },
    })

    const gap = treeDelta(NEXT_CURSOR, '0'.repeat(64))
    expect(reduceTreeMessage(state, gap, refresh)).toEqual({ type: 'suppress' })
    expect(reduceTreeMessage(state, gap, refresh)).toEqual({ type: 'suppress' })
    expect(reduceTreeMessage(state, { type: 'resync', resource: TREE_A }, refresh)).toEqual({ type: 'suppress' })
    expect(refresh).toHaveBeenCalledTimes(1)

    // 服务端拒绝显式刷新回 TREE_SNAPSHOT_FAILED，必须释放恢复中标记以便后续重试。
    const refusal = { type: 'error' as const, resource: TREE_A, code: 'TREE_SNAPSHOT_FAILED', message: 'busy' }
    expect(reduceTreeMessage(state, refusal, refresh)).toEqual({ type: 'forward' })
    expect(state.recovering).toBe(false)

    expect(reduceTreeMessage(state, { type: 'resync', resource: TREE_A }, refresh)).toEqual({ type: 'suppress' })
    expect(refresh).toHaveBeenCalledTimes(2)

    const recovered = { ...NODE, status: 'RUNNING' as const }
    const snapshotEffect = reduceTreeMessage(state, {
      type: 'event', resource: TREE_A, name: 'snapshot', cursor: NEXT_CURSOR, data: { nodes: [recovered] },
    }, refresh)
    expect(snapshotEffect).toEqual({ type: 'project', projection: { cursor: NEXT_CURSOR, nodes: [recovered] } })
    expect(state.recovering).toBe(false)

    // 游标衔接的后续增量重新走增量合并，不再触发 refresh。
    expect(reduceTreeMessage(state, treeDelta(THIRD_CURSOR, NEXT_CURSOR), refresh).type).toBe('project')
    expect(refresh).toHaveBeenCalledTimes(2)
  })

  it('does not latch recovering when refresh send fails and clears projection on snapshot-ref', () => {
    const state = createTreeRecoveryState()
    reduceTreeMessage(state, {
      type: 'event', resource: TREE_A, name: 'snapshot', cursor: BASE_CURSOR, data: { nodes: [NODE] },
    }, () => true)

    expect(reduceTreeMessage(state, treeDelta(NEXT_CURSOR, THIRD_CURSOR), () => false)).toEqual({ type: 'suppress' })
    expect(state.recovering).toBe(false)

    const ref = { type: 'snapshot-ref' as const, resource: TREE_A }
    expect(reduceTreeMessage(state, ref, () => true)).toEqual({ type: 'forward' })
    expect(state.projection).toBeNull()
    expect(state.recovering).toBe(false)
  })

  it('can restart the same tree after a failed subscribe or server resync', () => {
    const send = vi.fn().mockReturnValue(true)
    const registry = new SubscriptionRegistry(send, () => true)
    registry.subscribe(CHAT_SPACE_TREE_A, { getAfterTreeVersion: () => '12' })
    send.mockClear().mockReturnValueOnce(true).mockReturnValueOnce(false)
    registry.restartResource(CHAT_SPACE_TREE_A)
    registry.restartResource(CHAT_SPACE_TREE_A)
    expect(send.mock.calls.map(([message]) => message.type)).toEqual(['unsubscribe', 'subscribe', 'unsubscribe', 'subscribe'])
    registry.handleMessage({ type: 'resync', resource: CHAT_SPACE_TREE_A })
    registry.restartResource(CHAT_SPACE_TREE_A)
    expect(send).toHaveBeenCalledTimes(6)
    expect(send.mock.calls[5]?.[0]).toMatchObject({ type: 'subscribe', resource: CHAT_SPACE_TREE_A })
    expect(send.mock.calls[5]?.[0].afterTreeVersion).toBeUndefined()
  })

  it('deduplicates chat-space restarts and drops stale or non-canonical resume versions while recovering', () => {
    const state = createTreeRecoveryState()
    expect(startTreeRestart(state)).toBe(true)
    expect(startTreeRestart(state)).toBe(false)
    expect(chatSpaceResumeVersion(state, '12')).toBeUndefined()
    expect(chatSpaceResumeVersion(state, '01')).toBeUndefined()
    reduceTreeMessage(state, {
      type: 'event', resource: CHAT_SPACE_TREE_A, name: 'snapshot',
      cursor: '13', data: { groups: [], sessions: [], treeVersion: '13' },
    }, () => true)
    expect(state.recovering).toBe(false)
    expect(chatSpaceResumeVersion(state, '13')).toBe('13')
    expect(chatSpaceResumeVersion(state, '13.0')).toBeUndefined()
  })
})

describe('PendingRequestLifecycle', () => {
  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  it('binds settlement to the owning generation and releases timers and abort listeners on settle', async () => {
    vi.useFakeTimers()
    const lifecycle = new PendingRequestLifecycle<string, string>()
    const controller = new AbortController()
    const removeSpy = vi.spyOn(controller.signal, 'removeEventListener')
    const settled = vi.fn()

    const promise = lifecycle.start('req-1', {
      generation: 1,
      context: 'ctx',
      signal: controller.signal,
      timeoutMs: 15_000,
      timeoutMessage: 'timed out',
      sendFailureMessage: 'not open',
      send: () => true,
    })
    void promise.then(settled)

    expect(lifecycle.complete('req-1', 2, (ctx) => `wrong:${ctx}`)).toBe(false)
    expect(lifecycle.reject('req-1', 2, new Error('stale'))).toBe(false)
    expect(lifecycle.complete('req-1', 1, (ctx) => `ok:${ctx}`)).toBe(true)
    await expect(promise).resolves.toBe('ok:ctx')
    expect(removeSpy).toHaveBeenCalledWith('abort', expect.any(Function))
    expect(vi.getTimerCount()).toBe(0)

    // 已结算条目不可重复结算；旧代次迟到结算不会命中新请求。
    expect(lifecycle.complete('req-1', 1, () => 'again')).toBe(false)
    const next = lifecycle.start('req-1', {
      generation: 2,
      context: 'gen2',
      timeoutMs: 15_000,
      timeoutMessage: 'timed out',
      sendFailureMessage: 'not open',
      send: () => true,
    })
    expect(lifecycle.complete('req-1', 1, () => 'stale')).toBe(false)
    expect(lifecycle.complete('req-1', 2, (ctx) => ctx)).toBe(true)
    await expect(next).resolves.toBe('gen2')
    expect(settled).toHaveBeenCalledTimes(1)
  })

  it('rejects on timeout or rejectAll without leaking timers or abort listeners', async () => {
    vi.useFakeTimers()
    const lifecycle = new PendingRequestLifecycle<string, string>()
    const controller = new AbortController()
    const removeSpy = vi.spyOn(controller.signal, 'removeEventListener')
    const make = (id: string, signal?: AbortSignal) => lifecycle.start(id, {
      generation: 5,
      context: 'ctx',
      signal,
      timeoutMs: 15_000,
      timeoutMessage: 'request timed out',
      sendFailureMessage: 'not open',
      send: () => true,
    })

    const timedOut = make('t1')
    const timeoutAssertion = expect(timedOut).rejects.toThrow('request timed out')
    await vi.advanceTimersByTimeAsync(15_000)
    await timeoutAssertion
    expect(vi.getTimerCount()).toBe(0)

    const abortedAll = make('a1', controller.signal)
    const abortAllAssertion = expect(abortedAll).rejects.toThrow('closed')
    lifecycle.rejectAll(new Error('closed'))
    await abortAllAssertion
    expect(removeSpy).toHaveBeenCalledWith('abort', expect.any(Function))
    expect(vi.getTimerCount()).toBe(0)
  })
})

describe('ApplicationEventManager lifecycle split verification', () => {
  beforeEach(() => {
    vi.spyOn(Math, 'random').mockReturnValue(0)
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  it('clears recovering state after TREE_SNAPSHOT_FAILED refresh rejection and recovers on the next snapshot', () => {
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    connectLatest(socket)
    const onEvent = vi.fn()
    const onError = vi.fn()
    manager.subscribe(TREE_A, { onEvent, onError })

    socket.emitServer({ type: 'subscribed', resource: TREE_A, cursor: BASE_CURSOR })
    socket.emitServer({ type: 'event', resource: TREE_A, name: 'snapshot', cursor: BASE_CURSOR, data: { nodes: [NODE] } })
    expect(onEvent).toHaveBeenCalledTimes(1)

    // 缺口 -> 仅一次 refresh；随后 resync 与重复增量在恢复中被合并。
    socket.emitServer(treeDelta(NEXT_CURSOR, THIRD_CURSOR))
    socket.emitServer(treeDelta(NEXT_CURSOR, THIRD_CURSOR))
    socket.emitServer({ type: 'resync', resource: TREE_A })
    expect(socket.sentMessages().filter((m) => m.type === 'refresh')).toHaveLength(1)
    expect(onEvent).toHaveBeenCalledTimes(1)
    expect(onError).not.toHaveBeenCalled()

    // 刷新被服务端拒绝：onError 收到原始错误，恢复标记释放。
    socket.emitServer({ type: 'error', resource: TREE_A, code: 'TREE_SNAPSHOT_FAILED', message: 'executor saturated' })
    expect(onError).toHaveBeenCalledTimes(1)
    expect(onError).toHaveBeenCalledWith('TREE_SNAPSHOT_FAILED', 'executor saturated')

    // 后续 resync 不再被吞在旧恢复标记里，可重新触发 refresh 并由全量快照恢复。
    socket.emitServer({ type: 'resync', resource: TREE_A })
    expect(socket.sentMessages().filter((m) => m.type === 'refresh')).toHaveLength(2)

    socket.emitServer({ type: 'event', resource: TREE_A, name: 'snapshot', cursor: NEXT_CURSOR, data: { nodes: [NODE] } })
    expect(onEvent).toHaveBeenCalledTimes(2)
    expect(onEvent).toHaveBeenLastCalledWith('snapshot', { nodes: [NODE] }, NEXT_CURSOR)

    socket.emitServer(treeDelta(THIRD_CURSOR, NEXT_CURSOR))
    expect(socket.sentMessages().filter((m) => m.type === 'refresh')).toHaveLength(2)
    expect(onEvent).toHaveBeenCalledTimes(3)
  })

  it('isolates listener exceptions across tree recovery, error reset, identity, and whole snapshot-ref forwarding', () => {
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {})

    const failing = {
      onEvent: vi.fn(() => { throw new Error('event boom') }),
      onError: vi.fn(() => { throw new Error('error boom') }),
      onSnapshotRef: vi.fn(() => { throw new Error('ref boom') }),
    }
    const healthy = { onEvent: vi.fn(), onError: vi.fn(), onSnapshotRef: vi.fn() }
    const healthyIdentity = vi.fn()
    manager.subscribe(TREE_A, failing)
    manager.subscribe(TREE_A, healthy)
    manager.subscribeIdentity((identity) => { if (identity != null) throw new Error('identity boom') })
    manager.subscribeIdentity(healthyIdentity)
    connectLatest(socket)

    socket.emitServer({ type: 'subscribed', resource: TREE_A, cursor: BASE_CURSOR })
    socket.emitServer({ type: 'event', resource: TREE_A, name: 'snapshot', cursor: BASE_CURSOR, data: { nodes: [NODE] } })
    socket.emitServer({ type: 'error', resource: TREE_A, code: 'TREE_SNAPSHOT_FAILED', message: 'refused' })
    expect(healthy.onError).toHaveBeenCalledWith('TREE_SNAPSHOT_FAILED', 'refused')

    // error 复位不受异常 listener 干扰：下一个缺口可立即触发 refresh。
    socket.emitServer(treeDelta(NEXT_CURSOR, THIRD_CURSOR))
    expect(socket.sentMessages().filter((m) => m.type === 'refresh')).toHaveLength(1)

    const ref = { type: 'snapshot-ref' as const, resource: TREE_A }
    socket.emitServer(ref)
    expect(healthy.onSnapshotRef).toHaveBeenLastCalledWith(ref)
    expect(healthyIdentity).toHaveBeenLastCalledWith(expect.objectContaining({ connectionId: CONNECTION_A }))
    expect(consoleError).toHaveBeenCalled()
  })

  it('rejects pending file-grant, P2P and ide-use on disconnect and never replays or settles them after reconnect', async () => {
    vi.useFakeTimers()
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    connectLatest(socket)

    const baselineTimers = vi.getTimerCount()
    const grant = manager.requestFileGrant(intent)
    const p2p = manager.exchangeP2pOffer(daemonTarget, 'v=0\\r\\n')
    const usageCall = manager.registerUsage(usage())
    expect(vi.getTimerCount()).toBe(baselineTimers + 3)
    const assertions = Promise.all([
      expect(grant).rejects.toThrow('application event connection closed'),
      expect(p2p).rejects.toThrow('application event connection closed'),
      expect(usageCall).rejects.toThrow('application event connection closed'),
    ])
    await Promise.resolve()
    const sent = socket.sentMessages()
    const grantMsg = sent.find((m) => m.type === 'file-grant')
    const p2pMsg = sent.find((m) => m.type === 'p2p-offer')
    if (grantMsg?.type !== 'file-grant' || p2pMsg?.type !== 'p2p-offer') throw new Error('expected pending wire requests')

    socket.fail()
    await assertions
    // 请求超时定时器均已回收（仅剩连接层自身的重连定时器）。
    expect(vi.getTimerCount()).toBe(baselineTimers)

    vi.advanceTimersByTime(250)
    const reconnected = harness.openLatest()
    connectLatest(reconnected, EVENT_NODE_B, CONNECTION_B)
    expect(reconnected.sentMessages()).toEqual([])

    // 旧代次应答与旧定时器都不会影响新连接；新代次 revision 从 1 重算且可换 browserSessionId。
    reconnected.emitServer({ type: 'file-grant-result', requestId: grantMsg.requestId, grant: daemonTarget })
    reconnected.emitServer({ type: 'p2p-answer', signalId: p2pMsg.signalId, answer: 'v=0\\r\\n' })
    reconnected.emitServer({ type: 'ide-use-accepted', revision: '1', intents: [{ viewId: VIEW_A, claimId: CLAIM_A, intentRevision: '1' }] })

    const nextGrant = manager.requestFileGrant(intent)
    const nextUsage = manager.registerUsage(usage(BROWSER_SESSION_B))
    await Promise.resolve()
    const nextGrantMsg = reconnected.sentMessages().find((m) => m.type === 'file-grant')
    if (nextGrantMsg?.type !== 'file-grant') throw new Error('expected new file grant')
    reconnected.emitServer({ type: 'file-grant-result', requestId: nextGrantMsg.requestId, grant: daemonTarget })
    reconnected.emitServer({ type: 'ide-use-accepted', revision: '1', intents: [{ viewId: VIEW_A, claimId: CLAIM_A, intentRevision: '1' }] })
    await expect(nextGrant).resolves.toEqual(daemonTarget)
    await expect(nextUsage).resolves.toMatchObject({ revision: '1' })
    expect(reconnected.sentMessages().find((m) => m.type === 'ide-use')).toMatchObject({
      revision: '1', browserSessionId: BROWSER_SESSION_B,
    })
    manager.disconnect()
  })

  it('times out unacknowledged ide-use without resetting monotonic revision on the same connection', async () => {
    vi.useFakeTimers()
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    connectLatest(socket)

    const baselineTimers = vi.getTimerCount()
    const first = manager.registerUsage(usage())
    expect(vi.getTimerCount()).toBe(baselineTimers + 1)
    const timedOut = expect(first).rejects.toThrow('ide-use request timed out')
    await vi.advanceTimersByTimeAsync(15_000)
    await timedOut
    expect(vi.getTimerCount()).toBe(baselineTimers)

    socket.emitServer({ type: 'ide-use-accepted', revision: '1', intents: [{ viewId: VIEW_A, claimId: CLAIM_A, intentRevision: '1' }] })
    const second = manager.registerUsage(usage())
    await Promise.resolve()
    expect(socket.sentMessages().filter((m) => m.type === 'ide-use').map((m) => m.type === 'ide-use' && m.revision)).toEqual(['1', '2'])
    socket.emitServer({ type: 'ide-use-accepted', revision: '2', intents: [{ viewId: VIEW_A, claimId: CLAIM_A, intentRevision: '2' }] })
    await expect(second).resolves.toMatchObject({ revision: '2' })
    manager.disconnect()
  })

  it('releases abort listeners after both cancellation and successful settlement', async () => {
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    connectLatest(socket)

    const controller = new AbortController()
    const removeSpy = vi.spyOn(controller.signal, 'removeEventListener')
    const aborted = manager.requestFileGrant(intent, controller.signal)
    await Promise.resolve()
    controller.abort(new Error('user cancelled'))
    await expect(aborted).rejects.toThrow('user cancelled')
    expect(removeSpy).toHaveBeenCalledWith('abort', expect.any(Function))

    const p2pController = new AbortController()
    const p2pRemoveSpy = vi.spyOn(p2pController.signal, 'removeEventListener')
    const p2p = manager.exchangeP2pOffer(daemonTarget, 'v=0\\r\\n', p2pController.signal)
    await Promise.resolve()
    const offer = socket.sentMessages().find((m) => m.type === 'p2p-offer')
    if (offer?.type !== 'p2p-offer') throw new Error('expected p2p offer')
    socket.emitServer({ type: 'p2p-answer', signalId: offer.signalId, answer: 'v=0\\r\\n' })
    await expect(p2p).resolves.toBe('v=0\\r\\n')
    expect(p2pRemoveSpy).toHaveBeenCalledWith('abort', expect.any(Function))
    manager.disconnect()
  })

  it('keeps per-handle release idempotent for duplicate listener refs and skips suspended threads on reconnect', () => {
    vi.useFakeTimers()
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    connectLatest(socket)

    const onEvent = vi.fn()
    const listener = { onEvent }
    const releaseFirst = manager.subscribe(THREAD_A, listener)
    const releaseSecond = manager.subscribe(THREAD_A, listener)
    expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource: THREAD_A }])

    releaseFirst()
    releaseFirst()
    socket.emitServer({ type: 'event', resource: THREAD_A, name: 'realtime', data: {} })
    // THREAD_A 上仍有一个有效引用；末次释放才发 unsubscribe。
    expect(onEvent).toHaveBeenCalledTimes(1)
    expect(socket.sentMessages()).toHaveLength(1)

    const releaseThreadB = manager.subscribe(THREAD_B, {})
    expect(manager.suspendThread(THREAD_B)).toBe(true)
    socket.fail()
    vi.advanceTimersByTime(250)
    const reconnected = harness.openLatest()
    connectLatest(reconnected, EVENT_NODE_B, CONNECTION_B)
    expect(reconnected.sentMessages()).toEqual([{ type: 'subscribe', resource: THREAD_A }])

    releaseSecond()
    expect(reconnected.sentMessages()).toContainEqual({ type: 'unsubscribe', resource: THREAD_A })
    releaseThreadB()
    manager.disconnect()
  })
})
