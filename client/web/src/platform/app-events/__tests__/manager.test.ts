import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { relayPublicKey } from '@/platform/mux'
import type { MuxStream } from '@/platform/mux'
import { ApplicationEventManager } from '@/platform/app-events/manager'
import { INVALID_EVENT_PAYLOAD } from '@/platform/app-events/protocol'
import { FakeApplicationEventChannelHarness } from '@/test-support/fake-event-channel'
import type { HarnessThreadSnapshotDTO } from '@/shared/api/generated/contracts'

const URL = 'ws://test/ws/client'
const THREAD_A = { kind: 'thread', id: '9007199254740992' } as const
const THREAD_B = { kind: 'thread', id: '9007199254740993' } as const
const TREE_A = { kind: 'thread-tree', id: '9007199254740992' } as const
const CHAT_SPACE_TREE_A = { kind: 'chat-space-tree', id: '9007199254740992' } as const
const EVENT_NODE_A = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
const EVENT_NODE_B = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaab'
const CONNECTION_A = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
const CONNECTION_B = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbc'
const BROWSER_SESSION_A = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd'
const BROWSER_SESSION_B = 'dddddddd-dddd-4ddd-8ddd-ddddddddddde'
const ENVIRONMENT_A = '4008898851978263278'
const VIEW_A = 'ffffffff-ffff-4fff-8fff-ffffffffffff'
const CLAIM_A = '99999999-9999-4999-8999-999999999999'
const CLAIM_B = '99999999-9999-4999-8999-999999999998'
const DAEMON_A = 'd1000000-0000-4000-8000-000000000001'
const SNAPSHOT_HEAD = '4008636142000000001'
const SNAPSHOT_SESSION = '4008636142000000002'
const SNAPSHOT_NEXT_HEAD = '4008636142000000003'

function threadSnapshot(threadId: string, version = '1'): HarnessThreadSnapshotDTO {
  return {
    jobs: [],
    thread: {
      threadId, name: 'Thread', sessionId: SNAPSHOT_SESSION, rootThreadId: threadId,
      parentThreadId: null, headEntryId: SNAPSHOT_HEAD, version, yoloEnabled: false,
      status: 'IDLE', executionControl: 'RUNNABLE',
      branchSettings: {
        agentId: '286331153000000001',
        agentName: 'agent',
        driver: 'builtin',
        execution: null,
        modelName: null,
        variant: null,
      },
      contextWindow: null,
      createdAt: 0, updatedAt: 0,
    },
    baseEntryId: null,
    entries: [], queuedCommands: [], activeAssistantOutput: null,
    generationFailures: [], toolInvocations: [], stopReceipts: [], unconfirmedExecutions: [],
  }
}

function connectLatest(socket: ReturnType<FakeApplicationEventChannelHarness['openLatest']>, node = EVENT_NODE_A, connection = CONNECTION_A) {
  socket.emitServer({
    type: 'connected',
    eventNodeId: node,
    connectionId: connection,
    heartbeatIntervalMillis: '20000',
  })
}

function usage(browserSessionId = BROWSER_SESSION_A, claimId = CLAIM_ID_DEFAULT) {
  return {
    browserSessionId,
    views: [{ environmentId: ENVIRONMENT_A, viewId: VIEW_A, claimId, action: 'create' as const }],
  }
}

const CLAIM_ID_DEFAULT = CLAIM_A

function directoryId(socket: ReturnType<FakeApplicationEventChannelHarness['openLatest']>) {
  const frame = socket.sentMessages().filter(message => message.type === 'subscribe' && message.resource.kind === 'chat-space-tree').at(-1)
  if (frame?.type !== 'subscribe' || !frame.subscriptionId) throw new Error('missing subscription')
  return frame.subscriptionId
}

function setup() {
  const harness = new FakeApplicationEventChannelHarness()
  const manager = new ApplicationEventManager({ url: URL, channelFactory: harness.factory })
  manager.connect()
  return { manager, harness }
}

describe('ApplicationEventManager', () => {
  beforeEach(() => {
    vi.spyOn(Math, 'random').mockReturnValue(0)
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  const intent = { mode: 'upload', environmentId: ENVIRONMENT_A, chatSpaceId: '53', cwd: '/repo', operationId: CLAIM_A, sessionId: '54', threadId: THREAD_B.id } as const

  const daemonTarget = { environmentId: ENVIRONMENT_A, daemonInstanceId: DAEMON_A, daemonPublicKey: relayPublicKey, p2p: null } as const

  it('requests a validated file grant from the active event connection', async () => {
    const { manager, harness } = setup()
    const channel = harness.openLatest()
    connectLatest(channel)
    const pending = manager.requestFileGrant(intent)
    await Promise.resolve()
    await Promise.resolve()
    const request = channel.sentMessages()[0]
    expect(request).toMatchObject({ type: 'file-grant', ...intent, publicKey: relayPublicKey })
    if (request?.type !== 'file-grant') throw new Error('expected file-grant request')
    channel.emitServer({ type: 'file-grant-result', requestId: request.requestId, grant: daemonTarget })
    await expect(pending).resolves.toEqual(daemonTarget)
    manager.disconnect()
  })

  it('preserves file grant failure statuses and rejects invalid intent metadata', async () => {
    const { manager, harness } = setup()
    const channel = harness.openLatest()
    connectLatest(channel)
    await expect(manager.requestFileGrant({ ...intent, createKey: '2a'.repeat(32), sessionId: undefined, threadId: undefined } as never))
      .rejects.toMatchObject({ name: 'FileGrantError', status: 'INVALID_METADATA' })
    await expect(manager.requestFileGrant({ ...intent, threadId: undefined } as never))
      .rejects.toMatchObject({ name: 'FileGrantError', status: 'INVALID_METADATA' })
    await expect(manager.requestFileGrant({ mode: 'read', chatSpaceId: '53', receiptId: '55' } as never))
      .rejects.toMatchObject({ name: 'FileGrantError', status: 'INVALID_METADATA' })
    const read = manager.requestFileGrant({ mode: 'read', chatSpaceId: '53', operationId: CLAIM_B, receiptId: '55' })
    const readRequest = channel.sentMessages().at(-1)
    expect(readRequest).toMatchObject({ type: 'file-grant', mode: 'read', operationId: CLAIM_B })
    if (readRequest?.type !== 'file-grant') throw new Error('expected read file-grant request')
    channel.emitServer({ type: 'file-grant-result', requestId: readRequest.requestId, grant: daemonTarget })
    await expect(read).resolves.toEqual(daemonTarget)
    const pending = manager.requestFileGrant(intent)
    await Promise.resolve()
    await Promise.resolve()
    const request = channel.sentMessages().at(-1)
    if (request?.type !== 'file-grant') throw new Error('expected file-grant request')
    channel.emitServer({ type: 'file-grant-result', requestId: request.requestId, status: 'OFFLINE' })
    await expect(pending).rejects.toMatchObject({ name: 'FileGrantError', status: 'OFFLINE' })

    const mismatched = manager.requestFileGrant(intent)
    await Promise.resolve()
    await Promise.resolve()
    const mismatchRequest = channel.sentMessages().at(-1)
    if (mismatchRequest?.type !== 'file-grant') throw new Error('expected file-grant request')
    channel.emitServer({ type: 'file-grant-result', requestId: mismatchRequest.requestId, grant: { ...daemonTarget, environmentId: '56' } })
    await expect(mismatched).rejects.toThrow('file grant target did not match the request')
    manager.disconnect()
  })

  it('aborts pending file grants and bounds grant waits', async () => {
    vi.useFakeTimers()
    const { manager, harness } = setup()
    const channel = harness.openLatest()
    connectLatest(channel)
    const controller = new AbortController()
    const aborted = manager.requestFileGrant(intent, controller.signal)
    await Promise.resolve()
    await Promise.resolve()
    controller.abort(new Error('cancelled'))
    await expect(aborted).rejects.toThrow('cancelled')
    const pending = manager.requestFileGrant(intent)
    await Promise.resolve()
    await Promise.resolve()
    const rejected = expect(pending).rejects.toThrow('file grant request timed out')
    await vi.advanceTimersByTimeAsync(15_000)
    await rejected
    manager.disconnect()
  })

  it('renews file grants every 60 seconds while maintained', async () => {
    vi.useFakeTimers()
    const { manager, harness } = setup()
    const channel = harness.openLatest()
    connectLatest(channel)
    const cleanup = manager.maintainFileGrant(intent)
    await vi.advanceTimersByTimeAsync(20_000)
    channel.emitServer({ type: 'heartbeat' })
    await vi.advanceTimersByTimeAsync(20_000)
    channel.emitServer({ type: 'heartbeat' })
    await vi.advanceTimersByTimeAsync(20_000)
    await Promise.resolve()
    await Promise.resolve()
    const renewal = channel.sentMessages().at(-1)
    expect(renewal).toMatchObject({ type: 'file-grant', ...intent, publicKey: relayPublicKey })
    if (renewal?.type !== 'file-grant') throw new Error('expected renewed file-grant')
    channel.emitServer({ type: 'file-grant-result', requestId: renewal.requestId, grant: daemonTarget })
    channel.fail()
    await vi.advanceTimersByTimeAsync(1_000)
    const reconnected = harness.latest
    if (reconnected == null) throw new Error('expected a reconnected event channel')
    reconnected.open()
    connectLatest(reconnected, EVENT_NODE_B, CONNECTION_B)
    await Promise.resolve()
    await Promise.resolve()
    const immediate = reconnected.sentMessages()[0]
    expect(immediate).toMatchObject({ type: 'file-grant', ...intent, publicKey: relayPublicKey })
    if (immediate?.type !== 'file-grant') throw new Error('expected reconnect file-grant renewal')
    reconnected.emitServer({ type: 'file-grant-result', requestId: immediate.requestId, grant: daemonTarget })
    cleanup()
    manager.disconnect()
  })

  it('opens relay streams through the current event channel', async () => {
    const harness = new FakeApplicationEventChannelHarness()
    const stream = { type: 'relay' } as MuxStream
    const openRelayStream = vi.fn().mockResolvedValue(stream)
    const manager = new ApplicationEventManager({
      url: URL,
      channelFactory: (url, handlers) => {
        const channel = harness.factory(url, handlers)
        Object.assign(channel, { openRelayStream })
        return channel
      },
    })
    manager.connect()
    const channel = harness.openLatest()
    connectLatest(channel)
    const params = new TextEncoder().encode('{"environmentId":"env","daemonInstanceId":"daemon"}')
    await expect(manager.openRelayStream(params)).resolves.toBe(stream)
    expect(openRelayStream).toHaveBeenCalledWith(params, undefined)
    manager.disconnect()
  })

  it('exchanges P2P offers and propagates remote refusal', async () => {
    const { manager, harness } = setup()
    const channel = harness.openLatest()
    connectLatest(channel)
    const answerPromise = manager.exchangeP2pOffer(daemonTarget, 'v=0\\r\\n')
    await Promise.resolve()
    await Promise.resolve()
    const request = channel.sentMessages()[0]
    expect(request).toMatchObject({ type: 'p2p-offer', environmentId: ENVIRONMENT_A, daemonInstanceId: DAEMON_A, publicKey: relayPublicKey })
    if (request?.type !== 'p2p-offer') throw new Error('expected P2P offer')
    channel.emitServer({ type: 'p2p-answer', signalId: request.signalId, answer: 'v=0\\r\\n' })
    await expect(answerPromise).resolves.toBe('v=0\\r\\n')
    const refused = manager.exchangeP2pOffer(daemonTarget, 'v=0\\r\\n')
    await Promise.resolve()
    await Promise.resolve()
    const refusalRequest = channel.sentMessages().at(-1)
    if (refusalRequest?.type !== 'p2p-offer') throw new Error('expected second P2P offer')
    channel.emitServer({ type: 'p2p-answer', signalId: refusalRequest.signalId, failure: 'OFFLINE' })
    await expect(refused).rejects.toThrow('P2P negotiation failed: OFFLINE')
    manager.disconnect()
  })

  it('refcounts listeners: one wire subscription per resource, unsubscribed on last release', () => {
    const { manager, harness } = setup()
    harness.openLatest()
    const socket = harness.latest as NonNullable<typeof harness.latest>

    const releaseA1 = manager.subscribe(THREAD_A, {})
    const releaseA2 = manager.subscribe(THREAD_A, {})
    const releaseB = manager.subscribe(THREAD_B, {})

    expect(socket.sentMessages()).toEqual([
      {  type: 'subscribe', resource: THREAD_A },
      {  type: 'subscribe', resource: THREAD_B },
    ])

    // 同资源第二消费者不产生新 wire 消息；释放一个仍保持订阅。
    releaseA2()
    expect(socket.sentMessages()).toHaveLength(2)
    releaseA1()
    expect(socket.sentMessages()).toEqual([
      {  type: 'subscribe', resource: THREAD_A },
      {  type: 'subscribe', resource: THREAD_B },
      {  type: 'unsubscribe', resource: THREAD_A },
    ])
    // 幂等释放。
    releaseA1()
    expect(socket.sentMessages()).toHaveLength(3)

    releaseB()
    expect(socket.sentMessages().at(-1)).toEqual({
      
      type: 'unsubscribe',
      resource: THREAD_B,
    })
  })

  it('rejects a noncanonical subscription ID and omits an invalid cached head', () => {
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    expect(() => manager.subscribe({ ...THREAD_A, id: `0${THREAD_A.id}` }, {})).toThrow('Invalid event subscription resource ID')
    expect(socket.sentMessages()).toEqual([])

    manager.subscribe(THREAD_A, { getAfterEntryId: () => '9223372036854775808' })
    expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource: THREAD_A }])
  })

  it('shares the latest execution tree with a new listener without a wire refresh', () => {
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    const releaseFirst = manager.subscribe(TREE_A, {})
    const cursor = 'a'.repeat(64)
    socket.emitServer({ type: 'subscribed', resource: TREE_A, cursor })
    socket.emitServer({ type: 'event', resource: TREE_A, name: 'snapshot', cursor, data: { nodes: [] } })
    const listener = { onEvent: vi.fn() }
    const releaseSecond = manager.subscribe(TREE_A, listener)

    expect(listener.onEvent).toHaveBeenCalledWith('snapshot', { nodes: [] }, cursor)
    expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource: TREE_A }])
    expect(manager.requestResourceRefresh(TREE_A)).toBe(true)
    expect(socket.sentMessages().at(-1)).toEqual({ type: 'refresh', resource: TREE_A })

    releaseFirst()
    expect(socket.sentMessages()).toHaveLength(2)
    releaseSecond()
    expect(socket.sentMessages().at(-1)).toEqual({ type: 'unsubscribe', resource: TREE_A })
    expect(manager.requestResourceRefresh(TREE_A)).toBe(false)
  })

  it('applies an execution-tree delta and requests one baseline for an unprovable gap', () => {
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    const listener = { onEvent: vi.fn(), onError: vi.fn() }
    const base = 'a'.repeat(64)
    const next = 'b'.repeat(64)
    const node = {
      threadId: TREE_A.id, kind: 'USER', parentThreadId: null, name: 'Main',
      agentId: '286331153000000001', agentName: 'Agent', driver: 'builtin',
      execution: null, modelName: 'model', variant: null,
      status: 'IDLE', executionControl: 'RUNNABLE',
      turnCount: 1, toolCallCount: 0, outcome: null, updatedAt: 1,
    } as const
    manager.subscribe(TREE_A, listener)
    socket.emitServer({ type: 'subscribed', resource: TREE_A, cursor: base })
    socket.emitServer({ type: 'event', resource: TREE_A, name: 'snapshot', cursor: base, data: { nodes: [node] } })
    const running = { ...node, status: 'RUNNING' } as const
    socket.emitServer({ type: 'event', resource: TREE_A, name: 'delta', cursor: next,
      data: { fromCursor: base, nodes: [running], removedThreadIds: [] } })
    expect(listener.onEvent).toHaveBeenLastCalledWith('snapshot', { nodes: [running] }, next)
    expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource: TREE_A }])
    const gap = { type: 'event', resource: TREE_A, name: 'delta', cursor: 'c'.repeat(64),
      data: { fromCursor: base, nodes: [], removedThreadIds: [] } } as const
    socket.emitServer({ ...gap, data: { ...gap.data, nodes: [], removedThreadIds: [] } })
    socket.emitServer({ type: 'resync', resource: TREE_A })
    expect(socket.sentMessages()).toEqual([{ type: 'subscribe', resource: TREE_A }, { type: 'refresh', resource: TREE_A }])
    expect(listener.onEvent).toHaveBeenCalledTimes(2)
    expect(listener.onError).not.toHaveBeenCalled()

    socket.emitServer({ type: 'error', resource: TREE_A, code: 'TREE_SNAPSHOT_FAILED', message: 'busy' })
    expect(listener.onError).toHaveBeenCalledWith('TREE_SNAPSHOT_FAILED', 'busy')
    expect(socket.sentMessages()).toHaveLength(2)
    socket.emitServer({ type: 'resync', resource: TREE_A })
    socket.emitServer({ type: 'resync', resource: TREE_A })
    expect(socket.sentMessages()).toHaveLength(3)
    expect(socket.sentMessages().at(-1)).toEqual({ type: 'refresh', resource: TREE_A })
  })

  it('refcounts the same listener on one resource: first release keeps the wire subscription', () => {
    const { manager, harness } = setup()
    const socket = harness.openLatest()

    const listener = { onEvent: vi.fn() }
    const release1 = manager.subscribe(THREAD_A, listener)
    const release2 = manager.subscribe(THREAD_A, listener)
    expect(socket.sentMessages()).toEqual([{  type: 'subscribe', resource: THREAD_A }])

    // 第一个 unsubscribe 不能错误拆 wire：同一 listener 仍有真实 refcount。
    release1()
    expect(socket.sentMessages()).toHaveLength(1)
    socket.emitServer({ type: 'event', resource: THREAD_A, name: 'snapshot', data: threadSnapshot(THREAD_A.id) })
    expect(listener.onEvent).toHaveBeenCalledTimes(1)

    // 末 ref 才 unsubscribe，之后不再派发。
    release2()
    expect(socket.sentMessages().at(-1)).toEqual({
      
      type: 'unsubscribe',
      resource: THREAD_A,
    })
    socket.emitServer({ type: 'resync', resource: THREAD_A })
    expect(listener.onEvent).toHaveBeenCalledTimes(1)
  })

  it('suspends a shared Thread wire lease and resumes from the newest cache head', () => {
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    let head = SNAPSHOT_HEAD
    const onEvent = vi.fn()
    const releaseSnapshot = manager.subscribe(THREAD_A, {
      getAfterEntryId: () => head,
      onEvent,
    })
    const releaseRealtime = manager.subscribe(THREAD_A, { onEvent })
    expect(socket.sentMessages()).toEqual([{
      type: 'subscribe', resource: THREAD_A, afterEntryId: SNAPSHOT_HEAD,
    }])

    expect(manager.suspendThread(THREAD_A)).toBe(true)
    expect(manager.requestThreadRefresh(THREAD_A)).toBe(false)
    head = SNAPSHOT_NEXT_HEAD
    socket.emitServer({
      type: 'event', resource: THREAD_A, name: 'realtime', data: { type: 'MODEL_DELTA' },
    })
    expect(onEvent).not.toHaveBeenCalled()
    expect(manager.resumeThread(THREAD_A)).toBe(true)
    expect(socket.sentMessages().slice(-2)).toEqual([
      { type: 'unsubscribe', resource: THREAD_A },
      { type: 'subscribe', resource: THREAD_A, afterEntryId: SNAPSHOT_NEXT_HEAD },
    ])

    releaseSnapshot()
    releaseRealtime()
  })

  it('resubscribes the ChatSpace tree with a fresh subscription identity', () => {
    vi.useFakeTimers()
    const { manager, harness } = setup()
    const first = harness.openLatest()
    connectLatest(first)
    const release = manager.subscribe(CHAT_SPACE_TREE_A, {})
    expect(first.sentMessages()).toContainEqual({ type: 'subscribe', resource: CHAT_SPACE_TREE_A, subscriptionId: directoryId(first) })
    first.fail()
    vi.advanceTimersByTime(250)
    const reconnected = harness.openLatest()
    connectLatest(reconnected, EVENT_NODE_B, CONNECTION_B)
    expect(reconnected.sentMessages()).toContainEqual({
      type: 'subscribe', resource: CHAT_SPACE_TREE_A, subscriptionId: directoryId(reconnected),
    })
    expect(directoryId(reconnected)).not.toBe(directoryId(first))
    release()
  })

  it('delivers initial onSubscribed to late-joining 2nd+ listeners after subscribed ACK and resets on disconnect or suspend', () => {
    vi.useFakeTimers()
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {})

    const firstDirectory = { onDirectorySubscribed: vi.fn() }
    const firstThread = { onSubscribed: vi.fn() }
    const firstTree = { onSubscribed: vi.fn() }
    const releaseDirectory1 = manager.subscribe(CHAT_SPACE_TREE_A, firstDirectory)
    const releaseThread1 = manager.subscribe(THREAD_A, firstThread)
    const releaseTree1 = manager.subscribe(TREE_A, firstTree)

    socket.emitServer({ type: 'subscribed', resource: CHAT_SPACE_TREE_A, subscriptionId: directoryId(socket) })
    socket.emitServer({ type: 'event', resource: CHAT_SPACE_TREE_A, name: 'snapshot', data: { groups: [], sessions: [] }, subscriptionId: directoryId(socket) })
    socket.emitServer({ type: 'subscribed', resource: THREAD_A, cursor: '0' })
    socket.emitServer({ type: 'subscribed', resource: TREE_A, cursor: 'a'.repeat(64) })

    expect(firstDirectory.onDirectorySubscribed).toHaveBeenCalledTimes(1)
    expect(firstDirectory.onDirectorySubscribed).toHaveBeenCalledWith()
    expect(firstThread.onSubscribed).toHaveBeenCalledTimes(1)
    expect(firstTree.onSubscribed).toHaveBeenCalledTimes(1)

    const sentBeforeSecond = socket.sentMessages().length

    // 同资源的第 2 个监听者在 subscribed ACK 之后加入：立即收到当前游标的首轮同步回调，不重发 subscribe。
    const secondDirectory = { onDirectorySubscribed: vi.fn() }
    const releaseDirectory2 = manager.subscribe(CHAT_SPACE_TREE_A, secondDirectory)
    expect(secondDirectory.onDirectorySubscribed).toHaveBeenCalledTimes(1)
    expect(secondDirectory.onDirectorySubscribed).toHaveBeenCalledWith()
    expect(firstDirectory.onDirectorySubscribed).toHaveBeenCalledTimes(1)
    // 同一 listener 重复注册只增加 refcount，不重复回调。
    const releaseDirectory2Dup = manager.subscribe(CHAT_SPACE_TREE_A, secondDirectory)
    expect(secondDirectory.onDirectorySubscribed).toHaveBeenCalledTimes(1)
    expect(socket.sentMessages()).toHaveLength(sentBeforeSecond)

    const secondThread = { onSubscribed: vi.fn() }
    const releaseThread2 = manager.subscribe(THREAD_A, secondThread)
    expect(secondThread.onSubscribed).toHaveBeenCalledTimes(1)
    expect(secondThread.onSubscribed).toHaveBeenCalledWith('0')
    expect(socket.sentMessages()).toHaveLength(sentBeforeSecond)

    // thread-tree shares its subscribed acknowledgement without a refresh.
    const secondTree = { onSubscribed: vi.fn() }
    const releaseTree2 = manager.subscribe(TREE_A, secondTree)
    expect(secondTree.onSubscribed).toHaveBeenCalledTimes(1)
    expect(secondTree.onSubscribed).toHaveBeenCalledWith('a'.repeat(64))
    expect(socket.sentMessages()).toHaveLength(sentBeforeSecond)

    // 单个后加入 listener 的 onSubscribed 抛错被隔离，不影响返回清理函数。
    const throwingDirectory = {
      onDirectorySubscribed: vi.fn(() => {
        throw new Error('late listener boom')
      }),
    }
    const releaseThrowing = manager.subscribe(CHAT_SPACE_TREE_A, throwingDirectory)
    expect(throwingDirectory.onDirectorySubscribed).toHaveBeenCalledTimes(1)
    expect(consoleError).toHaveBeenCalledTimes(1)
    releaseThrowing()

    // 暂停中的 Thread 不向新加入监听者派发旧连接游标；恢复后由新 subscribed ACK 统一派发。
    expect(manager.suspendThread(THREAD_A)).toBe(true)
    const whileSuspended = { onSubscribed: vi.fn() }
    const releaseWhileSuspended = manager.subscribe(THREAD_A, whileSuspended)
    expect(whileSuspended.onSubscribed).not.toHaveBeenCalled()
    expect(manager.resumeThread(THREAD_A)).toBe(true)
    socket.emitServer({ type: 'subscribed', resource: THREAD_A, cursor: '0' })
    expect(whileSuspended.onSubscribed).toHaveBeenCalledWith('0')

    // 断线期间加入的监听者不会收到旧连接的已失效游标，等待重连后的新 subscribed ACK。
    socket.fail()
    const whileClosed = { onDirectorySubscribed: vi.fn() }
    const releaseWhileClosed = manager.subscribe(CHAT_SPACE_TREE_A, whileClosed)
    expect(whileClosed.onDirectorySubscribed).not.toHaveBeenCalled()

    vi.advanceTimersByTime(250)
    const reconnected = harness.openLatest()
    reconnected.emitServer({ type: 'subscribed', resource: CHAT_SPACE_TREE_A, subscriptionId: directoryId(reconnected) })
    expect(whileClosed.onDirectorySubscribed).toHaveBeenCalledWith()

    releaseDirectory1()
    releaseDirectory2()
    releaseDirectory2Dup()
    releaseThread1()
    releaseThread2()
    releaseTree1()
    releaseTree2()
    releaseWhileSuspended()
    releaseWhileClosed()
  })

  it('registers the listener before sending the first subscribe', () => {
    const { manager, harness } = setup()
    const socket = harness.openLatest()

    // send() 同步派发 subscribed ack：若 listener 未先登记，ack 会因无监听者而丢失。
    socket.onSendResponse = { type: 'subscribed', resource: THREAD_A, cursor: '0' }
    const onSubscribed = vi.fn()
    manager.subscribe(THREAD_A, { onSubscribed })
    expect(onSubscribed).toHaveBeenCalledWith('0')
  })

  it('holds subscribes until open and re-subscribes every active resource on reconnect', () => {
    vi.useFakeTimers()
    const { manager, harness } = setup()
    manager.subscribe(THREAD_A, {})
    manager.subscribe(CHAT_SPACE_TREE_A, {})
    // 未 open：wire 上没有任何消息。
    expect(harness.latest?.sentMessages() ?? []).toHaveLength(0)

    // 首次 open：重发全部 active subscriptions。
    harness.openLatest()
    expect(harness.latest?.sentMessages()).toEqual([
      {  type: 'subscribe', resource: THREAD_A },
      {  type: 'subscribe', resource: CHAT_SPACE_TREE_A, subscriptionId: expect.any(String) },
    ])

    // 断线重连：新 socket open 后再次重发。
    harness.latest?.fail()
    vi.advanceTimersByTime(250)
    expect(harness.channels).toHaveLength(2)
    harness.openLatest()
    expect(harness.latest?.sentMessages()).toEqual([
      {  type: 'subscribe', resource: THREAD_A },
      {  type: 'subscribe', resource: CHAT_SPACE_TREE_A, subscriptionId: expect.any(String) },
    ])
  })

  it('after a liveness fence the manager resubscribes and the listener refetches the snapshot', () => {
    vi.useFakeTimers()
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    connectLatest(socket, EVENT_NODE_A, CONNECTION_A)

    // 订阅建立（subscribed ack）即回读权威快照：sync 是 useResourceSync 对账的入口。
    const sync = vi.fn()
    const onSubscribed = vi.fn<(cursor: string) => void>()
    socket.onSendResponse = { type: 'subscribed', resource: THREAD_A, cursor: '0' }
    manager.subscribe(THREAD_A, {
      onSubscribed: (cursor) => {
        onSubscribed(cursor)
        sync()
      },
    })
    expect(onSubscribed).toHaveBeenCalledWith('0')
    expect(sync).toHaveBeenCalledTimes(1)

    // 失联 fence：最后一条合法帧之后连续 3 个 heartbeat 周期（3 × 20s）无帧，旧连接被 fence；
    // 首次退避 250ms（jitter 已固定为 0）后建立新连接。
    vi.advanceTimersByTime(60_000)
    expect(manager.getConnectionState().reason).toMatchObject({ cause: 'liveness-timeout' })
    expect(harness.channels).toHaveLength(1)
    vi.advanceTimersByTime(250)
    expect(harness.channels).toHaveLength(2)

    // 新连接：Manager 立即重发订阅；重订阅 ack 携带新游标并再次回读快照，恢复数据而不是重放副作用。
    const reconnected = harness.openLatest()
    connectLatest(reconnected, EVENT_NODE_B, CONNECTION_B)
    expect(reconnected.sentMessages()).toEqual([
      { type: 'subscribe', resource: THREAD_A },
    ])
    reconnected.emitServer({ type: 'subscribed', resource: THREAD_A, cursor: '0' })
    expect(onSubscribed).toHaveBeenNthCalledWith(2, '0')
    expect(sync).toHaveBeenCalledTimes(2)
  })

  it('publishes a fresh connection identity after every reconnect and clears it on close', () => {
    vi.useFakeTimers()
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    expect(manager.getIdentity()).toBeNull()
    const identities: unknown[] = []
    const unsubscribe = manager.subscribeIdentity((identity) => identities.push(identity))

    connectLatest(socket)
    expect(manager.getIdentity()).toEqual({
      eventNodeId: EVENT_NODE_A,
      connectionId: CONNECTION_A,
      heartbeatIntervalMillis: '20000',
    })

    socket.fail()
    expect(manager.getIdentity()).toBeNull()
    vi.advanceTimersByTime(250)
    const reconnected = harness.openLatest()
    expect(manager.getIdentity()).toBeNull()
    connectLatest(reconnected, EVENT_NODE_B, CONNECTION_B)
    expect(manager.getIdentity()).toEqual({
      eventNodeId: EVENT_NODE_B,
      connectionId: CONNECTION_B,
      heartbeatIntervalMillis: '20000',
    })
    expect(identities).toEqual([
      null,
      { eventNodeId: EVENT_NODE_A, connectionId: CONNECTION_A, heartbeatIntervalMillis: '20000' },
      null,
      { eventNodeId: EVENT_NODE_B, connectionId: CONNECTION_B, heartbeatIntervalMillis: '20000' },
    ])
    unsubscribe()
  })

  it('allocates monotonic revisions per physical socket, rejects mismatched sessions, and resets after reconnect', async () => {
    vi.useFakeTimers()
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    connectLatest(socket)

    const first = manager.registerUsage(usage())
    const second = manager.registerUsage(usage(BROWSER_SESSION_A, CLAIM_B))
    await Promise.resolve()
    await Promise.resolve()
    await Promise.resolve()
    await Promise.resolve()
    expect(socket.sentMessages()).toEqual([
      {
        type: 'ide-use',
        browserSessionId: BROWSER_SESSION_A,
        revision: '1',
        views: [{ environmentId: ENVIRONMENT_A, viewId: VIEW_A, claimId: CLAIM_A, action: 'create' }],
        publicKey: relayPublicKey,
      },
      {
        type: 'ide-use',
        browserSessionId: BROWSER_SESSION_A,
        revision: '2',
        views: [{ environmentId: ENVIRONMENT_A, viewId: VIEW_A, claimId: CLAIM_B, action: 'create' }],
        publicKey: relayPublicKey,
      },
    ])

    socket.emitServer({
      type: 'ide-use-accepted',
      revision: '1',
      intents: [{ viewId: VIEW_A, claimId: CLAIM_A, intentRevision: '1' }],
    })
    await expect(first).resolves.toMatchObject({
      revision: '1',
      intents: [{ viewId: VIEW_A, claimId: CLAIM_A, intentRevision: '1' }],
      acceptedAt: expect.any(Number),
    })

    socket.emitServer({
      type: 'ide-use-accepted',
      revision: '2',
      intents: [{ viewId: VIEW_A, claimId: CLAIM_B, intentRevision: '2' }],
    })
    await expect(second).resolves.toMatchObject({
      revision: '2',
      intents: [{ viewId: VIEW_A, claimId: CLAIM_B, intentRevision: '2' }],
      acceptedAt: expect.any(Number),
    })

    // 服务端已接受后，同一物理连接仍只能绑定一个浏览器会话，且校验失败不推进 revision。
    await expect(manager.registerUsage(usage(BROWSER_SESSION_B))).rejects.toThrow(
      'browserSessionId is fixed for this connection',
    )
    const third = manager.registerUsage(usage())
    await Promise.resolve()
    await Promise.resolve()
    await Promise.resolve()
    expect(socket.sentMessages().at(-1)).toMatchObject({ revision: '3', publicKey: relayPublicKey })
    socket.emitServer({
      type: 'ide-use-accepted',
      revision: '3',
      intents: [{ viewId: VIEW_A, claimId: CLAIM_A, intentRevision: '3' }],
    })
    await expect(third).resolves.toMatchObject({ revision: '3' })

    // 物理连接重建后，新 socket 重新从 revision 1 开始分配。
    socket.fail()
    vi.advanceTimersByTime(250)
    const reconnected = harness.openLatest()
    connectLatest(reconnected, EVENT_NODE_B, CONNECTION_B)
    const fourth = manager.registerUsage(usage())
    await Promise.resolve()
    await Promise.resolve()
    await Promise.resolve()
    expect(reconnected.sentMessages()).toEqual([
      {
        type: 'ide-use',
        browserSessionId: BROWSER_SESSION_A,
        revision: '1',
        views: [{ environmentId: ENVIRONMENT_A, viewId: VIEW_A, claimId: CLAIM_A, action: 'create' }],
        publicKey: relayPublicKey,
      },
    ])
    reconnected.emitServer({
      type: 'ide-use-accepted',
      revision: '1',
      intents: [{ viewId: VIEW_A, claimId: CLAIM_A, intentRevision: '1' }],
    })
    await expect(fourth).resolves.toMatchObject({ revision: '1' })
  })

  it('validates pending action shapes and rejects mismatched ide-use-accepted intents', async () => {
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    connectLatest(socket)

    await expect(manager.registerUsage({
      browserSessionId: BROWSER_SESSION_A,
      // @ts-expect-error Exercise runtime rejection of an epoch without an instance.
      views: [{
        environmentId: ENVIRONMENT_A,
        viewId: VIEW_A,
        claimId: CLAIM_A,
        action: 'recover',
        originalClaimId: CLAIM_B,
        originalEventNodeId: EVENT_NODE_A,
        originalConnectionId: CONNECTION_A,
        expectedBindingEpoch: '4',
      }],
    })).rejects.toThrow('requires expectedDaemonInstanceId')

    const recover = manager.registerUsage({
      browserSessionId: BROWSER_SESSION_A,
      views: [{
        environmentId: ENVIRONMENT_A,
        viewId: VIEW_A,
        claimId: CLAIM_A,
        action: 'recover',
        originalClaimId: CLAIM_B,
        originalEventNodeId: EVENT_NODE_A,
        originalConnectionId: CONNECTION_A,
        expectedDaemonInstanceId: DAEMON_A,
      }],
    })
    await Promise.resolve()
    await Promise.resolve()
    await Promise.resolve()
    expect(socket.sentMessages().at(-1)).toEqual({
      type: 'ide-use',
      browserSessionId: BROWSER_SESSION_A,
      revision: '1',
      views: [{
        environmentId: ENVIRONMENT_A,
        viewId: VIEW_A,
        claimId: CLAIM_A,
        action: 'recover',
        originalClaimId: CLAIM_B,
        originalEventNodeId: EVENT_NODE_A,
        originalConnectionId: CONNECTION_A,
        expectedDaemonInstanceId: DAEMON_A,
      }],
      publicKey: relayPublicKey,
    })
    socket.emitServer({
      type: 'ide-use-accepted',
      revision: '1',
      intents: [{ viewId: VIEW_A, claimId: CLAIM_A, intentRevision: '1' }],
    })
    await expect(recover).resolves.toMatchObject({ revision: '1' })

    await expect(manager.registerUsage({
      browserSessionId: BROWSER_SESSION_A,
      views: [{
        environmentId: ENVIRONMENT_A,
        viewId: VIEW_A,
        claimId: CLAIM_A,
        action: 'create',
        directory: '   ',
      }],
    })).rejects.toThrow('directory')

    const pending = manager.registerUsage({
      browserSessionId: BROWSER_SESSION_A,
      views: [{
        environmentId: ENVIRONMENT_A,
        viewId: VIEW_A,
        claimId: CLAIM_A,
        action: 'resume',
        expectedDaemonInstanceId: DAEMON_A,
        expectedBindingEpoch: '4',
      }],
    })
    await Promise.resolve()
    await Promise.resolve()
    await Promise.resolve()
    socket.emitServer({
      type: 'ide-use-accepted',
      revision: '2',
      intents: [{ viewId: VIEW_A, claimId: CLAIM_B, intentRevision: '2' }],
    })
    await expect(pending).rejects.toThrow('do not match pending views')
  })

  it('rejects a pending usage on connection loss and never replays it after reconnect', async () => {
    vi.useFakeTimers()
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    connectLatest(socket)
    const pending = manager.registerUsage(usage())
    const rejected = expect(pending).rejects.toThrow('connection closed')

    socket.fail()
    await rejected
    vi.advanceTimersByTime(250)
    const reconnected = harness.openLatest()
    connectLatest(reconnected, EVENT_NODE_B, CONNECTION_B)
    expect(reconnected.sentMessages()).toEqual([])
  })

  it('rejects pending usage on a connection-level server error', async () => {
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    connectLatest(socket)
    const pending = manager.registerUsage(usage())
    socket.emitServer({ type: 'error', code: 'IDE_USE_REJECTED', message: 'conflict' })
    await expect(pending).rejects.toThrow('IDE_USE_REJECTED: conflict')
  })

  it('dispatches subscribed/event/resync/error to the resource listeners and exposes cursors', () => {
    const { manager, harness } = setup()
    harness.openLatest()
    const socket = harness.latest as NonNullable<typeof harness.latest>

    const onSubscribed = vi.fn<(cursor: string) => void>()
    const onEvent = vi.fn<(name: string, data: unknown, cursor: string | undefined) => void>()
    const onResync = vi.fn()
    const onError = vi.fn<(code: string, message: string) => void>()
    const otherOnEvent = vi.fn()
    manager.subscribe(THREAD_A, { onSubscribed, onEvent, onResync, onError })
    manager.subscribe(CHAT_SPACE_TREE_A, { onEvent: otherOnEvent })

    socket.emitServer({ type: 'subscribed', resource: THREAD_A, cursor: '0' })
    expect(onSubscribed).toHaveBeenCalledWith('0')
    expect(otherOnEvent).not.toHaveBeenCalled()

    socket.emitServer({ type: 'event', resource: THREAD_A, name: 'snapshot', data: threadSnapshot(THREAD_A.id, '6') })
    socket.emitServer({ type: 'event', resource: THREAD_A, name: 'realtime', data: { type: 'MODEL_DELTA' } })
    expect(onEvent.mock.calls).toEqual([
      ['snapshot', threadSnapshot(THREAD_A.id, '6'), undefined],
      ['realtime', { type: 'MODEL_DELTA' }, undefined],
    ])

    socket.emitServer({ type: 'resync', resource: THREAD_A })
    expect(onResync).toHaveBeenCalledTimes(1)

    socket.emitServer({ type: 'error', resource: THREAD_A, code: 'THREAD_SNAPSHOT_FAILED', message: 'boom' })
    expect(onError).toHaveBeenCalledWith('THREAD_SNAPSHOT_FAILED', 'boom')

    // 其他资源的事件不派发给 threadA。
    socket.emitServer({ type: 'subscribed', resource: CHAT_SPACE_TREE_A, subscriptionId: directoryId(socket) })
    socket.emitServer({ type: 'event', resource: CHAT_SPACE_TREE_A, name: 'snapshot', data: { groups: [], sessions: [] }, subscriptionId: directoryId(socket) })
    expect(onEvent).toHaveBeenCalledTimes(2)
    expect(otherOnEvent).toHaveBeenCalledWith('snapshot', { groups: [], sessions: [] }, undefined)
    // 未订阅资源与无资源 error 一律丢弃。
    socket.emitServer({ type: 'subscribed', resource: THREAD_B, cursor: '1' })
    socket.emitServer({ type: 'error', code: 'INTERNAL', message: 'orphan' })
    expect(onSubscribed).toHaveBeenCalledTimes(1)
    expect(onError).toHaveBeenCalledTimes(1)
  })

  it('isolates listener callback exceptions so one consumer cannot block the others', () => {
    const { manager, harness } = setup()
    harness.openLatest()
    const socket = harness.latest as NonNullable<typeof harness.latest>
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {})

    const failing = {
      onSubscribed: vi.fn(() => {
        throw new Error('subscribed boom')
      }),
      onEvent: vi.fn(() => {
        throw new Error('event boom')
      }),
      onResync: vi.fn(() => {
        throw new Error('resync boom')
      }),
      onError: vi.fn(() => {
        throw new Error('error boom')
      }),
    }
    const healthy = {
      onSubscribed: vi.fn(),
      onEvent: vi.fn(),
      onResync: vi.fn(),
      onError: vi.fn(),
    }
    manager.subscribe(THREAD_A, failing)
    manager.subscribe(THREAD_A, healthy)

    // 四类派发共用同一隔离路径：任一 listener 抛错后同资源其他 listener 仍能收到。
    socket.emitServer({ type: 'subscribed', resource: THREAD_A, cursor: '0' })
    socket.emitServer({
      type: 'event',
      resource: THREAD_A,
      name: 'snapshot',
      data: threadSnapshot(THREAD_A.id, '2'),
    })
    socket.emitServer({ type: 'resync', resource: THREAD_A })
    socket.emitServer({ type: 'error', resource: THREAD_A, code: 'THREAD_SNAPSHOT_FAILED', message: 'boom' })

    expect(healthy.onSubscribed).toHaveBeenCalledWith('0')
    expect(healthy.onEvent).toHaveBeenCalledWith('snapshot', threadSnapshot(THREAD_A.id, '2'), undefined)
    expect(healthy.onResync).toHaveBeenCalledTimes(1)
    expect(healthy.onError).toHaveBeenCalledWith('THREAD_SNAPSHOT_FAILED', 'boom')
    expect(failing.onSubscribed).toHaveBeenCalledTimes(1)
    expect(failing.onEvent).toHaveBeenCalledTimes(1)
    expect(failing.onResync).toHaveBeenCalledTimes(1)
    expect(failing.onError).toHaveBeenCalledTimes(1)
    expect(consoleError).toHaveBeenCalledTimes(4)
  })

  it('forwards a full snapshot-ref message and the scoped invalid-payload error', () => {
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    const onSnapshotRef = vi.fn()
    const onEvent = vi.fn()
    const onError = vi.fn<(code: string, message: string) => void>()
    manager.subscribe(THREAD_A, { onSnapshotRef, onEvent, onError })
    manager.subscribe(TREE_A, { onSnapshotRef })

    // Thread 的 version 是帧顶层字段，完整消息原样转发。
    socket.emitServer({
      type: 'snapshot-ref',
      resource: THREAD_A,
      fingerprint: 'a'.repeat(64),
      version: '9223372036854775807',
    })
    expect(onSnapshotRef).toHaveBeenLastCalledWith({
      type: 'snapshot-ref',
      resource: THREAD_A,
      fingerprint: 'a'.repeat(64),
      version: '9223372036854775807',
    })
    // 执行树没有 version，可用 'version' in message 判别。
    socket.emitServer({ type: 'snapshot-ref', resource: TREE_A })
    expect(onSnapshotRef).toHaveBeenLastCalledWith({ type: 'snapshot-ref', resource: TREE_A })
    const [treeMessage] = onSnapshotRef.mock.calls[1] ?? []
    expect(treeMessage != null && 'version' in treeMessage).toBe(false)
    // snapshot-ref 不是资源事件，也不当成错误。
    expect(onEvent).not.toHaveBeenCalled()
    expect(onError).not.toHaveBeenCalled()

    // 解码器合成的资源级坏载荷经既有 onError 分发，不带原始载荷。
    socket.emitRawServer(JSON.stringify({
      type: 'event', resource: THREAD_A, name: 'snapshot', data: { version: 987654321 },
    }))
    expect(onError).toHaveBeenCalledWith(
      INVALID_EVENT_PAYLOAD,
      'received an invalid thread snapshot payload for this resource',
    )
    expect(onEvent).not.toHaveBeenCalled()
    // 订阅仍有效：后续合法快照照常到达同一 listener。
    socket.emitServer({ type: 'event', resource: THREAD_A, name: 'snapshot', data: threadSnapshot(THREAD_A.id) })
    expect(onEvent).toHaveBeenCalledTimes(1)
  })

  it('does not deliver resource hints to a suspended subscription', () => {
    const { manager, harness } = setup()
    const socket = harness.openLatest()
    const onSnapshotRef = vi.fn()
    const onError = vi.fn()
    manager.subscribe(THREAD_A, { onSnapshotRef, onError })
    expect(manager.suspendThread(THREAD_A)).toBe(true)

    socket.emitServer({ type: 'snapshot-ref', resource: THREAD_A, fingerprint: 'a'.repeat(64), version: '1' })
    socket.emitRawServer(JSON.stringify({
      type: 'event', resource: THREAD_A, name: 'snapshot', data: { version: 987654321 },
    }))
    expect(onSnapshotRef).not.toHaveBeenCalled()
    expect(onError).not.toHaveBeenCalled()
  })

  it('cleans up: released listeners no longer receive dispatch and the entry is removed', () => {
    const { manager, harness } = setup()
    harness.openLatest()
    const socket = harness.latest as NonNullable<typeof harness.latest>

    const onEvent = vi.fn()
    const onEvent2 = vi.fn()
    const release = manager.subscribe(THREAD_A, { onEvent })
    const release2 = manager.subscribe(THREAD_A, { onEvent: onEvent2 })

    release()
    socket.emitServer({ type: 'event', resource: THREAD_A, name: 'snapshot', data: threadSnapshot(THREAD_A.id) })
    expect(onEvent).not.toHaveBeenCalled()
    expect(onEvent2).toHaveBeenCalledTimes(1)

    release2()
    socket.emitServer({ type: 'resync', resource: THREAD_A })
    expect(onEvent2).toHaveBeenCalledTimes(1)
    // 最后一个 listener 释放后 wire 上出现 unsubscribe。
    expect(socket.sentMessages().at(-1)).toEqual({
      
      type: 'unsubscribe',
      resource: THREAD_A,
    })
  })
})
