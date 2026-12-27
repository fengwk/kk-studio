import type { MuxStream } from '@/platform/mux'
import { tabPublicKey } from '@/platform/mux/relay'
import type { DaemonTarget } from '@/platform/mux/daemon-connections'

import {
  ApplicationEventConnection,
  type ApplicationEventConnectionState,
} from '@/platform/app-events/connection'
import type { ApplicationEventChannelFactory } from '@/platform/app-events/channel'
import type {
  ApplicationEventConnectionIdentity,
  ApplicationEventResource,
  ApplicationEventServerMessage,
  FileGrantIntent,
} from '@/platform/app-events/protocol'
import {
  FILE_GRANT_RENEWAL_MS,
  FILE_GRANT_TIMEOUT_MS,
  FileGrantError,
  IdeUsageLifecycle,
  P2P_SIGNAL_TIMEOUT_MS,
  PendingRequestLifecycle,
  validateFileGrantIntent,
  validateP2pOffer,
  type ApplicationEventIdeUseAck,
  type ApplicationEventIdeUseRequest,
  type FileGrantRequestContext,
} from '@/platform/app-events/request-lifecycle'
import { SubscriptionRegistry, type ApplicationEventListener } from '@/platform/app-events/subscriptions'
import { createUuid } from '@/shared/lib/uuid'

export { FileGrantError } from '@/platform/app-events/request-lifecycle'
export type {
  ApplicationEventIdeUseAck,
  ApplicationEventIdeUseRequest,
} from '@/platform/app-events/request-lifecycle'
export type { FileGrantIntent } from '@/platform/app-events/protocol'

interface ApplicationEventManagerOptions {
  url: string
  /** 测试注入；生产使用浏览器 Mux 事件通道。 */
  channelFactory?: ApplicationEventChannelFactory
}

/**
 * 应用事件订阅与请求门面：持有唯一单调连接代次和 ApplicationEventConnection 生命周期。
 * - 订阅引用计数、暂停/恢复与回调隔离由 SubscriptionRegistry 负责；树恢复转换在 tree-recovery；
 * - file-grant / p2p / ide-use 的超时、AbortSignal 取消与回收由 PendingRequestLifecycle / IdeUsageLifecycle 负责；
 * - 物理连接 open/close 推进连接代次并一次性作废上一代次在途请求与游标，断线后绝不重放 ide-use。
 */
export class ApplicationEventManager {
  private readonly connection: ApplicationEventConnection
  private readonly subscriptions: SubscriptionRegistry
  private readonly identityListeners = new Set<
    (identity: ApplicationEventConnectionIdentity | null) => void
  >()
  private readonly fileGrants = new PendingRequestLifecycle<FileGrantRequestContext, DaemonTarget>()
  private readonly p2pSignals = new PendingRequestLifecycle<undefined, string>()
  private readonly ideUsage: IdeUsageLifecycle
  private connectionIdentity: ApplicationEventConnectionIdentity | null = null
  private connectionGeneration = 0

  constructor(options: ApplicationEventManagerOptions) {
    this.connection = new ApplicationEventConnection({
      url: options.url,
      channelFactory: options.channelFactory,
      onOpen: () => this.handleOpen(),
      onMessage: (message) => this.handleServerMessage(message),
      onClose: () => this.handleClose(),
    })
    this.subscriptions = new SubscriptionRegistry(
      (message) => this.connection.send(message),
      () => this.connectionIdentity != null,
    )
    this.ideUsage = new IdeUsageLifecycle(() => this.connectionIdentity != null)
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
    return this.subscriptions.subscribe(resource, listener)
  }

  /** 暂停已订阅 Thread 的 wire 订阅，同时保留本地 listener/refcount。 */
  suspendThread(resource: Extract<ApplicationEventResource, { kind: 'thread' }>): boolean {
    return this.subscriptions.suspendThread(resource)
  }

  /** 恢复暂停的 Thread wire 订阅，afterEntryId 从当前 listener 缓存读取。 */
  resumeThread(resource: Extract<ApplicationEventResource, { kind: 'thread' }>): boolean {
    return this.subscriptions.resumeThread(resource)
  }

  /** 补发丢失的 Thread wire 订阅；自动尝试每个资源每条连接仅一次。 */
  retryThreadSubscription(
    resource: Extract<ApplicationEventResource, { kind: 'thread' }>,
    explicit: boolean,
  ): void {
    this.subscriptions.retryThreadSubscription(resource, explicit)
  }

  /** 请求已订阅 Thread 的强制权威快照；不增减本地或 wire refcount。 */
  requestThreadRefresh(resource: Extract<ApplicationEventResource, { kind: 'thread' }>): boolean {
    return this.subscriptions.requestThreadRefresh(resource)
  }

  /** 请求已订阅执行树资源的强制权威快照；不增减本地或 wire refcount。 */
  requestResourceRefresh(resource: Extract<ApplicationEventResource, { kind: 'thread-tree' }>): boolean {
    return this.subscriptions.requestResourceRefresh(resource)
  }

  /** Start one new baseline without a stale cursor; preserve the local subscribers. */
  restartResource(resource: Extract<ApplicationEventResource, { kind: 'chat-space-tree' }>): void {
    this.subscriptions.restartResource(resource)
  }

  /** Request a scoped file grant for one upload or read operation. */
  async requestFileGrant(intent: FileGrantIntent, signal?: AbortSignal): Promise<DaemonTarget> {
    validateFileGrantIntent(intent)
    if (this.connectionIdentity == null) {
      throw new Error('application event connection is not ready')
    }
    signal?.throwIfAborted()
    const requestId = createUuid()
    const publicKey = tabPublicKey()
    signal?.throwIfAborted()
    return this.fileGrants.start(requestId, {
      generation: this.connectionGeneration,
      context: { environmentId: intent.mode === 'upload' ? intent.environmentId : undefined },
      signal,
      timeoutMs: FILE_GRANT_TIMEOUT_MS,
      timeoutMessage: 'file grant request timed out',
      sendFailureMessage: 'application event connection is not open',
      send: () => this.connection.send({ ...intent, type: 'file-grant', requestId, publicKey }),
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
    validateP2pOffer(target, offer)
    if (this.connectionIdentity == null) {
      throw new Error('application event connection is not ready')
    }
    signal?.throwIfAborted()
    const signalId = createUuid()
    const publicKey = tabPublicKey()
    signal?.throwIfAborted()
    return this.p2pSignals.start(signalId, {
      generation: this.connectionGeneration,
      context: undefined,
      signal,
      timeoutMs: P2P_SIGNAL_TIMEOUT_MS,
      timeoutMessage: 'P2P signal request timed out',
      sendFailureMessage: 'application event connection is not open',
      send: () => this.connection.send({
        type: 'p2p-offer',
        signalId,
        environmentId: target.environmentId,
        daemonInstanceId: target.daemonInstanceId,
        publicKey,
        offer,
      }),
    })
  }

  /**
   * 为当前物理连接分配单调递增的 {@code revision}，发送完整 IDE 使用列表并等待服务端
   * {@code ide-use-accepted}。断线、协议错误或服务端拒绝或超时都会 reject，绝不自动重放。
   */
  registerUsage(usage: ApplicationEventIdeUseRequest): Promise<ApplicationEventIdeUseAck> {
    return this.ideUsage.register(usage, this.connectionGeneration, (message) => this.connection.send(message))
  }

  private handleOpen(): void {
    this.rolloverConnectionGeneration('application event connection reopened')
    this.subscriptions.resetConnection(true)
  }

  private handleClose(): void {
    this.rolloverConnectionGeneration('application event connection closed')
    this.subscriptions.resetConnection(false)
  }

  /** 唯一连接代次推进：清空身份并一次性回收上一代次全部未完成请求与 ide-use 连接内状态。 */
  private rolloverConnectionGeneration(reason: string): void {
    this.connectionGeneration += 1
    this.setConnectionIdentity(null)
    this.ideUsage.resetGeneration(reason)
    this.fileGrants.rejectAll(new Error(reason))
    this.p2pSignals.rejectAll(new Error(reason))
  }

  private handleServerMessage(message: ApplicationEventServerMessage): void {
    if (message.type === 'connected') {
      this.setConnectionIdentity({
        eventNodeId: message.eventNodeId,
        connectionId: message.connectionId,
        heartbeatIntervalMillis: message.heartbeatIntervalMillis,
      })
      return
    }
    if (message.type === 'file-grant-result') {
      const { requestId } = message
      const failure = message.status !== undefined ? new FileGrantError(message.status) : undefined
      const grant = message.status === undefined ? message.grant : undefined
      this.fileGrants.complete(requestId, this.connectionGeneration, (context) => {
        if (failure != null) return failure
        if (grant == null) return new Error('file grant result is missing target')
        if (context.environmentId !== undefined && grant.environmentId !== context.environmentId) {
          return new Error('file grant target did not match the request')
        }
        return grant
      })
      return
    }
    if (message.type === 'p2p-answer') {
      const failure = message.failure !== undefined
        ? new Error(`P2P negotiation failed: ${message.failure}`)
        : undefined
      const answer = message.answer
      this.p2pSignals.complete(message.signalId, this.connectionGeneration, () =>
        failure ?? answer ?? new Error('P2P answer is missing'))
      return
    }
    if (message.type === 'ide-use-accepted') {
      this.ideUsage.accept(message, this.connectionGeneration)
      return
    }
    if (message.type === 'heartbeat') {
      return
    }
    if (message.type === 'error' && message.resource == null) {
      // ide-use 拒绝只有连接级 error；关联的未确认调用一律失败，由调用方决定新 revision。
      this.ideUsage.rejectPending(`${message.code}: ${message.message}`)
      return
    }
    this.subscriptions.handleMessage(message)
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
}
