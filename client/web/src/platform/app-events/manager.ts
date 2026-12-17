import type { MuxStream } from '@/platform/mux'
import { tabPublicKey } from '@/platform/mux/relay'
import type { DaemonTarget } from '@/platform/mux/daemon-connections'

import {
  ApplicationEventConnection,
  type ApplicationEventConnectionState,
} from '@/platform/app-events/connection'
import type { ApplicationEventChannelFactory } from '@/platform/app-events/channel'
import type {
  ApplicationEventChatSpaceResource,
  ApplicationEventConnectionIdentity,
  ApplicationEventIdeUse,
  FileGrantIntent,
  ApplicationEventIdeUseIntentRevision,
  ApplicationEventIdeUseView,
  ApplicationEventName,
  ApplicationEventResource,
  ApplicationEventRevision,
  ApplicationEventServerMessage,
  SnapshotRefMessage,
} from '@/platform/app-events/protocol'
import type { HarnessThreadTreeNodeDTO } from '@/shared/api/generated/contracts'
import { createUuid, isCanonicalUuid } from '@/shared/lib/uuid'
import { hasExactKeys, isRecord, isValidIdeDirectory } from '@/shared/lib/value'

interface ApplicationEventListener {
  /** Thread subscribe/reconnect 用当前缓存的真实 Entry head 续接。 */
  getAfterEntryId?: () => string | undefined
  /** ChatSpace tree subscribe/reconnect 用当前已应用的 tree_version 续接。 */
  getAfterTreeVersion?: () => string | undefined
  /** wire 订阅建立（首次与每次重连后都会触发）；cursor 是资源当前游标。 */
  onSubscribed?: (cursor: string) => void
  /** 资源事件：thread 为 snapshot/realtime，canvas 为 revision，其他通知资源为 changed。 */
  onEvent?: (name: ApplicationEventName, data: unknown, cursor: string | undefined) => void
  /** 服务端要求整体替换为全量快照。 */
  onResync?: () => void
  /**
   * 该资源的快照超出单帧预算：内容不在 wire 上，消费方必须回读权威 HTTP 事实。
   *
   * <p>完整消息原样转发（Thread 分支带顶层 version），用 {@code 'version' in message} 判别；
   * 它不代表订阅失效：物理连接与其他资源不受影响，也不应触发重订阅循环。
   */
  onSnapshotRef?: (message: SnapshotRefMessage) => void
  /** 服务端报告该资源订阅/事件处理失败（含衔接后的 {@link INVALID_EVENT_PAYLOAD}）。 */
  onError?: (code: string, message: string) => void
}

interface ApplicationEventManagerOptions {
  url: string
  /** 测试注入；生产使用浏览器 Mux 事件通道。 */
  channelFactory?: ApplicationEventChannelFactory
}

/** ide-use 的异步确认；携带服务端已接受的 revision、各待确认意图 revision 与客户端 T1 时间戳。 */
export interface ApplicationEventIdeUseAck {
  revision: ApplicationEventRevision
  intents: ApplicationEventIdeUseIntentRevision[]
  acceptedAt: number
}

interface SubscriptionEntry {
  resource: ApplicationEventResource
  suspended: boolean
  /** 当前连接已确认的订阅游标；未收到 subscribed、暂停或断线重订时为 null。 */
  subscribedCursor: string | null
  /** listener -> refcount：同一 listener 重复 subscribe 也计真实引用。 */
  refs: Map<ApplicationEventListener, number>
  threadTree?: { cursor: string; nodes: HarnessThreadTreeNodeDTO[] }
  recoveringTree?: boolean
}

export type ApplicationEventIdeUseRequest = Omit<ApplicationEventIdeUse, 'revision' | 'publicKey'>
export type { FileGrantIntent }

/** Existing file-transfer failure statuses retained under the new grant terminology. */
export class FileGrantError extends Error {
  constructor(readonly status: string) {
    super(`File grant: ${status}`)
    this.name = 'FileGrantError'
  }
}

interface PendingUsage {
  request: Pick<ApplicationEventIdeUse, 'browserSessionId' | 'revision' | 'views'>
  resolve: (ack: ApplicationEventIdeUseAck) => void
  reject: (error: Error) => void
}

interface PendingFileGrant {
  environmentId?: string
  resolve: (target: DaemonTarget) => void
  reject: (error: Error) => void
  timer: ReturnType<typeof setTimeout>
  signal?: AbortSignal
  onAbort?: () => void
}

interface PendingP2p {
  resolve: (answer: string) => void
  reject: (error: Error) => void
  timer: ReturnType<typeof setTimeout>
  signal?: AbortSignal
  onAbort?: () => void
}

const CANONICAL_POSITIVE_DECIMAL = /^[1-9][0-9]*$/
const MAX_SIGNED_LONG_DECIMAL = '9223372036854775807'
const MAX_SIGNED_LONG = BigInt(MAX_SIGNED_LONG_DECIMAL)
const MAX_IDE_USE_VIEWS = 64
const FILE_GRANT_TIMEOUT_MS = 15_000
const P2P_SIGNAL_TIMEOUT_MS = 15_000
const FILE_GRANT_RENEWAL_MS = 60_000

/**
 * 应用事件订阅管理：资源 listener/refcount、连接身份和 IDE 使用列表确认。
 * - 同一资源无论多少消费者都只有一条 wire 订阅：首 ref 发 subscribe（listener
 *   先登记再发送），末 ref 发 unsubscribe；同一 listener 重复 subscribe 有真实
 *   refcount，首个 unsubscribe 不拆 wire；
 * - 连接（重连）transport open 后重发所有 active subscriptions；connected 帧提供每次物理
 *   连接新的 eventNodeId/connectionId/heartbeatIntervalMillis；
 * - subscribed/event/resync/snapshot-ref/error 按资源分发给 listeners；按资源隔离的
 *   坏载荷（{@code INVALID_EVENT_PAYLOAD}）也经同一路径报告，不阻断其他资源；
 * - registerUsage 只在当前 ready（已收到 connected）时发送 ide-use，并以
 *   ide-use-accepted 确认；断线、协议错误或服务端拒绝会 reject，绝不在重连后自动
 *   重放该调用。
 */
export class ApplicationEventManager {
  private readonly connection: ApplicationEventConnection
  private readonly subscriptions = new Map<string, SubscriptionEntry>()
  private readonly identityListeners = new Set<
    (identity: ApplicationEventConnectionIdentity | null) => void
  >()
  private readonly threadResubscribeAttempts = new Set<string>()
  private readonly pendingUsages = new Map<string, PendingUsage>()
  private readonly pendingFileGrants = new Map<string, PendingFileGrant>()
  private readonly pendingP2p = new Map<string, PendingP2p>()
  private connectionIdentity: ApplicationEventConnectionIdentity | null = null
  private acceptedBrowserSessionId: string | null = null
  private usageRevision = 0n

  constructor(options: ApplicationEventManagerOptions) {
    this.connection = new ApplicationEventConnection({
      url: options.url,
      channelFactory: options.channelFactory,
      onOpen: () => this.handleOpen(),
      onMessage: (message) => this.dispatch(message),
      onClose: () => this.handleClose(),
    })
  }

  connect(): void {
    this.connection.connect()
  }

  disconnect(): void {
    this.connection.disconnect()
  }

  /** 当前 connected 帧确认的连接身份；尚未收到或连接已关闭时为 null。 */
  getIdentity(): ApplicationEventConnectionIdentity | null {
    return this.connectionIdentity
  }

  /** 订阅连接身份变化；立即回调当前值，返回取消函数。 */
  subscribeIdentity(
    listener: (identity: ApplicationEventConnectionIdentity | null) => void,
  ): () => void {
    this.identityListeners.add(listener)
    listener(this.connectionIdentity)
    return () => {
      this.identityListeners.delete(listener)
    }
  }

  /** 当前连接状态快照（connecting/ready/backoff/stopped 与结构化原因）。 */
  getConnectionState(): ApplicationEventConnectionState {
    return this.connection.getState()
  }

  /** 订阅连接状态快照；立即回调当前值，返回取消函数。 */
  subscribeConnectionState(
    listener: (state: ApplicationEventConnectionState) => void,
  ): () => void {
    return this.connection.subscribeState(listener)
  }

  /** 注册资源 listener；返回取消函数（幂等；同 listener 重复注册计真实 refcount）。 */
  subscribe(
    resource: ApplicationEventResource,
    listener: ApplicationEventListener,
  ): () => void {
    const key = resourceKey(resource)
    let entry = this.subscriptions.get(key)
    if (entry == null) {
      entry = { resource, refs: new Map(), suspended: false, subscribedCursor: null }
      this.subscriptions.set(key, entry)
    }
    const previous = entry.refs.get(listener) ?? 0
    entry.refs.set(listener, previous + 1)
    if (previous === 0 && entry.refs.size === 1) {
      // 首 ref：listener 已登记，此时才发首 subscribe（wire 响应可同步到达）。
      this.sendSubscribe(entry)
    } else if (previous === 0) {
      if (!entry.suspended && entry.subscribedCursor !== null) {
        const cursor = entry.subscribedCursor
        this.notifyListener(listener, (target) => {
          target.onSubscribed?.(cursor)
        })
        const tree = entry.threadTree
        if (tree != null) this.notifyListener(listener, target => target.onEvent?.('snapshot', { nodes: tree.nodes }, tree.cursor))
      }
    }
    return () => {
      const current = this.subscriptions.get(key)
      if (current == null) {
        return
      }
      const count = current.refs.get(listener)
      if (count == null) {
        return // 幂等：该 listener 已完全释放。
      }
      if (count > 1) {
        current.refs.set(listener, count - 1)
        return
      }
      current.refs.delete(listener)
      if (current.refs.size === 0) {
        this.subscriptions.delete(key)
        if (!current.suspended) {
          this.connection.send({ type: 'unsubscribe', resource })
        }
      }
    }
  }

  /** 暂停已订阅 Thread 的 wire 订阅，同时保留本地 listener/refcount。 */
  suspendThread(resource: Extract<ApplicationEventResource, { kind: 'thread' }>): boolean {
    const entry = this.subscriptions.get(resourceKey(resource))
    if (entry == null || entry.refs.size === 0 || entry.suspended) {
      return false
    }
    entry.suspended = true
    entry.subscribedCursor = null
    return this.connection.send({ type: 'unsubscribe', resource })
  }

  /** 恢复暂停的 Thread wire 订阅，afterEntryId 从当前 listener 缓存读取。 */
  resumeThread(resource: Extract<ApplicationEventResource, { kind: 'thread' }>): boolean {
    const entry = this.subscriptions.get(resourceKey(resource))
    if (entry == null || entry.refs.size === 0 || !entry.suspended) {
      return false
    }
    entry.suspended = false
    this.sendSubscribe(entry)
    return true
  }

  /** 补发丢失的 Thread wire 订阅；自动尝试每个资源每条连接仅一次。 */
  retryThreadSubscription(resource: Extract<ApplicationEventResource, { kind: 'thread' }>, explicit: boolean): void {
    const entry = this.subscriptions.get(resourceKey(resource))
    if (entry == null || entry.suspended || this.connectionIdentity == null
      || (!explicit && this.threadResubscribeAttempts.has(resource.id))) {
      return
    }
    this.threadResubscribeAttempts.add(resource.id)
    this.sendSubscribe(entry)
  }

  /** 请求已订阅 Thread 的强制权威快照；不增减本地或 wire refcount。 */
  requestThreadRefresh(resource: Extract<ApplicationEventResource, { kind: 'thread' }>): boolean {
    const entry = this.subscriptions.get(resourceKey(resource))
    if (entry == null || entry.refs.size === 0 || entry.suspended) {
      return false
    }
    return this.connection.send({ type: 'refresh', resource })
  }

  /** Request a subscribed ChatSpace invalidation hint; the feature rereads its HTTP source. */
  requestChatSpaceRefresh(resource: ApplicationEventChatSpaceResource): boolean {
    const entry = this.subscriptions.get(resourceKey(resource))
    if (entry == null || entry.refs.size === 0 || entry.suspended) {
      return false
    }
    return this.connection.send({ type: 'refresh', resource })
  }

  /** 请求已订阅执行树资源的强制权威快照；不增减本地或 wire refcount。 */
  requestResourceRefresh(resource: Extract<ApplicationEventResource, { kind: 'thread-tree' }>): boolean {
    const entry = this.subscriptions.get(resourceKey(resource))
    if (entry == null || entry.refs.size === 0) {
      return false
    }
    if (entry.subscribedCursor == null) {
      return this.sendSubscribe(entry)
    }
    return this.connection.send({ type: 'refresh', resource })
  }

  /** Start one new baseline without a stale cursor; preserve the local subscribers. */
  restartResource(resource: Extract<ApplicationEventResource, { kind: 'chat-space-tree' }>): void {
    const entry = this.subscriptions.get(resourceKey(resource))
    if (entry == null || entry.recoveringTree) return
    entry.recoveringTree = true
    this.connection.send({ type: 'unsubscribe', resource })
    this.sendSubscribe(entry)
  }

  /** Request a scoped file grant for one upload or read operation. */
  async requestFileGrant(intent: FileGrantIntent, signal?: AbortSignal): Promise<DaemonTarget> {
    validateFileGrantIntent(intent)
    if (this.connectionIdentity == null || this.connection.getStatus() !== 'ready') {
      throw new Error('application event connection is not ready')
    }
    signal?.throwIfAborted()
    const requestId = createUuid()
    const publicKey = tabPublicKey()
    signal?.throwIfAborted()
    return new Promise<DaemonTarget>((resolve, reject) => {
      const pending: PendingFileGrant = {
        environmentId: intent.mode === 'upload' ? intent.environmentId : undefined,
        resolve, reject, signal,
        timer: setTimeout(() => this.finishFileGrant(requestId, new Error('file grant request timed out')), FILE_GRANT_TIMEOUT_MS),
      }
      if (signal != null) {
        pending.onAbort = () => this.finishFileGrant(requestId, asError(signal.reason))
        signal.addEventListener('abort', pending.onAbort, { once: true })
      }
      this.pendingFileGrants.set(requestId, pending)
      if (!this.connection.send({ ...intent, type: 'file-grant', requestId, publicKey })) {
        this.finishFileGrant(requestId, new Error('application event connection is not open'))
      }
    })
  }

  /** Keep an identical file grant alive for the lifetime of a transfer. */
  maintainFileGrant(intent: FileGrantIntent, signal?: AbortSignal): () => void {
    validateFileGrantIntent(intent)
    signal?.throwIfAborted()
    let stopped = false
    let renewing = false
    let wasReady = this.getConnectionState().status === 'ready'
    const renew = () => {
      if (stopped || renewing || signal?.aborted) return
      if (this.getConnectionState().status !== 'ready') return
      renewing = true
      void this.requestFileGrant(intent, signal).then(
        () => { renewing = false },
        error => { renewing = false; console.error('file grant renewal failed', error) },
      )
    }
    const timer = setInterval(renew, FILE_GRANT_RENEWAL_MS)
    const unsubscribe = this.subscribeConnectionState(state => {
      const ready = state.status === 'ready'
      if (ready && !wasReady) void Promise.resolve().then(renew)
      wasReady = ready
    })
    const cleanup = () => {
      if (stopped) return
      stopped = true
      clearInterval(timer)
      unsubscribe()
      signal?.removeEventListener('abort', cleanup)
    }
    signal?.addEventListener('abort', cleanup, { once: true })
    return cleanup
  }

  /** Open a relay carrier stream on the physical application-event Mux connection. */
  openRelayStream(params: Uint8Array, signal?: AbortSignal): Promise<MuxStream> {
    if (this.getConnectionState().status !== 'ready') {
      return Promise.reject(new Error('application event connection is not ready'))
    }
    return this.connection.openRelayStream(params, signal)
  }

  /** Exchange one browser-offered SDP with the target Daemon. */
  async exchangeP2pOffer(
    target: DaemonTarget,
    offer: string,
    signal?: AbortSignal,
  ): Promise<string> {
    if (!isCanonicalUuid(target.environmentId) || !isCanonicalUuid(target.daemonInstanceId) || !isValidPublicKey(target.daemonPublicKey)) {
      throw new TypeError('invalid P2P target')
    }
    if (!isValidSdp(offer)) throw new TypeError('invalid P2P offer')
    if (this.connectionIdentity == null || this.connection.getStatus() !== 'ready') {
      throw new Error('application event connection is not ready')
    }
    signal?.throwIfAborted()
    const signalId = createUuid()
    const publicKey = tabPublicKey()
    signal?.throwIfAborted()
    return new Promise<string>((resolve, reject) => {
      const pending: PendingP2p = {
        resolve, reject, signal,
        timer: setTimeout(() => this.finishP2p(signalId, new Error('P2P signal request timed out')), P2P_SIGNAL_TIMEOUT_MS),
      }
      if (signal != null) {
        pending.onAbort = () => this.finishP2p(signalId, asError(signal.reason))
        signal.addEventListener('abort', pending.onAbort, { once: true })
      }
      this.pendingP2p.set(signalId, pending)
      if (!this.connection.send({
        type: 'p2p-offer', signalId, environmentId: target.environmentId,
        daemonInstanceId: target.daemonInstanceId, publicKey, offer,
      })) this.finishP2p(signalId, new Error('application event connection is not open'))
    })
  }

  /**
   * 为当前物理连接分配单调递增的 {@code revision}，发送完整 IDE 使用列表并等待服务端
   * {@code ide-use-accepted}。
   *
   * <p>Promise 只在匹配该 revision 的 ack 到达时 resolve；未连接/未收到 connected、连接关闭、
   * 服务端拒绝或同步发送失败都会 reject。断线或重连后在新连接重新从 1 分配 revision，绝不自动重放旧调用。
   */
  registerUsage(usage: ApplicationEventIdeUseRequest): Promise<ApplicationEventIdeUseAck> {
    let normalized: ApplicationEventIdeUseRequest
    try {
      normalized = normalizeUsageRequest(usage)
    } catch (error) {
      return Promise.reject(asError(error))
    }
    if (this.connectionIdentity == null || this.connection.getStatus() !== 'ready') {
      return Promise.reject(new Error('application event connection is not ready'))
    }
    if (
      this.acceptedBrowserSessionId != null
      && this.acceptedBrowserSessionId !== normalized.browserSessionId
    ) {
      return Promise.reject(new Error('browserSessionId is fixed for this connection'))
    }
    if (this.usageRevision >= MAX_SIGNED_LONG) {
      return Promise.reject(new Error('ide-use revision exceeds signed 64-bit range'))
    }
    const nextRevision = this.usageRevision + 1n
    const revision = nextRevision.toString()
    this.usageRevision = nextRevision
    const requestWithoutKey = {
      browserSessionId: normalized.browserSessionId,
      revision,
      views: normalized.views,
    }

    let resolve!: (ack: ApplicationEventIdeUseAck) => void
    let reject!: (error: Error) => void
    const promise = new Promise<ApplicationEventIdeUseAck>((resolvePromise, rejectPromise) => {
      resolve = resolvePromise
      reject = rejectPromise
    })
    const pending: PendingUsage = {
      request: requestWithoutKey,
      resolve,
      reject,
    }
    this.pendingUsages.set(revision, pending)
    const request = { ...requestWithoutKey, publicKey: tabPublicKey() }
    pending.request = request
    if (!this.sendUsage(request)) {
      this.pendingUsages.delete(revision)
      pending.reject(new Error('application event connection is not open'))
    }
    return promise
  }

  private sendUsage(usage: ApplicationEventIdeUse): boolean {
    return this.connection.send({
      type: 'ide-use',
      browserSessionId: usage.browserSessionId,
      revision: usage.revision,
      views: usage.views,
      publicKey: usage.publicKey,
    })
  }

  private handleOpen(): void {
    this.clearSubscribedCursors()
    this.setConnectionIdentity(null)
    this.acceptedBrowserSessionId = null
    this.usageRevision = 0n
    this.rejectPendingUsages('application event connection reopened')
    this.rejectPendingFileGrants('application event connection reopened')
    this.rejectPendingP2p('application event connection reopened')
    this.resubscribeAll()
  }

  private handleClose(): void {
    this.clearSubscribedCursors()
    this.threadResubscribeAttempts.clear()
    this.setConnectionIdentity(null)
    this.acceptedBrowserSessionId = null
    this.usageRevision = 0n
    this.rejectPendingUsages('application event connection closed')
    this.rejectPendingFileGrants('application event connection closed')
    this.rejectPendingP2p('application event connection closed')
  }

  private clearSubscribedCursors(): void {
    for (const entry of this.subscriptions.values()) {
      entry.subscribedCursor = null
      if (entry.resource.kind === 'thread-tree') entry.recoveringTree = false
    }
  }

  private resubscribeAll(): void {
    for (const entry of this.subscriptions.values()) {
      if (!entry.suspended) {
        this.sendSubscribe(entry)
      }
    }
  }

  private sendSubscribe(entry: SubscriptionEntry): boolean {
    entry.subscribedCursor = null
    const candidates = [...entry.refs.keys()]
    const afterEntryId = entry.resource.kind === 'thread'
      ? candidates.map((listener) => listener.getAfterEntryId?.()).find(Boolean)
      : undefined
    const afterTreeVersion = entry.resource.kind === 'chat-space-tree' && !entry.recoveringTree
      ? candidates.map((listener) => listener.getAfterTreeVersion?.()).find(Boolean)
      : undefined
    const validTreeVersion = afterTreeVersion != null && /^(0|[1-9][0-9]*)$/.test(afterTreeVersion)
      ? afterTreeVersion : undefined
    return this.connection.send({
      type: 'subscribe',
      resource: entry.resource,
      ...(afterEntryId == null ? {} : { afterEntryId }),
      ...(validTreeVersion == null ? {} : { afterTreeVersion: validTreeVersion }),
      ...(entry.resource.kind !== 'thread-tree' || entry.threadTree == null ? {} : { afterTreeCursor: entry.threadTree.cursor }),
    })
  }

  private dispatch(message: ApplicationEventServerMessage): void {
    if (message.type === 'connected') {
      this.setConnectionIdentity({
        eventNodeId: message.eventNodeId,
        connectionId: message.connectionId,
        heartbeatIntervalMillis: message.heartbeatIntervalMillis,
      })
      return
    }
    if (message.type === 'file-grant-result') {
      const pending = this.pendingFileGrants.get(message.requestId)
      if (pending == null) return
      if (message.status !== undefined) {
        this.finishFileGrant(message.requestId, new FileGrantError(message.status))
        return
      }
      if (pending.environmentId !== undefined && message.grant.environmentId !== pending.environmentId) {
        this.finishFileGrant(message.requestId, new Error('file grant target did not match the request'))
        return
      }
      this.finishFileGrant(message.requestId, undefined, message.grant)
      return
    }
    if (message.type === 'p2p-answer') {
      const pending = this.pendingP2p.get(message.signalId)
      if (pending == null) return
      if (message.failure !== undefined) this.finishP2p(message.signalId, new Error(`P2P negotiation failed: ${message.failure}`))
      else this.finishP2p(message.signalId, undefined, message.answer)
      return
    }
    if (message.type === 'ide-use-accepted') {
      const pending = this.pendingUsages.get(message.revision)
      if (pending != null) {
        this.pendingUsages.delete(message.revision)
        if (!intentsMatchPendingViews(pending.request.views, message.intents, message.revision)) {
          pending.reject(new Error('ide-use-accepted intents do not match pending views'))
          return
        }
        this.acceptedBrowserSessionId = pending.request.browserSessionId
        pending.resolve({
          revision: message.revision,
          intents: message.intents,
          acceptedAt: performance.now(),
        })
      }
      return
    }
    if (message.type === 'heartbeat') {
      return
    }
    if (message.type === 'error') {
      if (message.resource == null) {
        // ide-use 拒绝只有连接级 error；关联的未确认调用一律失败，由调用方决定新 revision。
        this.rejectPendingUsages(`${message.code}: ${message.message}`)
        return
      }
      const entry = this.subscriptions.get(resourceKey(message.resource))
      if (entry == null || entry.suspended) {
        return
      }
      if (message.resource.kind === 'thread-tree') entry.recoveringTree = false
      if (message.code === 'SUBSCRIBE_FAILED' || message.code === 'RESOURCE_NOT_SUBSCRIBED' || message.code === 'RESOURCE_NOT_FOUND') {
        entry.subscribedCursor = null
      }
      this.notifyListeners(entry, (listener) => {
        listener.onError?.(message.code, message.message)
      })
      return
    }
    const entry = this.subscriptions.get(resourceKey(message.resource))
    if (entry == null || entry.suspended) {
      return
    }
    if (message.type === 'subscribed') {
      entry.subscribedCursor = message.cursor
    } else if (
      message.type === 'event'
      && 'cursor' in message
      && message.cursor !== undefined
      && entry.subscribedCursor !== null
    ) {
      entry.subscribedCursor = message.cursor
    }
    if (message.type === 'resync' && message.resource.kind === 'thread-tree') {
      if (!entry.recoveringTree) entry.recoveringTree = this.requestResourceRefresh(message.resource)
      return
    }
    if (message.type === 'snapshot-ref') {
      entry.threadTree = undefined
      entry.recoveringTree = false
    }
    if (message.type === 'event' && message.resource.kind === 'chat-space-tree' && message.name === 'snapshot') {
      entry.recoveringTree = false
    }
    // The pane consumes local projections; only the shared event transport sees wire deltas.
    if (message.type === 'event' && message.resource.kind === 'thread-tree' && 'nodes' in message.data
      && 'cursor' in message && (message.name === 'snapshot' || message.name === 'delta')) {
      if (message.name === 'snapshot') {
        entry.threadTree = { nodes: message.data.nodes, cursor: message.cursor }
        entry.recoveringTree = false
      } else if ('removedThreadIds' in message.data) {
        const base = entry.threadTree
        if (base == null || base.cursor !== message.data.fromCursor) {
          if (!entry.recoveringTree) {
            entry.recoveringTree = this.requestResourceRefresh(message.resource)
          }
          return
        }
        const nodes = new Map(base.nodes.map(node => [node.threadId, node]))
        for (const id of message.data.removedThreadIds) nodes.delete(id)
        for (const node of message.data.nodes) nodes.set(node.threadId, node)
        entry.threadTree = { nodes: [...nodes.values()], cursor: message.cursor }
      }
      const tree = entry.threadTree
      if (tree != null) this.notifyListeners(entry, listener => listener.onEvent?.('snapshot', { nodes: tree.nodes }, tree.cursor))
      return
    }
    this.notifyListeners(entry, (listener) => {
      if (message.type === 'subscribed') {
        listener.onSubscribed?.(message.cursor)
      } else if (message.type === 'event') {
        listener.onEvent?.(message.name, message.data, 'cursor' in message ? message.cursor : undefined)
      } else if (message.type === 'snapshot-ref') {
        listener.onSnapshotRef?.(message)
      } else {
        listener.onResync?.()
      }
    })
  }

  private setConnectionIdentity(identity: ApplicationEventConnectionIdentity | null): void {
    if (
      this.connectionIdentity?.eventNodeId === identity?.eventNodeId
      && this.connectionIdentity?.connectionId === identity?.connectionId
    ) {
      return
    }
    this.connectionIdentity = identity
    for (const listener of [...this.identityListeners]) {
      try {
        listener(identity)
      } catch (error) {
        console.error('application event identity listener failed', error)
      }
    }
  }

  private finishFileGrant(requestId: string, error?: Error, target?: DaemonTarget): void {
    const pending = this.pendingFileGrants.get(requestId)
    if (pending == null) return
    clearTimeout(pending.timer)
    if (pending.signal != null && pending.onAbort != null) pending.signal.removeEventListener('abort', pending.onAbort)
    this.pendingFileGrants.delete(requestId)
    if (error != null) pending.reject(error)
    else if (target != null) pending.resolve(target)
    else pending.reject(new Error('file grant result is missing target'))
  }

  private rejectPendingFileGrants(message: string): void {
    for (const requestId of this.pendingFileGrants.keys()) this.finishFileGrant(requestId, new Error(message))
  }

  private finishP2p(signalId: string, error?: Error, answer?: string): void {
    const pending = this.pendingP2p.get(signalId)
    if (pending == null) return
    clearTimeout(pending.timer)
    if (pending.signal != null && pending.onAbort != null) pending.signal.removeEventListener('abort', pending.onAbort)
    this.pendingP2p.delete(signalId)
    if (error != null) pending.reject(error)
    else if (answer != null) pending.resolve(answer)
    else pending.reject(new Error('P2P answer is missing'))
  }

  private rejectPendingP2p(message: string): void {
    for (const signalId of this.pendingP2p.keys()) this.finishP2p(signalId, new Error(message))
  }

  private rejectPendingUsages(message: string): void {
    if (this.pendingUsages.size === 0) {
      return
    }
    const pending = [...this.pendingUsages.values()]
    this.pendingUsages.clear()
    for (const usage of pending) {
      usage.reject(new Error(message))
    }
  }

  /** 快照迭代；单个 listener 抛错只隔离该消费者，不阻断同资源其他 listener。 */
  private notifyListeners(
    entry: SubscriptionEntry,
    notify: (listener: ApplicationEventListener) => void,
  ): void {
    for (const listener of [...entry.refs.keys()]) {
      this.notifyListener(listener, notify)
    }
  }

  private notifyListener(
    listener: ApplicationEventListener,
    notify: (listener: ApplicationEventListener) => void,
  ): void {
    try {
      notify(listener)
    } catch (error) {
      console.error('application event listener failed', error)
    }
  }
}

function validateFileGrantIntent(intent: FileGrantIntent): void {
  const validCommon = isRecord(intent) && isCanonicalUuid(intent.chatSpaceId)
  const valid = validCommon && (intent.mode === 'read'
    ? hasExactKeys(intent, ['mode', 'chatSpaceId', 'operationId', 'receiptId']) && isCanonicalUuid(intent.operationId) && isCanonicalUuid(intent.receiptId)
    : intent.mode === 'upload' && isCanonicalUuid(intent.environmentId)
      && isCanonicalUuid(intent.operationId) && typeof intent.cwd === 'string' && intent.cwd.length > 0
      && intent.cwd.trim() === intent.cwd
      && ((hasExactKeys(intent, ['mode', 'chatSpaceId', 'environmentId', 'cwd', 'operationId', 'sessionId']) && isCanonicalUuid(intent.sessionId))
        || (hasExactKeys(intent, ['mode', 'chatSpaceId', 'environmentId', 'cwd', 'operationId', 'createKey']) && isCanonicalUuid(intent.createKey))))
  if (!valid) throw new FileGrantError('INVALID_METADATA')
}

function isValidPublicKey(value: unknown): value is string {
  return typeof value === 'string' && /^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$/.test(value)
}

function isValidSdp(value: unknown): value is string {
  return typeof value === 'string' && value.length > 0 && new TextEncoder().encode(value).byteLength <= 16_384
}

function resourceKey(resource: ApplicationEventResource): string {
  return 'id' in resource ? `${resource.kind}:${resource.id}` : resource.kind
}

/** 校验并规范化 ide-use 提交：固定排序保证集合内容与顺序无关，revision 由管理器按连接分配。 */
function normalizeUsageRequest(usage: ApplicationEventIdeUseRequest): ApplicationEventIdeUseRequest {
  if (!isCanonicalUuid(usage.browserSessionId)) {
    throw new Error('browserSessionId must be a canonical UUID')
  }
  if (!Array.isArray(usage.views) || usage.views.length > MAX_IDE_USE_VIEWS) {
    throw new Error('views must be an array of at most 64 entries')
  }
  const viewIds = new Set<string>()
  const views = usage.views.map((view) => normalizeView(view, viewIds))
  views.sort(
    (left, right) =>
      left.environmentId.localeCompare(right.environmentId)
      || left.viewId.localeCompare(right.viewId),
  )
  return { browserSessionId: usage.browserSessionId, views }
}

function normalizeView(
  view: ApplicationEventIdeUseView,
  viewIds: Set<string>,
): ApplicationEventIdeUseView {
  if (!isRecord(view)) {
    throw new Error('view must be an object')
  }
  if (!isCanonicalUuid(view.environmentId)) {
    throw new Error('view.environmentId must be a canonical UUID')
  }
  if (!isCanonicalUuid(view.viewId)) {
    throw new Error('view.viewId must be a canonical UUID')
  }
  if (!isCanonicalUuid(view.claimId)) {
    throw new Error('view.claimId must be a canonical UUID')
  }
  if (viewIds.has(view.viewId)) {
    throw new Error('views must not repeat a viewId')
  }
  viewIds.add(view.viewId)
  if ('bindingEpoch' in view && view.bindingEpoch !== undefined) {
    if (!hasExactKeys(view, ['environmentId', 'viewId', 'claimId', 'bindingEpoch'])) {
      throw new Error('bound view must not carry pending fields')
    }
    if (parseRevision(view.bindingEpoch) == null) {
      throw new Error('bindingEpoch must be a canonical positive decimal within signed 64-bit range')
    }
    return {
      environmentId: view.environmentId,
      viewId: view.viewId,
      claimId: view.claimId,
      bindingEpoch: view.bindingEpoch,
    }
  }
  if (!('action' in view)) {
    throw new Error('pending view must specify action')
  }
  switch (view.action) {
    case 'create': {
      const keys = Object.keys(view)
      if (!keys.every((key) =>
        key === 'environmentId'
        || key === 'viewId'
        || key === 'claimId'
        || key === 'action'
        || key === 'directory')) {
        throw new Error('create intent contains unexpected fields')
      }
      if (view.directory !== undefined && view.directory !== null && !isValidIdeDirectory(view.directory)) {
        throw new Error('create intent directory is invalid')
      }
      return {
        environmentId: view.environmentId,
        viewId: view.viewId,
        claimId: view.claimId,
        action: 'create',
        ...(view.directory == null ? {} : { directory: view.directory }),
      }
    }
    case 'resume': {
      if (!hasExactKeys(view, [
        'environmentId',
        'viewId',
        'claimId',
        'action',
        'expectedDaemonInstanceId',
        'expectedBindingEpoch',
      ])) {
        throw new Error('resume intent fields are invalid')
      }
      if (!isCanonicalUuid(view.expectedDaemonInstanceId)) {
        throw new Error('resume expectedDaemonInstanceId must be a canonical UUID')
      }
      if (parseRevision(view.expectedBindingEpoch) == null) {
        throw new Error('resume expectedBindingEpoch must be a canonical positive decimal')
      }
      return {
        environmentId: view.environmentId,
        viewId: view.viewId,
        claimId: view.claimId,
        action: 'resume',
        expectedDaemonInstanceId: view.expectedDaemonInstanceId,
        expectedBindingEpoch: view.expectedBindingEpoch,
      }
    }
    case 'recover': {
      const keys = Object.keys(view)
      if (!keys.every((key) =>
        key === 'environmentId'
        || key === 'viewId'
        || key === 'claimId'
        || key === 'action'
        || key === 'originalClaimId'
        || key === 'originalEventNodeId'
        || key === 'originalConnectionId'
        || key === 'expectedDaemonInstanceId'
        || key === 'expectedBindingEpoch')) {
        throw new Error('recover intent contains unexpected fields')
      }
      if (
        !isCanonicalUuid(view.originalClaimId)
        || !isCanonicalUuid(view.originalEventNodeId)
        || !isCanonicalUuid(view.originalConnectionId)
      ) {
        throw new Error('recover intent original identity must be canonical UUIDs')
      }
      const { expectedDaemonInstanceId, expectedBindingEpoch } = view
      if (expectedBindingEpoch !== undefined && expectedDaemonInstanceId === undefined) {
        throw new Error('recover expectedBindingEpoch requires expectedDaemonInstanceId')
      }
      if (expectedDaemonInstanceId !== undefined && !isCanonicalUuid(expectedDaemonInstanceId)) {
        throw new Error('recover expectedDaemonInstanceId must be a canonical UUID')
      }
      if (expectedBindingEpoch !== undefined && parseRevision(expectedBindingEpoch) == null) {
        throw new Error('recover expectedBindingEpoch must be a canonical positive decimal')
      }
      const recover = {
        environmentId: view.environmentId,
        viewId: view.viewId,
        claimId: view.claimId,
        action: 'recover' as const,
        originalClaimId: view.originalClaimId,
        originalEventNodeId: view.originalEventNodeId,
        originalConnectionId: view.originalConnectionId,
      }
      return expectedDaemonInstanceId === undefined ? recover : {
        ...recover,
        expectedDaemonInstanceId,
        ...(expectedBindingEpoch === undefined ? {} : { expectedBindingEpoch }),
      }
    }
    default:
      throw new Error('pending view action is unsupported')
  }
}

function comparePositiveDecimals(left: string, right: string): number {
  if (left.length !== right.length) {
    return left.length < right.length ? -1 : 1
  }
  return left < right ? -1 : left > right ? 1 : 0
}

function intentsMatchPendingViews(
  views: readonly ApplicationEventIdeUseView[],
  intents: readonly ApplicationEventIdeUseIntentRevision[],
  ackRevision: ApplicationEventRevision,
): boolean {
  const pendingViews = views.filter(
    (view): view is Extract<ApplicationEventIdeUseView, { action: string }> => 'action' in view,
  )
  if (intents.length !== pendingViews.length) {
    return false
  }
  const byView = new Map(intents.map((intent) => [intent.viewId, intent]))
  for (const view of pendingViews) {
    const matched = byView.get(view.viewId)
    if (
      matched == null
      || matched.claimId !== view.claimId
      || comparePositiveDecimals(matched.intentRevision, ackRevision) > 0
    ) {
      return false
    }
  }
  return true
}

function parseRevision(value: unknown): ApplicationEventRevision | null {
  if (typeof value !== 'string' || value.length > MAX_SIGNED_LONG_DECIMAL.length
    || !CANONICAL_POSITIVE_DECIMAL.test(value)
    || (value.length === MAX_SIGNED_LONG_DECIMAL.length && value > MAX_SIGNED_LONG_DECIMAL)) {
    return null
  }
  return value
}

function asError(error: unknown): Error {
  return error instanceof Error ? error : new Error(String(error))
}
