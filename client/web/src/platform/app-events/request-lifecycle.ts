import { tabPublicKey } from '@/platform/mux/relay'
import type { DaemonTarget } from '@/platform/mux/daemon-connections'
import type {
  ApplicationEventClientMessage,
  ApplicationEventIdeUse,
  ApplicationEventIdeUseIntentRevision,
  ApplicationEventIdeUseView,
  ApplicationEventRevision,
  FileGrantIntent,
} from '@/platform/app-events/protocol'
import { isCanonicalPublicKey, isValidSdp, parseRevision } from '@/platform/app-events/protocol'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { isCanonicalPositiveSigned64, compareDecimal } from '@/shared/lib/decimal'
import { hasExactKeys, isRecord, isValidIdeDirectory } from '@/shared/lib/value'

/** ide-use 的异步确认；携带服务端已接受的 revision、各待确认意图 revision 与客户端 T1 时间戳。 */
export interface ApplicationEventIdeUseAck {
  revision: ApplicationEventRevision
  intents: ApplicationEventIdeUseIntentRevision[]
  acceptedAt: number
}

export type ApplicationEventIdeUseRequest = Omit<ApplicationEventIdeUse, 'revision' | 'publicKey'>

/** Existing file-transfer failure statuses retained under the new grant terminology. */
export class FileGrantError extends Error {
  constructor(readonly status: string) {
    super(`File grant: ${status}`)
    this.name = 'FileGrantError'
  }
}

export const FILE_GRANT_TIMEOUT_MS = 15_000
export const P2P_SIGNAL_TIMEOUT_MS = 15_000
const IDE_USAGE_TIMEOUT_MS = 15_000
export const FILE_GRANT_RENEWAL_MS = 60_000

const MAX_SIGNED_LONG = BigInt('9223372036854775807')
const MAX_IDE_USE_VIEWS = 64

interface PendingEntry<C, R> {
  generation: number
  context: C
  resolve: (value: R) => void
  reject: (error: Error) => void
  timer: ReturnType<typeof setTimeout>
  signal?: AbortSignal
  onAbort?: () => void
}

export interface StartRequestOptions<C> {
  generation: number
  context: C
  signal?: AbortSignal
  timeoutMs: number
  timeoutMessage: string
  sendFailureMessage: string
  send: () => boolean
}

/**
 * 有界超时请求生命周期：统一托管超时定时器、AbortSignal 取消与连接代次绑定。
 * 结算或断线回收时原子移除条目并释放定时器与监听器，迟到应答只匹配当前代次未结算条目。
 */
export class PendingRequestLifecycle<C, R> {
  private readonly entries = new Map<string, PendingEntry<C, R>>()

  start(id: string, options: StartRequestOptions<C>): Promise<R> {
    options.signal?.throwIfAborted()
    return new Promise<R>((resolve, reject) => {
      const entry: PendingEntry<C, R> = {
        generation: options.generation,
        context: options.context,
        resolve,
        reject,
        timer: setTimeout(
          () => this.reject(id, options.generation, new Error(options.timeoutMessage)),
          options.timeoutMs,
        ),
      }
      if (options.signal != null) {
        const signal = options.signal
        entry.signal = signal
        entry.onAbort = () => this.reject(id, options.generation, asError(signal.reason))
        signal.addEventListener('abort', entry.onAbort, { once: true })
      }
      this.entries.set(id, entry)
      if (entry.signal?.aborted) {
        entry.onAbort?.()
        return
      }
      if (!options.send()) {
        this.reject(id, options.generation, new Error(options.sendFailureMessage))
      }
    })
  }

  /** 匹配 id 与连接代次后结算；mapper 返回 Error 时拒绝，否则 resolve。 */
  complete(id: string, generation: number, mapper: (context: C) => R | Error): boolean {
    const entry = this.entries.get(id)
    if (entry == null || entry.generation !== generation) {
      return false
    }
    this.dispose(id, entry)
    const result = mapper(entry.context)
    if (result instanceof Error) {
      entry.reject(result)
    } else {
      entry.resolve(result)
    }
    return true
  }

  reject(id: string, generation: number, error: Error): boolean {
    const entry = this.entries.get(id)
    if (entry == null || entry.generation !== generation) {
      return false
    }
    this.dispose(id, entry)
    entry.reject(error)
    return true
  }

  rejectAll(error: Error): void {
    for (const [id, entry] of [...this.entries]) {
      this.dispose(id, entry)
      entry.reject(error)
    }
  }

  private dispose(id: string, entry: PendingEntry<C, R>): void {
    clearTimeout(entry.timer)
    if (entry.signal != null && entry.onAbort != null) {
      entry.signal.removeEventListener('abort', entry.onAbort)
    }
    this.entries.delete(id)
  }
}

interface IdeUsageContext {
  browserSessionId: string
  views: ApplicationEventIdeUseView[]
}

/**
 * 单连接 IDE 使用证明生命周期：revision 与已确认 browserSessionId 归属当前连接代次，
 * 连接代次切换时清零；连接级拒绝只拒绝在途请求，不重置已确认会话绑定或已分配 revision。
 */
export class IdeUsageLifecycle {
  private readonly pending = new PendingRequestLifecycle<IdeUsageContext, ApplicationEventIdeUseAck>()
  private acceptedBrowserSessionId: string | null = null
  private usageRevision = 0n

  constructor(private readonly isReady: () => boolean) {}

  register(
    usage: ApplicationEventIdeUseRequest,
    generation: number,
    send: (message: ApplicationEventClientMessage) => boolean,
  ): Promise<ApplicationEventIdeUseAck> {
    let normalized: ApplicationEventIdeUseRequest
    try {
      normalized = normalizeUsageRequest(usage)
    } catch (error) {
      return Promise.reject(asError(error))
    }
    if (!this.isReady()) {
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
    this.usageRevision += 1n
    const revision = this.usageRevision.toString()
    const request = {
      browserSessionId: normalized.browserSessionId,
      revision,
      views: normalized.views,
    }
    return this.pending.start(revision, {
      generation,
      context: request,
      timeoutMs: IDE_USAGE_TIMEOUT_MS,
      timeoutMessage: 'ide-use request timed out',
      sendFailureMessage: 'application event connection is not open',
      send: () => send({
        type: 'ide-use',
        browserSessionId: request.browserSessionId,
        revision: request.revision,
        views: request.views,
        publicKey: tabPublicKey(),
      }),
    })
  }

  accept(
    message: { revision: ApplicationEventRevision; intents: ApplicationEventIdeUseIntentRevision[] },
    generation: number,
  ): void {
    this.pending.complete(message.revision, generation, (context) => {
      if (!intentsMatchPendingViews(context.views, message.intents, message.revision)) {
        return new Error('ide-use-accepted intents do not match pending views')
      }
      this.acceptedBrowserSessionId = context.browserSessionId
      return {
        revision: message.revision,
        intents: message.intents,
        acceptedAt: performance.now(),
      }
    })
  }

  resetGeneration(reason: string): void {
    this.acceptedBrowserSessionId = null
    this.usageRevision = 0n
    this.rejectPending(reason)
  }

  rejectPending(message: string): void {
    this.pending.rejectAll(new Error(message))
  }
}

export interface FileGrantRequestContext {
  environmentId?: string
}

export function validateFileGrantIntent(intent: FileGrantIntent): void {
  const validCommon = isRecord(intent) && isCanonicalPositiveSigned64(intent.chatSpaceId)
  const valid = validCommon && (intent.mode === 'read'
    ? hasExactKeys(intent, ['mode', 'chatSpaceId', 'operationId', 'receiptId']) && isCanonicalUuid(intent.operationId) && isCanonicalPositiveSigned64(intent.receiptId)
    : intent.mode === 'upload' && isCanonicalPositiveSigned64(intent.environmentId)
      && isCanonicalUuid(intent.operationId) && typeof intent.cwd === 'string' && intent.cwd.length > 0
      && intent.cwd.trim() === intent.cwd
      && ((hasExactKeys(intent, ['mode', 'chatSpaceId', 'environmentId', 'cwd', 'operationId', 'sessionId', 'threadId']) && isCanonicalPositiveSigned64(intent.sessionId) && isCanonicalPositiveSigned64(intent.threadId))
        || (hasExactKeys(intent, ['mode', 'chatSpaceId', 'environmentId', 'cwd', 'operationId', 'createKey']) && isCanonicalUuid(intent.createKey))))
  if (!valid) {
    throw new FileGrantError('INVALID_METADATA')
  }
}

export function validateP2pOffer(target: DaemonTarget, offer: string): void {
  if (
    !isCanonicalPositiveSigned64(target.environmentId)
    || !isCanonicalUuid(target.daemonInstanceId)
    || !isCanonicalPublicKey(target.daemonPublicKey)
  ) {
    throw new TypeError('invalid P2P target')
  }
  if (!isValidSdp(offer)) {
    throw new TypeError('invalid P2P offer')
  }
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
  if (!isCanonicalPositiveSigned64(view.environmentId)) {
    throw new Error('view.environmentId must be a canonical positive int64 string')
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
      || compareDecimal(matched.intentRevision, ackRevision) > 0
    ) {
      return false
    }
  }
  return true
}

function asError(error: unknown): Error {
  return error instanceof Error ? error : new Error(String(error))
}
