import { createUuid } from '@/shared/lib/uuid'
import type {
  ApplicationEventClientMessage,
  ApplicationEventName,
  ApplicationEventResource,
  ApplicationEventServerMessage,
  SnapshotRefMessage,
} from '@/platform/app-events/protocol'
import {
  createTreeRecoveryState,
  reduceTreeMessage,
  resetTreeRecoveryOnConnect,
  type TreeRecoveryState,
} from '@/platform/app-events/tree-recovery'

import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'

export interface ApplicationEventListener {
  /** Thread subscribe/reconnect 用当前缓存的真实 Entry head 续接。 */
  getAfterEntryId?: () => string | undefined
  /** Invalidates in-flight directory work on restart or disconnect. */
  onSubscriptionReset?: () => void
  /** wire 订阅建立（首次与每次重连后都会触发）；cursor 是资源当前游标。 */
  onSubscribed?: (cursor: string) => void
  onDirectorySubscribed?: () => void
  /** 资源事件：thread 为 snapshot/realtime，其他通知资源为 changed。 */
  onEvent?: (name: ApplicationEventName, data: unknown, cursor: string | undefined) => void
  /** 服务端要求整体替换为全量快照。 */
  onResync?: () => void
  /** 快照超出单帧预算；完整消息原样转发（Thread 分支带顶层 version）。 */
  onSnapshotRef?: (message: SnapshotRefMessage) => void
  /** 服务端报告该资源订阅/事件处理失败（含衔接后的 INVALID_EVENT_PAYLOAD）。 */
  onError?: (code: string, message: string) => void
}

type TreeResource = Extract<ApplicationEventResource, { kind: 'thread-tree' }>

interface SubscriptionEntry {
  resource: ApplicationEventResource
  suspended: boolean
  /** 当前连接已确认的订阅游标；未收到 subscribed、暂停或断线重订时为 null。 */
  subscribedCursor: string | null
  /** listener -> refcount：同一 listener 重复 subscribe 也计真实引用。 */
  refs: Map<ApplicationEventListener, number>
  tree: TreeRecoveryState
  directoryId?: string
  directoryAcknowledged?: boolean
}

function resourceKey(resource: ApplicationEventResource): string {
  return 'id' in resource ? `${resource.kind}:${resource.id}` : resource.kind
}

function isTreeResource(resource: ApplicationEventResource): resource is TreeResource {
  return resource.kind === 'thread-tree'
}

/**
 * 资源订阅登记表：集中管理 listener 引用计数、幂等取消、暂停/恢复、wire 订阅游标与树恢复状态。
 * 同一资源首 ref 发 subscribe、末 ref 发 unsubscribe；监听器回调异常逐个隔离，不影响同资源其他消费者。
 */
export class SubscriptionRegistry {
  private readonly entries = new Map<string, SubscriptionEntry>()
  private readonly threadResubscribeAttempts = new Set<string>()

  constructor(
    private readonly send: (message: ApplicationEventClientMessage) => boolean,
    private readonly isReady: () => boolean,
  ) {}

  subscribe(resource: ApplicationEventResource, listener: ApplicationEventListener): () => void {
    if ('id' in resource && !isCanonicalPositiveSigned64(resource.id)) {
      throw new Error('Invalid event subscription resource ID')
    }
    const key = resourceKey(resource)
    let entry = this.entries.get(key)
    if (entry == null) {
      entry = { resource, refs: new Map(), suspended: false, subscribedCursor: null, tree: createTreeRecoveryState() }
      this.entries.set(key, entry)
    }
    const previous = entry.refs.get(listener) ?? 0
    entry.refs.set(listener, previous + 1)
    if (previous === 0 && entry.refs.size === 1) {
      // 首 ref：listener 已登记，此时才发首 subscribe（wire 响应可同步到达）。
      this.sendSubscribe(entry)
    } else if (previous === 0 && entry.directoryAcknowledged) {
      this.notifyListener(listener, (target) => target.onDirectorySubscribed?.())
    } else if (previous === 0 && !entry.suspended && entry.subscribedCursor !== null) {
      const cursor = entry.subscribedCursor
      this.notifyListener(listener, (target) => target.onSubscribed?.(cursor))
      const projection = entry.tree.projection
      if (projection != null) {
        this.notifyListener(listener, (target) =>
          target.onEvent?.('snapshot', { nodes: projection.nodes }, projection.cursor))
      }
    }

    let released = false
    return () => {
      if (released) {
        return
      }
      released = true
      const current = this.entries.get(key)
      if (current == null) {
        return
      }
      const count = current.refs.get(listener)
      if (count == null) {
        return
      }
      if (count > 1) {
        current.refs.set(listener, count - 1)
        return
      }
      current.refs.delete(listener)
      if (current.refs.size === 0) {
        this.entries.delete(key)
        if (!current.suspended) {
          this.send({ type: 'unsubscribe', resource })
        }
      }
    }
  }

  suspendThread(resource: Extract<ApplicationEventResource, { kind: 'thread' }>): boolean {
    const entry = this.entries.get(resourceKey(resource))
    if (entry == null || entry.refs.size === 0 || entry.suspended) {
      return false
    }
    entry.suspended = true
    entry.subscribedCursor = null
    return this.send({ type: 'unsubscribe', resource })
  }

  resumeThread(resource: Extract<ApplicationEventResource, { kind: 'thread' }>): boolean {
    const entry = this.entries.get(resourceKey(resource))
    if (entry == null || entry.refs.size === 0 || !entry.suspended) {
      return false
    }
    entry.suspended = false
    this.sendSubscribe(entry)
    return true
  }

  retryThreadSubscription(
    resource: Extract<ApplicationEventResource, { kind: 'thread' }>,
    explicit: boolean,
  ): void {
    const entry = this.entries.get(resourceKey(resource))
    if (
      entry == null
      || entry.suspended
      || !this.isReady()
      || (!explicit && this.threadResubscribeAttempts.has(resource.id))
    ) {
      return
    }
    this.threadResubscribeAttempts.add(resource.id)
    this.sendSubscribe(entry)
  }

  requestThreadRefresh(resource: Extract<ApplicationEventResource, { kind: 'thread' }>): boolean {
    const entry = this.entries.get(resourceKey(resource))
    if (entry == null || entry.refs.size === 0 || entry.suspended) {
      return false
    }
    return this.send({ type: 'refresh', resource })
  }

  requestResourceRefresh(resource: Extract<ApplicationEventResource, { kind: 'thread-tree' }>): boolean {
    const entry = this.entries.get(resourceKey(resource))
    if (entry == null || entry.refs.size === 0) {
      return false
    }
    return this.requestEntryRefresh(entry)
  }

  restartResource(resource: Extract<ApplicationEventResource, { kind: 'chat-space-tree' }>): void {
    const entry = this.entries.get(resourceKey(resource))
    if (entry == null || !this.isReady()) {
      return
    }
    this.resetDirectory(entry)
    if (!this.send({ type: 'unsubscribe', resource }) || !this.sendSubscribe(entry)) {
      this.notifyListeners(entry, listener => listener.onError?.('TREE_SNAPSHOT_FAILED', 'Directory subscribe failed'))
    }
  }

  /** 连接代次切换：作废游标、在途树恢复与自动重订尝试；open 时立即重订全部未暂停资源。 */
  resetConnection(resubscribe: boolean): void {
    for (const entry of this.entries.values()) {
      entry.subscribedCursor = null
      if (entry.resource.kind === 'chat-space-tree') this.resetDirectory(entry)
      resetTreeRecoveryOnConnect(entry.tree)
      if (resubscribe && !entry.suspended) {
        this.sendSubscribe(entry)
      }
    }
    this.threadResubscribeAttempts.clear()
  }

  /** 分发资源级消息（error/subscribed/event/resync/snapshot-ref）；连接级消息由 manager 处理。 */
  handleMessage(message: ApplicationEventServerMessage): void {
    if (!('resource' in message) || message.resource == null) {
      return
    }
    const entry = this.entries.get(resourceKey(message.resource))
    if (entry == null || entry.suspended) {
      return
    }

    if ('subscriptionId' in message) {
      if (message.subscriptionId !== entry.directoryId) return
      if (message.type === 'subscribed') {
        entry.directoryAcknowledged = true
        this.notifyListeners(entry, listener => listener.onDirectorySubscribed?.())
      } else if (message.type === 'resync') {
        this.resetDirectory(entry)
        this.notifyListeners(entry, listener => listener.onResync?.())
      } else if (message.type === 'error') {
        this.resetDirectory(entry)
        this.notifyListeners(entry, listener => listener.onError?.(message.code, message.message))
      } else if (entry.directoryAcknowledged) {
        if (message.type === 'event') {
          this.notifyListeners(entry, listener => listener.onEvent?.(message.name, message.data, undefined))
        } else {
          this.notifyListeners(entry, listener => listener.onSnapshotRef?.(message))
        }
      }
      return
    }

    if (message.type === 'error') {
      if (isTreeResource(message.resource)) {
        reduceTreeMessage(entry.tree, message, () => this.requestEntryRefresh(entry))
      }
      if (message.code === 'RESOURCE_NOT_SUBSCRIBED' || message.code === 'RESOURCE_NOT_FOUND') {
        entry.subscribedCursor = null
      }
      this.notifyListeners(entry, (listener) => listener.onError?.(message.code, message.message))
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

    if (isTreeResource(message.resource) && message.type !== 'subscribed') {
      const effect = reduceTreeMessage(entry.tree, message, () => this.requestEntryRefresh(entry))
      if (effect.type === 'suppress') {
        return
      }
      if (effect.type === 'project') {
        this.notifyListeners(entry, (listener) =>
          listener.onEvent?.('snapshot', { nodes: effect.projection.nodes }, effect.projection.cursor))
        return
      }
    }

    this.notifyListeners(entry, (listener) => {
      if (message.type === 'subscribed') {
        listener.onSubscribed?.(message.cursor)
      } else if (message.type === 'event') {
        listener.onEvent?.(message.name, message.data, 'cursor' in message ? message.cursor : undefined)
      } else if (message.type === 'snapshot-ref') {
        listener.onSnapshotRef?.(message)
      } else if (message.type === 'resync') {
        listener.onResync?.()
      }
    })
  }

  private requestEntryRefresh(entry: SubscriptionEntry): boolean {
    if (entry.resource.kind !== 'thread-tree') {
      return false
    }
    if (entry.subscribedCursor == null) {
      return this.sendSubscribe(entry)
    }
    return this.send({ type: 'refresh', resource: entry.resource })
  }

  private sendSubscribe(entry: SubscriptionEntry): boolean {
    entry.subscribedCursor = null
    if (entry.resource.kind === 'chat-space-tree') {
      this.resetDirectory(entry)
      entry.directoryId = createUuid()
      if (this.send({ type: 'subscribe', resource: entry.resource, subscriptionId: entry.directoryId })) return true
      this.resetDirectory(entry)
      return false
    }
    const candidates = [...entry.refs.keys()]
    const afterEntryId = entry.resource.kind === 'thread'
      ? candidates.map((listener) => listener.getAfterEntryId?.()).find(isCanonicalPositiveSigned64)
      : undefined
    return this.send({
      type: 'subscribe',
      resource: entry.resource,
      ...(afterEntryId == null ? {} : { afterEntryId }),
      ...(entry.resource.kind !== 'thread-tree' || entry.tree.projection == null
        ? {}
        : { afterTreeCursor: entry.tree.projection.cursor }),
    })
  }

  private resetDirectory(entry: SubscriptionEntry): void {
    if (entry.directoryId == null) return
    entry.directoryId = undefined
    entry.directoryAcknowledged = false
    this.notifyListeners(entry, listener => listener.onSubscriptionReset?.())
  }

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
