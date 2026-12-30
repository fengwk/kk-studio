/**
 * 应用事件 JSON 消息协议；由 /ws/client 上 Mux 的 events 流承载。
 *
 * client -> server（JSON 文本）：
 * - {"type":"subscribe","resource":{"kind":"thread"|"thread-tree"|"chat-space","id":"<positive int64>"}}
 *   Thread 可附带 afterEntryId（canonical positive int64）；
 *   thread-tree 可附带 afterTreeCursor（lowercase SHA-256 hex）。
 * - chat-space-tree subscribe 必带订阅身份 subscriptionId（canonical UUID），不是续接位置。
 * - {"type":"subscribe","resource":{"kind":"actor-threads"|"interactions"|"environments"|"workbench-tabs"|"assets"|"schedules"|"chat-spaces"}}
 * - {"type":"unsubscribe","resource":{...}}
 * - {"type":"refresh","resource":{"kind":"thread"|"thread-tree","id":"<positive int64>"}}（已订阅资源的完整快照）
 * - {"type":"ide-use","browserSessionId":"<UUID>","revision":"<positive decimal>","publicKey":"<base64url>",
 *    "views":[已绑定项{environmentId,viewId,claimId,bindingEpoch} | 未确认意图项{environmentId,viewId,claimId,action,...}]}
 * - {"type":"file-grant","requestId":"<UUID>","publicKey":"<base64url>",...FileGrantIntent}
 * - {"type":"p2p-offer","signalId":"<UUID>","environmentId":"<positive int64>","daemonInstanceId":"<UUID>","publicKey":"<base64url>","offer":"<SDP>"}
 *
 * server -> client（JSON 文本）：
 * - {"type":"connected","eventNodeId":"<UUID>","connectionId":"<UUID>","heartbeatIntervalMillis":"<positive decimal>"}
 *   连接建立后的第一帧；每次重连都是新的 connectionId。heartbeatIntervalMillis 是服务端
 *   实际使用的文本 heartbeat 间隔，客户端以它推导失联预算，不写死默认值。
 * - {"type":"subscribed","resource":{...},"cursor":"<canonical>"}
 *   订阅已在 wire 上建立（首次与重连后都会发送）；Thread 与提示型资源 cursor 恒为 0。
 * - {"type":"event","resource":{...},"name":"snapshot"|"delta"|"realtime"|"changed","data":{...}[,"cursor":"<canonical>"]}
 *   - thread snapshot：data 为 HarnessThreadSnapshotDTO，不带 cursor；订阅 ACK cursor 恒为 0。
 *   - thread realtime：data 为 lossy realtime delta envelope 的 JSON 对象（如 MODEL_DELTA），
 *     绝不携带 cursor。
 *   - chat-space-tree snapshot：data 为 {groups,sessions}；delta 为 {groups,sessions,removedGroupIds,removedSessionIds}。
 *   - thread-tree snapshot：resource 带执行根 id；data 为 {nodes:[HarnessThreadTreeNodeDTO]}，cursor 为投影的 SHA-256 hex。
 *   - thread-tree delta 携带新 cursor，data.fromCursor 标明其精确基线；data 含变化项与删除 ID。
 *   - interactions changed：data {"rootThreadId":"<positive int64>"}，只提示回读待处理交互与全局角标，不带 cursor。
 *   - actor-threads/environments changed：data 恒为 {}，只提示回读，不带 cursor。
 *   - chat-space/chat-spaces changed：data 恒为 {}，分别提示回读 ChatSpace 元数据与当前用户空间列表，不带 cursor。
 * - {"type":"snapshot-ref","resource":{...}[,"version":"<canonical>","fingerprint":"<sha256>"]}：该资源快照本身超出单帧预算，
 *   服务端不发送它，客户端必须回读 HTTP 权威事实。Thread 必带顶层真实权威 version（canonical
 *   非负十进制，取自 DTO 而不是合成游标），thread-tree 与 chat-space-tree 都不带 version。它只是该资源的恢复提示，
 *   不改变物理连接与其他资源的订阅。
 * - {"type":"resync","resource":{...}}：需要整体替换为全量快照。
 * - {"type":"heartbeat"}：连接级文本保活；客户端严格解码后静默消费。
 * - {"type":"ide-use-accepted","revision":"<positive decimal>","intents":[{"viewId":"<UUID>","claimId":"<UUID>","intentRevision":"<positive decimal>"}]}：ide-use 列表与各意图初始 revision 已确认。
 * - {"type":"file-grant-result","requestId":"<UUID>","grant":DaemonTarget} 或 {"requestId":"<UUID>","status":"DENIED"|"OFFLINE"|"EXPIRED"|"UNAVAILABLE"|"INVALID_METADATA"|"FAILED"}。
 * - {"type":"p2p-answer","signalId":"<UUID>","answer":"<SDP>"} 或 {"signalId":"<UUID>","failure":"<code>"}.
 * - {"type":"error","resource"?:{...},"code":"<string>","message":"<string>"}
 *
 * chat-space-tree 的 subscribed、event、snapshot-ref、resync 和订阅错误均原样回传 subscriptionId，不带 cursor。
 *
 * 解码是真正严格的：每种 type/name 只接受精确字段集、多余/未知字段一律拒绝；
 * resource 精确只有 kind+id 且 id 必须是 canonical positive int64 字符串；
 * 全局 actor-threads/interactions/environments/workbench-tabs/assets/schedules/chat-spaces resource 不带 id；
 * resource/name 组合必须合法（thread 仅 snapshot|realtime，
 * 提示型资源仅 changed，两种树仅 snapshot|delta）；仅 thread-tree 事件带 cursor（SHA-256 hex）。
 * Thread 与提示型资源的 ack cursor 恒为 '0'，其事件不携带 cursor；realtime data 必须是非数组 JSON
 * 对象且不得携带 cursor。connected 的两个身份与 heartbeatIntervalMillis（不超过
 * Number.MAX_SAFE_INTEGER 的正毫秒数）、revision 与 bindingEpoch 都是
 * canonical UUID / 正十进制字符串（不超过 9223372036854775807）。畸形消息永远不会
 * 到达 listeners。
 *
 * 只有「连资源都无法定位」的帧才是连接级协议违规：畸形 JSON、未知 type、错误外层字段集、
 * 非法 resource、非法 resource/name 组合，或 cursor 的出现与否与组合不匹配（thread-tree 事件必带，
 * 其余必不带）。envelope 合法但载荷值不合规（如 Thread snapshot 的 thread.version 非字符串）时，解码器直接返回携带该资源的稳定
 * {@link INVALID_EVENT_PAYLOAD} 错误；坏载荷与原始值永不进入 listener，物理连接与其他资源
 * 继续工作。
 */

import type {
  HarnessThreadSnapshotDTO,
  HarnessThreadTreeNodeDTO,
} from '@/shared/api/generated/contracts'
import type { DaemonTarget } from '@/platform/mux/daemon-connections'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { hasOnlyFields, isRecord } from '@/shared/lib/value'
import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import {
  hasExactFields,
  isTreeCursor,
  parseCursor,
} from './protocol-fields'
import { isThreadSnapshot, validateThreadTreeDelta, validateThreadTreeSnapshot } from './thread-protocol'
import {
  isChatSpaceTreeDelta,
  isChatSpaceTreeSnapshot,
  type ChatSpaceTreeDelta,
  type ChatSpaceTreeSnapshot,
} from './chat-space-protocol'

type ApplicationEventResourceKind =
  | 'thread'
  | 'thread-tree'
  | 'actor-threads'
  | 'interactions'
  | 'environments'
  | 'workbench-tabs'
  | 'assets'
  | 'schedules'
  | 'chat-space'
  | 'chat-space-tree'
  | 'chat-spaces'

export type ApplicationEventResource =
  | { kind: 'thread'; id: string }
  | { kind: 'thread-tree'; id: string }
  | { kind: 'actor-threads' }
  | { kind: 'interactions' }
  | { kind: 'environments' }
  | { kind: 'workbench-tabs' }
  | { kind: 'assets' }
  | { kind: 'schedules' }
  | { kind: 'chat-space'; id: string }
  | { kind: 'chat-space-tree'; id: string }
  | { kind: 'chat-spaces' }

export type ApplicationEventName = 'realtime' | 'changed' | 'snapshot' | 'delta'

/**
 * 资源快照超出单帧预算的提示；{@link ApplicationEventServerMessage} 中的 snapshot-ref 帧。
 *
 * <p>它是该资源的逻辑投递（订阅仍然有效），但内容不在 wire 上：消费方必须回读权威 HTTP 事实。
 * Thread 携带 version 水位和 fingerprint 用于跨 resubscribe 去重相同投影，执行树不带；两个分支用
 * {@code 'version' in message} 判别。
 */
export type SnapshotRefMessage =
  | { type: 'snapshot-ref'; resource: { kind: 'thread'; id: string }; version: string; fingerprint: string }
  | { type: 'snapshot-ref'; resource: { kind: 'thread-tree'; id: string } }
  | ({ type: 'snapshot-ref' } & DirectorySubscription)

/** event 帧的可路由 envelope：只保留已校验的 resource/name。 */
interface EventEnvelope {
  resource: ApplicationEventResource
  name: ApplicationEventName
}

/**
 * 能定位资源的坏载荷的稳定错误码：服务端帧已通过严格 envelope，但 data/cursor 值不符合该资源契约。
 *
 * <p>它按资源上报（经既有 onError），只让该资源失效，不终止物理连接、不影响其他资源。
 * 客户端不得据此合成任何业务数据，只能声明该资源当前不可信并走既有恢复入口。
 */
export const INVALID_EVENT_PAYLOAD = 'INVALID_EVENT_PAYLOAD'

/** canonical 非负十进制字符串：'0' 或非零开头，无前导零、无符号、无空白。 */
type ApplicationEventCursor = string

/** ide-use revision：canonical 正十进制字符串，不超过 9223372036854775807。 */
export type ApplicationEventRevision = string

/** 当前物理事件连接的关联身份；不是认证凭据，每次重连都会变化。 */
export interface ApplicationEventConnectionIdentity {
  eventNodeId: string
  connectionId: string
  /** 服务端实际使用的文本 heartbeat 间隔（canonical 正十进制毫秒）；失联预算按它推导。 */
  heartbeatIntervalMillis: string
}

/** 待绑定或待恢复的 IDE 打开意图；同一形状用于 WS 登记与 PUT 许可校验。 */
type ApplicationEventIdeOpenIntent =
  | {
      action: 'create'
      directory?: string | null
    }
  | {
      action: 'resume'
      expectedDaemonInstanceId: string
      expectedBindingEpoch: string
    }
  | ({
      action: 'recover'
      originalClaimId: string
      originalEventNodeId: string
      originalConnectionId: string
    } & (
      | { expectedDaemonInstanceId?: never; expectedBindingEpoch?: never }
      | { expectedDaemonInstanceId: string; expectedBindingEpoch?: string }
    ))

/** 一项 IDE 使用证明：已绑定视图携带 bindingEpoch，待确认视图携带具体 action 意图。 */
export type ApplicationEventIdeUseView =
  | {
      environmentId: string
      viewId: string
      claimId: string
      bindingEpoch: string
    }
  | ({
      environmentId: string
      viewId: string
      claimId: string
    } & ApplicationEventIdeOpenIntent)

export type FileUploadTarget = { chatSpaceId: string; environmentId: string; cwd: string } & (
  | { sessionId: string; threadId: string; createKey?: never }
  | { createKey: string; sessionId?: never; threadId?: never }
)

/** File grant's shared intent fields; wire-only type, requestId and publicKey are added by the manager. */
export type FileGrantIntent = { operationId: string } & (
  | { mode: 'read'; chatSpaceId: string; receiptId: string }
  | { mode: 'upload' } & FileUploadTarget
)

/** ide-use-accepted 为每条待确认意图返回的权威 intentRevision。 */
export interface ApplicationEventIdeUseIntentRevision {
  viewId: string
  claimId: string
  intentRevision: ApplicationEventRevision
}

/** 一个浏览器会话的完整 IDE 持有列表；revision 在同一连接内单调递增。 */
export interface ApplicationEventIdeUse {
  browserSessionId: string
  revision: ApplicationEventRevision
  views: ApplicationEventIdeUseView[]
  publicKey: string
}

export type ApplicationEventClientMessage =
  | { type: 'subscribe'; resource: ApplicationEventResource; afterEntryId?: string; subscriptionId?: string; afterTreeCursor?: string }
  | { type: 'unsubscribe'; resource: ApplicationEventResource }
  | { type: 'refresh'; resource: Extract<ApplicationEventResource, { kind: 'thread' | 'thread-tree' }> }
  | {
      type: 'ide-use'
      browserSessionId: string
      revision: ApplicationEventRevision
      views: ApplicationEventIdeUseView[]
      publicKey: string
    }
  | ({ type: 'file-grant'; requestId: string; publicKey: string } & FileGrantIntent)
  | { type: 'p2p-offer'; signalId: string; environmentId: string; daemonInstanceId: string; publicKey: string; offer: string }

/** thread 的 realtime 事件：data 为 delta envelope JSON 对象，绝不携带 cursor。 */
type ApplicationEventThreadSnapshotEvent = {
  type: 'event'
  resource: ApplicationEventResource & { kind: 'thread' }
  name: 'snapshot'
  data: HarnessThreadSnapshotDTO
}

type ApplicationEventThreadRealtimeEvent = {
  type: 'event'
  resource: ApplicationEventResource & { kind: 'thread' }
  name: 'realtime'
  data: Record<string, unknown>
}

type DirectorySubscription = {
  resource: Extract<ApplicationEventResource, { kind: 'chat-space-tree' }>
  subscriptionId: string
}

type DirectoryMessage = DirectorySubscription & (
  | { type: 'subscribed' }
  | { type: 'resync' }
  | { type: 'snapshot-ref' }
  | { type: 'error'; code: string; message: string }
  | { type: 'event'; name: 'snapshot'; data: ChatSpaceTreeSnapshot }
  | { type: 'event'; name: 'delta'; data: ChatSpaceTreeDelta }
)

type ApplicationEventTreeSnapshotEvent = {
  type: 'event'
  resource: ApplicationEventResource & { kind: 'thread-tree' }
  name: 'snapshot'
  data: { nodes: HarnessThreadTreeNodeDTO[] }
  cursor: string
}


type ApplicationEventTreeDeltaEvent = {
  type: 'event'
  name: 'delta'
  cursor: string
  resource: Extract<ApplicationEventResource, { kind: 'thread-tree' }>
  data: { fromCursor: string; nodes: HarnessThreadTreeNodeDTO[]; removedThreadIds: string[] }
}

/**
 * 读取 interactions `changed` 提示事件携带的真实执行根。
 *
 * <p>data 已由 {@link decodeServerMessage} 严格解码，这里只做类型收窄；形状不符（或非该事件）返回 null，
 * 调用方据此退化为整体回读，绝不猜测根。
 */
export function readInteractionsChangedRoot(data: unknown): string | null {
  if (!isRecord(data)) {
    return null
  }
  const rootThreadId = data.rootThreadId
  return isCanonicalPositiveSigned64(rootThreadId) ? rootThreadId : null
}

/** interactions 的提示型 changed 事件：data 携带本次变化的真实执行根。 */
type ApplicationEventInteractionsChangedEvent = {
  type: 'event'
  resource: ApplicationEventResource & { kind: 'interactions' }
  name: 'changed'
  data: { rootThreadId: string }
}

/** List hints carry neither identifiers nor private data. */
type ApplicationEventListChangedEvent = {
  type: 'event'
  resource: ApplicationEventResource & { kind: 'environments' | 'workbench-tabs' | 'assets' | 'schedules' | 'actor-threads' }
  name: 'changed'
  data: Record<string, never>
}

export type ApplicationEventChatSpaceResource =
  | Extract<ApplicationEventResource, { kind: 'chat-space' }>
  | Extract<ApplicationEventResource, { kind: 'chat-spaces' }>

type ApplicationEventChatSpaceChangedEvent = {
  type: 'event'
  resource: ApplicationEventChatSpaceResource
  name: 'changed'
  data: Record<string, never>
}

export type ApplicationEventServerMessage =
  | { type: 'connected'; eventNodeId: string; connectionId: string; heartbeatIntervalMillis: string }
  | { type: 'heartbeat' }
  | { type: 'subscribed'; resource: ApplicationEventResource; cursor: ApplicationEventCursor }
  | ApplicationEventThreadSnapshotEvent
  | ApplicationEventThreadRealtimeEvent
  | ApplicationEventTreeSnapshotEvent
  | DirectoryMessage
  | ApplicationEventTreeDeltaEvent
  | ApplicationEventInteractionsChangedEvent
  | ApplicationEventListChangedEvent
  | ApplicationEventChatSpaceChangedEvent
  | { type: 'resync'; resource: ApplicationEventResource }
  | SnapshotRefMessage
  | {
      type: 'ide-use-accepted'
      revision: ApplicationEventRevision
      intents: ApplicationEventIdeUseIntentRevision[]
    }
  | ({ type: 'file-grant-result'; requestId: string } & (
      | { grant: DaemonTarget; status?: never }
      | { status: string; grant?: never }
    ))
  | ({ type: 'p2p-answer'; signalId: string } & (
      | { answer: string; failure?: never }
      | { failure: string; answer?: never }
    ))
  | { type: 'error'; resource?: ApplicationEventResource; code: string; message: string }

const MAX_SAFE_INTEGER_DECIMAL = '9007199254740991'
const EVENT_FIELDS = ['type', 'resource', 'name', 'data', 'cursor'] as const
const SNAPSHOT_REF_THREAD_FIELDS = ['type', 'resource', 'version', 'fingerprint'] as const
const SNAPSHOT_REF_TREE_FIELDS = ['type', 'resource'] as const

export function encodeClientMessage(message: ApplicationEventClientMessage): string {
  return JSON.stringify(message)
}

/**
 * 服务端帧严格解码。
 *
 * <p>返回值只有两类：合法消息，或可定位资源的坏载荷经衔接后合成的稳定资源级
 * {@link INVALID_EVENT_PAYLOAD} 错误（携带该帧的 resource/name，不携带、不复述载荷内容）。
 * 返回 null 仅表示连资源都定位不到的帧：畸形 JSON、未知 type、错误外层字段集、非法
 * resource、非法 resource/name 组合——包括在握手完成前到达的这些帧，调用方仍按连接级
 * 协议违规终止。
 */
export function decodeServerMessage(raw: string): ApplicationEventServerMessage | null {
  let parsed: unknown
  try {
    parsed = JSON.parse(raw)
  } catch {
    return null
  }
  if (!isRecord(parsed) || typeof parsed.type !== 'string') {
    return null
  }
  return decodeMessage(parsed)
}

/** 按 type 分派；未声明的 type 一律拒绝。各解码器只接受精确字段集。 */
function decodeMessage(parsed: Record<string, unknown>): ApplicationEventServerMessage | null {
  if (isRecord(parsed.resource) && parsed.resource.kind === 'chat-space-tree') {
    const resource = parseResource(parsed.resource)
    return resource?.kind === 'chat-space-tree' ? decodeDirectoryMessage(parsed, resource) : null
  }
  switch (parsed.type) {
    case 'connected':
      return decodeConnected(parsed)
    case 'heartbeat':
      return decodeHeartbeat(parsed)
    case 'ide-use-accepted':
      return decodeIdeUseAccepted(parsed)
    case 'file-grant-result':
      return decodeFileGrantResult(parsed)
    case 'p2p-answer':
      return decodeP2pAnswer(parsed)
    case 'subscribed':
      return decodeSubscribed(parsed)
    case 'event':
      return decodeEvent(parsed)
    case 'resync':
      return decodeResync(parsed)
    case 'snapshot-ref':
      return decodeSnapshotRef(parsed)
    case 'error':
      return decodeError(parsed)
    default:
      return null
  }
}

function decodeConnected(parsed: Record<string, unknown>): ApplicationEventServerMessage | null {
  if (!hasOnlyFields(parsed, ['type', 'eventNodeId', 'connectionId', 'heartbeatIntervalMillis'])) {
    return null
  }
  const eventNodeId = parseUuid(parsed.eventNodeId)
  const connectionId = parseUuid(parsed.connectionId)
  // heartbeat 间隔必须是正整数数量级内的 canonical 正十进制字符串。
  const heartbeatIntervalMillis = parseHeartbeatIntervalMillis(parsed.heartbeatIntervalMillis)
  if (eventNodeId == null || connectionId == null || heartbeatIntervalMillis == null) {
    return null
  }
  return { type: 'connected', eventNodeId, connectionId, heartbeatIntervalMillis }
}

function decodeHeartbeat(parsed: Record<string, unknown>): ApplicationEventServerMessage | null {
  if (!hasOnlyFields(parsed, ['type'])) {
    return null
  }
  return { type: 'heartbeat' }
}

function decodeIdeUseAccepted(
  parsed: Record<string, unknown>,
): ApplicationEventServerMessage | null {
  if (!hasExactFields(parsed, ['type', 'revision', 'intents'])) {
    return null
  }
  const revision = parseRevision(parsed.revision)
  if (revision == null || !Array.isArray(parsed.intents)) {
    return null
  }
  const intents: ApplicationEventIdeUseIntentRevision[] = []
  const seenViewIds = new Set<string>()
  for (const rawIntent of parsed.intents) {
    if (!isRecord(rawIntent) || !hasExactFields(rawIntent, ['viewId', 'claimId', 'intentRevision'])) {
      return null
    }
    const viewId = parseUuid(rawIntent.viewId)
    const claimId = parseUuid(rawIntent.claimId)
    const intentRevision = parseRevision(rawIntent.intentRevision)
    if (viewId == null || claimId == null || intentRevision == null || seenViewIds.has(viewId)) {
      return null
    }
    seenViewIds.add(viewId)
    intents.push({ viewId, claimId, intentRevision })
  }
  return { type: 'ide-use-accepted', revision, intents }
}

function decodeFileGrantResult(parsed: Record<string, unknown>): ApplicationEventServerMessage | null {
  const requestId = parseUuid(parsed.requestId)
  if (requestId == null) return null
  if (hasExactFields(parsed, ['type', 'requestId', 'status'])) {
    const status = parsed.status
    return typeof status === 'string' && /^(DENIED|OFFLINE|EXPIRED|UNAVAILABLE|INVALID_METADATA|FAILED)$/.test(status)
      ? { type: 'file-grant-result', requestId, status } : null
  }
  if (!hasExactFields(parsed, ['type', 'requestId', 'grant'])) return null
  const grant = parseDaemonTarget(parsed.grant)
  return grant == null ? null : { type: 'file-grant-result', requestId, grant }
}

function decodeP2pAnswer(parsed: Record<string, unknown>): ApplicationEventServerMessage | null {
  const signalId = parseUuid(parsed.signalId)
  if (signalId == null) return null
  if (hasExactFields(parsed, ['type', 'signalId', 'answer']) && isValidSdp(parsed.answer)) {
    return { type: 'p2p-answer', signalId, answer: parsed.answer }
  }
  if (hasExactFields(parsed, ['type', 'signalId', 'failure']) && typeof parsed.failure === 'string' && parsed.failure.length > 0 && parsed.failure.length <= 256) {
    return { type: 'p2p-answer', signalId, failure: parsed.failure }
  }
  return null
}

function parseDaemonTarget(value: unknown): DaemonTarget | null {
  if (!isRecord(value) || !hasExactFields(value, ['environmentId', 'daemonInstanceId', 'daemonPublicKey', 'p2p'])) return null
  if (!isCanonicalPositiveSigned64(value.environmentId) || !isCanonicalUuid(value.daemonInstanceId) || !isCanonicalPublicKey(value.daemonPublicKey)) return null
  let p2p: DaemonTarget['p2p']
  if (value.p2p === null) p2p = null
  else {
    const setup = value.p2p
    if (!isRecord(setup) || !hasExactFields(setup, ['stunUrls']) || !Array.isArray(setup.stunUrls) || setup.stunUrls.length > 16 || setup.stunUrls.some(url => typeof url !== 'string' || url.length === 0 || url.length > 2048)) return null
    p2p = { stunUrls: [...setup.stunUrls] as string[] }
  }
  return { environmentId: value.environmentId, daemonInstanceId: value.daemonInstanceId, daemonPublicKey: value.daemonPublicKey, p2p }
}

export function isValidSdp(value: unknown): value is string {
  return typeof value === 'string' && value.length > 0 && new TextEncoder().encode(value).byteLength <= 16384
}

export function isCanonicalPublicKey(value: unknown): value is string {
  return typeof value === 'string' && /^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$/.test(value)
}

function decodeSubscribed(parsed: Record<string, unknown>): ApplicationEventServerMessage | null {
  if (!hasOnlyFields(parsed, ['type', 'resource', 'cursor'])) {
    return null
  }
  const resource = parseResource(parsed.resource)
  if (resource == null) {
    return null
  }
  const cursor = resource.kind === 'thread-tree'
    ? isTreeCursor(parsed.cursor) ? parsed.cursor : null
    : parseCursor(parsed.cursor)
  if (cursor == null) {
    return null
  }
  // Thread 与提示型资源的 ack cursor 恒为 '0'。
  if ((resource.kind === 'thread' || isHintResourceKind(resource.kind)) && cursor !== '0') {
    return null
  }
  return { type: 'subscribed', resource, cursor }
}

function decodeResync(parsed: Record<string, unknown>): ApplicationEventServerMessage | null {
  if (!hasOnlyFields(parsed, ['type', 'resource'])) {
    return null
  }
  const resource = parseResource(parsed.resource)
  if (resource == null) {
    return null
  }
  return { type: 'resync', resource }
}

/** snapshot-ref：Thread 必带 version 和 fingerprint，两种树不带。 */
function decodeSnapshotRef(parsed: Record<string, unknown>): ApplicationEventServerMessage | null {
  const resource = parseResource(parsed.resource)
  if (resource == null || (resource.kind !== 'thread' && resource.kind !== 'thread-tree')) {
    return null
  }
  if (resource.kind === 'thread') {
    if (!hasExactFields(parsed, SNAPSHOT_REF_THREAD_FIELDS)) {
      return null
    }
    const version = parseCursor(parsed.version)
    const { fingerprint } = parsed
    if (version == null || typeof fingerprint !== 'string' || !/^[0-9a-f]{64}$/.test(fingerprint)) {
      return null
    }
    return { type: 'snapshot-ref', resource, version, fingerprint }
  }
  if (!hasExactFields(parsed, SNAPSHOT_REF_TREE_FIELDS)) {
    return null
  }
  return { type: 'snapshot-ref', resource }
}

function decodeError(parsed: Record<string, unknown>): ApplicationEventServerMessage | null {
  if (!hasOnlyFields(parsed, ['type', 'resource', 'code', 'message'])) {
    return null
  }
  if (typeof parsed.code !== 'string' || parsed.code.length === 0) {
    return null
  }
  if (typeof parsed.message !== 'string') {
    return null
  }
  if (parsed.resource === undefined) {
    return { type: 'error', code: parsed.code, message: parsed.message }
  }
  const resource = parseResource(parsed.resource)
  if (resource == null) {
    return null
  }
  return { type: 'error', resource, code: parsed.code, message: parsed.message }
}

/**
 * event 先校验公共 envelope，再按 resource/name 分派；envelope 合法但 data/cursor 值不符时，
 * 就在解码器内直接衔接为资源局部错误，不让坏载荷进入 listener，也不会二次解析原始帧。
 */
function decodeEvent(parsed: Record<string, unknown>): ApplicationEventServerMessage | null {
  const envelope = readEventEnvelope(parsed)
  if (envelope == null) {
    return null
  }
  const { resource, name } = envelope
  const message = decodeEventData(parsed, resource, name)
  return message ?? invalidEventPayload(resource, name)
}

/** 资源级坏载荷的稳定报错：只引用已校验的 name/kind，不回显任何载荷值。 */
function invalidEventPayload(
  resource: ApplicationEventResource,
  name: ApplicationEventName,
): ApplicationEventServerMessage {
  return {
    type: 'error',
    resource,
    code: INVALID_EVENT_PAYLOAD,
    message: `received an invalid ${resource.kind} ${name} payload for this resource`,
  }
}

function decodeEventData(
  parsed: Record<string, unknown>,
  resource: ApplicationEventResource,
  name: ApplicationEventName,
): ApplicationEventServerMessage | null {
  switch (resource.kind) {
    case 'thread':
      return decodeThreadEvent(parsed, resource, name)
    case 'thread-tree':
      return decodeThreadTreeEvent(parsed, resource, name)
    case 'chat-space-tree':
      return null
    case 'interactions':
      return decodeInteractionsChangedEvent(parsed, resource)
    case 'actor-threads':
    case 'workbench-tabs':
    case 'assets':
    case 'schedules':
    case 'environments':
      return decodeListChangedEvent(parsed, resource)
    case 'chat-space':
    case 'chat-spaces':
      return isRecord(parsed.data) && hasExactFields(parsed.data, [])
        ? { type: 'event', resource, name: 'changed', data: {} }
        : null
  }
}

/**
 * 可路由的 event envelope：外层字段集精确且包含 data、resource 合法、resource/name 组合
 * 合法，且 cursor 的**出现与否**符合该组合（thread-tree 事件必带，其余必不带）。
 *
 * <p>这些条件不成立就定位不到合法负载，仍是连接级协议违规；cursor 的值形式与 data 的形状
 * 属于载荷，由各资源解码器继续校，失败只让该资源失效。
 */
function readEventEnvelope(parsed: Record<string, unknown>): EventEnvelope | null {
  if (!hasOnlyFields(parsed, EVENT_FIELDS) || parsed.data === undefined) {
    return null
  }
  const resource = parseResource(parsed.resource)
  if (resource == null || !isEventName(parsed.name) || !isEventNameFor(resource, parsed.name)) {
    return null
  }
  const hasCursor = parsed.cursor !== undefined
  if (hasCursor !== eventCarriesCursor(resource.kind)) {
    return null
  }
  return { resource, name: parsed.name }
}

/** 树事件携带可用于恢复的投影坐标。 */
function eventCarriesCursor(kind: ApplicationEventResource['kind']): boolean {
  return kind === 'thread-tree'
}

/** thread 仅 snapshot|realtime，其余提示型资源仅 changed。 */
function isEventNameFor(
  resource: ApplicationEventResource,
  name: ApplicationEventName,
): boolean {
  switch (resource.kind) {
    case 'thread':
      return name === 'snapshot' || name === 'realtime'
    case 'thread-tree':
    case 'chat-space-tree':
      return name === 'snapshot' || name === 'delta'
    default:
      return name === 'changed'
  }
}


function decodeThreadEvent(
  parsed: Record<string, unknown>,
  resource: ApplicationEventResource & { kind: 'thread' },
  name: ApplicationEventName,
): ApplicationEventServerMessage | null {
  if (name === 'snapshot') {
    if (!isThreadSnapshot(parsed.data, resource.id)) {
      return null
    }
    return { type: 'event', resource, name: 'snapshot', data: parsed.data }
  }
  if (name === 'realtime') {
    // realtime 的 data 必须是非数组 JSON 对象（envelope 已保证不带 cursor）。
    if (!isRecord(parsed.data)) {
      return null
    }
    return { type: 'event', resource, name: 'realtime', data: parsed.data }
  }
  return null
}

function decodeDirectoryMessage(
  parsed: Record<string, unknown>,
  resource: DirectorySubscription['resource'],
): DirectoryMessage | null {
  const subscriptionId = parseUuid(parsed.subscriptionId)
  if (subscriptionId == null) return null
  const base = { resource, subscriptionId }
  const fields = ['type', 'resource', 'subscriptionId']
  switch (parsed.type) {
    case 'subscribed':
    case 'resync':
    case 'snapshot-ref':
      return hasExactFields(parsed, fields) ? { ...base, type: parsed.type } : null
    case 'error':
      return hasExactFields(parsed, [...fields, 'code', 'message'])
        && typeof parsed.code === 'string' && parsed.code.length > 0 && typeof parsed.message === 'string'
        ? { ...base, type: 'error', code: parsed.code, message: parsed.message }
        : null
    case 'event': {
      const { name, data } = parsed
      if (!hasExactFields(parsed, [...fields, 'name', 'data']) || (name !== 'snapshot' && name !== 'delta')) return null
      if (name === 'snapshot' && isChatSpaceTreeSnapshot(data)) return { ...base, type: 'event', name, data }
      if (name === 'delta' && isChatSpaceTreeDelta(data)) return { ...base, type: 'event', name, data }
      return { ...base, type: 'error', code: INVALID_EVENT_PAYLOAD, message: `received an invalid chat-space-tree ${name} payload for this resource` }
    }
    default:
      return null
  }
}

function decodeThreadTreeEvent(
  parsed: Record<string, unknown>,
  resource: Extract<ApplicationEventResource, { kind: 'thread-tree' }>,
  name: ApplicationEventName,
): ApplicationEventServerMessage | null {
  if (name === 'snapshot') {
    const validated = validateThreadTreeSnapshot(parsed.data, parsed.cursor)
    return validated == null ? null : {
      type: 'event',
      resource,
      name: 'snapshot',
      cursor: validated.cursor,
      data: { nodes: validated.nodes },
    }
  }
  if (name === 'delta') {
    const validated = validateThreadTreeDelta(parsed.data, parsed.cursor)
    return validated == null ? null : {
      type: 'event',
      resource,
      name: 'delta',
      cursor: validated.cursor,
      data: {
        fromCursor: validated.fromCursor,
        nodes: validated.nodes,
        removedThreadIds: validated.removedThreadIds,
      },
    }
  }
  return null
}

function decodeListChangedEvent(
  parsed: Record<string, unknown>,
  resource: ApplicationEventResource & { kind: 'environments' | 'workbench-tabs' | 'assets' | 'schedules' | 'actor-threads' },
): ApplicationEventServerMessage | null {
  if (!hasExactFields(parsed.data, [])) {
    return null
  }
  return { type: 'event', resource, name: 'changed', data: {} }
}

function decodeInteractionsChangedEvent(
  parsed: Record<string, unknown>,
  resource: ApplicationEventResource & { kind: 'interactions' },
): ApplicationEventServerMessage | null {
  const rootThreadId = parseSingleBusinessIdField(parsed.data, 'rootThreadId')
  if (rootThreadId == null) {
    return null
  }
  return { type: 'event', resource, name: 'changed', data: { rootThreadId } }
}

function parseResource(value: unknown): ApplicationEventResource | null {
  if (!isRecord(value) || typeof value.kind !== 'string') {
    return null
  }
  if (value.kind === 'actor-threads' || value.kind === 'interactions' || value.kind === 'workbench-tabs' || value.kind === 'assets' || value.kind === 'schedules' || value.kind === 'environments' || value.kind === 'chat-spaces') {
    return hasExactFields(value, ['kind']) ? { kind: value.kind } : null
  }
  if (
    (value.kind !== 'thread' && value.kind !== 'thread-tree' && value.kind !== 'chat-space' && value.kind !== 'chat-space-tree')
    || !hasExactFields(value, ['kind', 'id'])
    || !isCanonicalPositiveSigned64(value.id)
  ) {
    return null
  }
  return { kind: value.kind, id: value.id }
}

/** 提示型资源没有持久游标：ack 恒为 '0'，事件绝不携带 cursor。 */
function isHintResourceKind(kind: ApplicationEventResourceKind): boolean {
  return (
    kind === 'actor-threads'
    || kind === 'interactions'
    || kind === 'workbench-tabs'
    || kind === 'assets'
    || kind === 'schedules'
    || kind === 'environments'
    || kind === 'chat-space'
    || kind === 'chat-spaces'
  )
}

function isEventName(value: unknown): value is ApplicationEventName {
  return value === 'realtime'
    || value === 'changed'
    || value === 'snapshot'
    || value === 'delta'
}

/** revision 只接受正 canonical 十进制，且必须不超过有符号 64 位上限。 */
export function parseRevision(value: unknown): ApplicationEventRevision | null {
  return isCanonicalPositiveSigned64(value) ? value : null
}

/**
 * connected 帧的 heartbeat 间隔：canonical 正十进制字符串，且必须是可用毫秒数
 * （不超过 {@code Number.MAX_SAFE_INTEGER}），保证失联预算计算不丢精度。
 */
function parseHeartbeatIntervalMillis(value: unknown): string | null {
  const text = parseRevision(value)
  if (text == null || text.length > MAX_SAFE_INTEGER_DECIMAL.length) {
    return null
  }
  if (text.length === MAX_SAFE_INTEGER_DECIMAL.length && text > MAX_SAFE_INTEGER_DECIMAL) {
    return null
  }
  return text
}

function parseSingleBusinessIdField(data: unknown, key: 'rootThreadId'): string | null {
  if (!hasExactFields(data, [key])) {
    return null
  }
  const value = (data as Record<string, unknown>)[key]
  return isCanonicalPositiveSigned64(value) ? value : null
}

function parseUuid(value: unknown): string | null {
  return isCanonicalUuid(value) ? value : null
}
