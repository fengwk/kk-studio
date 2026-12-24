/**
 * 应用事件 JSON 消息协议；由 /ws/client 上 Mux 的 events 流承载。
 *
 * client -> server（JSON 文本）：
 * - Thread subscribe 可附带 afterEntryId（canonical UUID）；目录可附带 afterTreeVersion，执行树可附带 afterTreeCursor（SHA-256 hex）。
 * - {"type":"subscribe","resource":{"kind":"interactions"|"environments"|"chat-spaces"}}
 * - {"type":"subscribe","resource":{"kind":"chat-space","id":"<UUID>"}}
 * - {"type":"subscribe","resource":{"kind":"chat-space-tree","id":"<UUID>"},"afterTreeVersion":"<canonical>"}
 * - {"type":"unsubscribe","resource":{...}}
 * - {"type":"refresh","resource":{"kind":"thread"|"thread-tree"|"chat-space","id":"<UUID>"} | {"kind":"chat-spaces"}}（已订阅资源的快照或失效提示）
 * - {"type":"ide-use","browserSessionId":"<UUID>","revision":"<positive decimal>","publicKey":"<base64url>",
 *    "views":[已绑定项{environmentId,viewId,claimId,bindingEpoch} | 未确认意图项{environmentId,viewId,claimId,action,...}]}
 * - {"type":"file-grant","requestId":"<UUID>","publicKey":"<base64url>",...FileGrantIntent}
 * - {"type":"p2p-offer","signalId":"<UUID>","environmentId":"<UUID>","daemonInstanceId":"<UUID>","publicKey":"<base64url>","offer":"<SDP>"}
 *
 * server -> client（JSON 文本）：
 * - {"type":"connected","eventNodeId":"<UUID>","connectionId":"<UUID>","heartbeatIntervalMillis":"<positive decimal>"}
 *   连接建立后的第一帧；每次重连都是新的 connectionId。heartbeatIntervalMillis 是服务端
 *   实际使用的文本 heartbeat 间隔，客户端以它推导失联预算，不写死默认值。
 * - {"type":"subscribed","resource":{...},"cursor":"<canonical>"}
 *   订阅已在 wire 上建立（首次与重连后都会发送）；Thread 与提示型资源 cursor 恒为 0。
 * - {"type":"event","resource":{...},"name":"snapshot"|"delta"|"realtime"|"changed"|"revision","data":{...},"cursor":"<canonical>"}
 *   - thread snapshot：data 为 HarnessThreadSnapshotDTO，不带 cursor；订阅 ACK cursor 恒为 0。
 *   - thread realtime：data 为 lossy realtime delta envelope 的 JSON 对象（如 MODEL_DELTA），
 *     绝不携带 cursor。
 *   - canvas revision：data {"revision":"N"}，cursor 必带且与 data.revision 完全相等。
 *   - chat-space-tree snapshot：data 为 ChatSpaceTreeDTO，cursor 必带且与 data.treeVersion 完全相等。
 *   - thread-tree snapshot：resource 带执行根 id；data 为 {nodes:[HarnessThreadTreeNodeDTO]}，cursor 为投影的 SHA-256 hex。
 *   - 两种树的 delta 均携带新 cursor，data.fromCursor 标明其精确基线；data 含变化项与删除 ID。
 *   - interactions changed：data {"rootThreadId":"<UUID>"}，只提示回读待处理交互与全局角标，不带 cursor。
 *   - environments changed：data 恒为 {}，只提示回读环境列表，不带 cursor。
 *   - chat-space/chat-spaces changed {}：ChatSpace 与当前用户空间列表失效提示，不带 cursor。
 * - {"type":"snapshot-ref","resource":{...}[,"version":"<canonical>"]}：该资源快照本身超出单帧预算，
 *   服务端不发送它，客户端必须回读 HTTP 权威事实。Thread 必带顶层真实权威 version（canonical
 *   非负十进制，取自 DTO 而不是合成游标），两种树都不带 version。它只是该资源的恢复提示，
 *   不改变物理连接与其他资源的订阅。
 * - {"type":"resync","resource":{...}}：需要整体替换为全量快照。
 * - {"type":"heartbeat"}：连接级文本保活；客户端严格解码后静默消费。
 * - {"type":"ide-use-accepted","revision":"<positive decimal>","intents":[{"viewId":"<UUID>","claimId":"<UUID>","intentRevision":"<positive decimal>"}]}：ide-use 列表与各意图初始 revision 已确认。
 * - {"type":"file-grant-result","requestId":"<UUID>","grant":DaemonTarget} 或使用旧的 status 错误码。
 * - {"type":"p2p-answer","signalId":"<UUID>","answer":"<SDP>"} 或 {"signalId":"<UUID>","failure":"<code>"}.
 * - {"type":"error","resource"?:{...},"code":"<string>","message":"<string>"}
 *
 * 解码是真正严格的：每种 type/name 只接受精确字段集、多余/未知字段一律拒绝；
 * resource 精确只有 kind+id 且 id 必须是 canonical UUID（小写十六进制）；
 * 全局 interactions/environments/chat-spaces resource 不带 id；
 * resource/name 组合必须合法（thread 仅 snapshot|realtime，canvas 仅 revision，
 * 提示型资源仅 changed，两种树仅 snapshot|delta）；Canvas 与目录基线的 cursor 是相应数据中的十进制版本。
 * Thread 与提示型资源的 ack cursor 恒为 '0'，其事件不携带 cursor；realtime data 必须是非数组 JSON
 * 对象且不得携带 cursor。connected 的两个身份与 heartbeatIntervalMillis（不超过
 * Number.MAX_SAFE_INTEGER 的正毫秒数）、revision 与 bindingEpoch 都是
 * canonical UUID / 正十进制字符串（不超过 9223372036854775807）。畸形消息永远不会
 * 到达 listeners。
 *
 * 只有「连资源都无法定位」的帧才是连接级协议违规：畸形 JSON、未知 type、错误外层字段集、
 * 非法 resource、非法 resource/name 组合，或 cursor 的出现与否与组合不匹配（canvas revision 必带，
 * 其余必不带）。envelope 合法但载荷值不合规（如 Thread snapshot 的 version 非字符串、canvas
 * revision cursor 与 data.revision 不等）时，解码器直接返回携带该资源的稳定
 * {@link INVALID_EVENT_PAYLOAD} 错误；坏载荷与原始值永不进入 listener，物理连接与其他资源
 * 继续工作。
 */

import {
  ENTRY_TYPE_VALUES,
  EXECUTION_EXIT_KIND_VALUES,
  GENERATION_STATUS_VALUES,
  JOB_KIND_VALUES,
  JOB_STATUS_VALUES,
  TOOL_RESULT_STATUS_VALUES,
  THREAD_COMMAND_STATE_VALUES,
  THREAD_COMMAND_TYPE_VALUES,
  THREAD_EXECUTION_CONTROL_VALUES,
  THREAD_KIND_VALUES,
  THREAD_RUNTIME_STATUS_VALUES,
  TOOL_INVOCATION_STATUS_VALUES,
  TURN_END_OUTCOME_VALUES,
} from '@/shared/api/generated/contracts'
import type {
  ChatSpaceTreeDTO,
  HarnessActiveAssistantOutputDTO,
  HarnessActiveToolDTO,
  HarnessBranchSettingsDTO,
  HarnessCancelledInputDTO,
  HarnessExecutionExitDTO,
  HarnessExecutionSelectionDTO,
  HarnessGenerationFailureDTO,
  HarnessJobDTO,
  HarnessLocalRuntimeCapabilitiesDTO,
  HarnessSessionEntryDTO,
  HarnessStoppedThreadReceiptDTO,
  HarnessThreadCommandDTO,
  HarnessThreadDTO,
  HarnessThreadSnapshotDTO,
  HarnessThreadTreeNodeDTO,
  HarnessUsageCostDTO,
  ToolInvocationDTO,
} from '@/shared/api/generated/contracts'
import type { DaemonTarget } from '@/platform/mux/daemon-connections'
import { isCanonicalUuid } from '@/shared/lib/uuid'
import { isRecord } from '@/shared/lib/value'

type ApplicationEventResourceKind =
  | 'thread'
  | 'canvas'
  | 'thread-tree'
  | 'actor-threads'
  | 'interactions'
  | 'environments'
  | 'chat-space'
  | 'chat-space-tree'
  | 'chat-spaces'

export type ApplicationEventResource =
  | { kind: 'thread'; id: string }
  | { kind: 'canvas'; id: string }
  | { kind: 'thread-tree'; id: string }
  | { kind: 'actor-threads' }
  | { kind: 'interactions' }
  | { kind: 'environments' }
  | { kind: 'chat-space'; id: string }
  | { kind: 'chat-space-tree'; id: string }
  | { kind: 'chat-spaces' }

export type ApplicationEventName = 'realtime' | 'changed' | 'revision' | 'snapshot' | 'delta'

/**
 * 资源快照超出单帧预算的提示；{@link ApplicationEventServerMessage} 中的 snapshot-ref 帧。
 *
 * <p>它是该资源的逻辑投递（订阅仍然有效），但内容不在 wire 上：消费方必须回读权威 HTTP 事实。
 * Thread 携带顶层 version 用于跨 resubscribe 去重同一版溢出快照，执行树不带；两个分支用
 * {@code 'version' in message} 判别。
 */
export type SnapshotRefMessage =
  | { type: 'snapshot-ref'; resource: { kind: 'thread'; id: string }; version: string }
  | { type: 'snapshot-ref'; resource: { kind: 'thread-tree' | 'chat-space-tree'; id: string } }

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
  | { sessionId: string; createKey?: never }
  | { createKey: string; sessionId?: never }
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
  | { type: 'subscribe'; resource: ApplicationEventResource; afterEntryId?: string; afterTreeVersion?: string; afterTreeCursor?: string }
  | { type: 'unsubscribe'; resource: ApplicationEventResource }
  | { type: 'refresh'; resource: ApplicationEventResource }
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

/** canvas 的持久 revision 事件：cursor 必带且与 data.revision 完全相等。 */
type ApplicationEventCanvasRevisionEvent = {
  type: 'event'
  resource: ApplicationEventResource & { kind: 'canvas' }
  name: 'revision'
  data: { revision: ApplicationEventCursor }
  cursor: ApplicationEventCursor
}

/** thread-tree 的权威快照事件：根 id 已在 resource 上，data 为完整节点列表且绝不携带 cursor。 */
type ApplicationEventChatSpaceTreeSnapshotEvent = {
  type: 'event'
  resource: ApplicationEventResource & { kind: 'chat-space-tree' }
  name: 'snapshot'
  data: ChatSpaceTreeDTO
  cursor: ApplicationEventCursor
}

type ApplicationEventTreeSnapshotEvent = {
  type: 'event'
  resource: ApplicationEventResource & { kind: 'thread-tree' }
  name: 'snapshot'
  data: { nodes: HarnessThreadTreeNodeDTO[] }
  cursor: string
}

export type ChatSpaceTreeDelta = Pick<ChatSpaceTreeDTO, 'groups' | 'items'> & {
  fromCursor: string
  removedGroupIds: string[]
  removedItemIds: string[]
}

type ApplicationEventTreeDeltaEvent = {
  type: 'event'
  name: 'delta'
  cursor: string
} & ({ resource: Extract<ApplicationEventResource, { kind: 'chat-space-tree' }>; data: ChatSpaceTreeDelta }
  | { resource: Extract<ApplicationEventResource, { kind: 'thread-tree' }>; data: { fromCursor: string; nodes: HarnessThreadTreeNodeDTO[]; removedThreadIds: string[] } })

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
  return isCanonicalUuid(rootThreadId) ? rootThreadId : null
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
  resource: ApplicationEventResource & { kind: 'environments' | 'actor-threads' }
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
  | ApplicationEventCanvasRevisionEvent
  | ApplicationEventTreeSnapshotEvent
  | ApplicationEventChatSpaceTreeSnapshotEvent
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

const CANONICAL_DECIMAL = /^(0|[1-9][0-9]*)$/
const CANONICAL_POSITIVE_DECIMAL = /^[1-9][0-9]*$/
const MAX_SIGNED_LONG_DECIMAL = '9223372036854775807'
const MAX_SAFE_INTEGER_DECIMAL = '9007199254740991'
const EVENT_FIELDS = ['type', 'resource', 'name', 'data', 'cursor'] as const
const SNAPSHOT_REF_THREAD_FIELDS = ['type', 'resource', 'version'] as const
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
  if (!isCanonicalUuid(value.environmentId) || !isCanonicalUuid(value.daemonInstanceId) || !isCanonicalPublicKey(value.daemonPublicKey)) return null
  let p2p: DaemonTarget['p2p']
  if (value.p2p === null) p2p = null
  else {
    const setup = value.p2p
    if (!isRecord(setup) || !hasExactFields(setup, ['stunUrls']) || !Array.isArray(setup.stunUrls) || setup.stunUrls.length > 16 || setup.stunUrls.some(url => typeof url !== 'string' || url.length === 0 || url.length > 2048)) return null
    p2p = { stunUrls: [...setup.stunUrls] as string[] }
  }
  return { environmentId: value.environmentId, daemonInstanceId: value.daemonInstanceId, daemonPublicKey: value.daemonPublicKey, p2p }
}

function isValidSdp(value: unknown): value is string {
  return typeof value === 'string' && value.length > 0 && new TextEncoder().encode(value).byteLength <= 16384
}

function isCanonicalPublicKey(value: unknown): value is string {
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

/** snapshot-ref：Thread 的 version 是顶层必带字段，两种树不带 version。 */
function decodeSnapshotRef(parsed: Record<string, unknown>): ApplicationEventServerMessage | null {
  const resource = parseResource(parsed.resource)
  if (resource == null || (resource.kind !== 'thread' && resource.kind !== 'thread-tree' && resource.kind !== 'chat-space-tree')) {
    return null
  }
  if (resource.kind === 'thread') {
    if (!hasExactFields(parsed, SNAPSHOT_REF_THREAD_FIELDS)) {
      return null
    }
    const version = parseCursor(parsed.version)
    if (version == null) {
      return null
    }
    return { type: 'snapshot-ref', resource, version }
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
    case 'canvas':
      return decodeCanvasRevisionEvent(parsed, resource)
    case 'thread-tree':
      return decodeThreadTreeEvent(parsed, resource, name)
    case 'chat-space-tree':
      return name === 'delta' ? decodeChatSpaceTreeDelta(parsed, resource) : decodeChatSpaceTreeSnapshotEvent(parsed, resource)
    case 'interactions':
      return decodeInteractionsChangedEvent(parsed, resource)
    case 'actor-threads':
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
 * 合法，且 cursor 的**出现与否**符合该组合（Canvas 与树事件必带，其余必不带）。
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

/** Canvas 和树事件携带可用于恢复的投影坐标。 */
function eventCarriesCursor(kind: ApplicationEventResource['kind']): boolean {
  return kind === 'canvas' || kind === 'chat-space-tree' || kind === 'thread-tree'
}

/** thread 仅 snapshot|realtime，canvas 仅 revision，其余提示型资源仅 changed。 */
function isEventNameFor(
  resource: ApplicationEventResource,
  name: ApplicationEventName,
): boolean {
  switch (resource.kind) {
    case 'thread':
      return name === 'snapshot' || name === 'realtime'
    case 'canvas':
      return name === 'revision'
    case 'thread-tree':
    case 'chat-space-tree':
      return name === 'snapshot' || name === 'delta'
    default:
      return name === 'changed'
  }
}

export function isThreadSnapshot(value: unknown, threadId: string): value is HarnessThreadSnapshotDTO {
  if (!isRecord(value) || !hasDtoFields<HarnessThreadSnapshotDTO>(value, {
    version: 'required', thread: 'required', activeTurnId: 'optional', currentActorId: 'optional',
    localRuntimeCapabilities: 'optional', baseEntryId: 'required', entries: 'required',
    queuedCommands: 'required', activeAssistantOutput: 'required', generationFailures: 'required',
    toolInvocations: 'required', jobs: 'required', stopReceipts: 'required',
    unconfirmedExecutions: 'required',
  })) {
    return false
  }
  const snapshot = value as unknown as HarnessThreadSnapshotDTO
  return typeof snapshot.version === 'string' && CANONICAL_DECIMAL.test(snapshot.version)
    && isThreadDTO(snapshot.thread, threadId, snapshot.version)
    && (snapshot.activeTurnId == null || isCanonicalUuid(snapshot.activeTurnId))
    && (snapshot.currentActorId == null || isCanonicalUuid(snapshot.currentActorId))
    && (snapshot.localRuntimeCapabilities == null || isLocalRuntimeCapabilities(snapshot.localRuntimeCapabilities))
    && (snapshot.baseEntryId === null || isCanonicalUuid(snapshot.baseEntryId))
    && Array.isArray(snapshot.jobs) && snapshot.jobs.every(isJob)
    && Array.isArray(snapshot.entries)
    && snapshot.entries.every(isThreadSnapshotEntry)
    && Array.isArray(snapshot.queuedCommands)
    && snapshot.queuedCommands.every(isThreadCommand)
    && Array.isArray(snapshot.generationFailures)
    && snapshot.generationFailures.every(isGenerationFailure)
    && Array.isArray(snapshot.toolInvocations)
    && snapshot.toolInvocations.every(isToolInvocation)
    && Array.isArray(snapshot.stopReceipts)
    && snapshot.stopReceipts.every(isStopReceipt)
    && Array.isArray(snapshot.unconfirmedExecutions)
    && snapshot.unconfirmedExecutions.every(isExecutionExit)
    && (snapshot.activeAssistantOutput === null || isActiveAssistantOutput(snapshot.activeAssistantOutput))
}

function isLocalRuntimeCapabilities(value: unknown): boolean {
  return isRecord(value) && hasDtoFields<HarnessLocalRuntimeCapabilitiesDTO>(value, {
    runtime: 'required', version: 'optional', steer: 'required', answer: 'required', compact: 'required',
    nativeAgent: 'required',
  })
    && typeof value.runtime === 'string' && value.runtime.length > 0
    && (value.version == null || (typeof value.version === 'string' && value.version.length > 0))
    && ['steer', 'answer', 'compact', 'nativeAgent'].every((field) => typeof value[field] === 'boolean')
}

function isExecutionSelectionDto(value: unknown): boolean {
  if (!isRecord(value) || !hasDtoFields<HarnessExecutionSelectionDTO>(value, {
    driver: 'required', settings: 'required', modelName: 'required',
  })) {
    return false
  }
  if (typeof value.driver !== 'string' || value.driver.length === 0
    || !isRecord(value.settings) || !nullableString(value.modelName)) {
    return false
  }
  const settings = value.settings
  if (value.driver === 'builtin') {
    return hasExactFields(settings, ['modelId', 'variant'])
      && isCanonicalUuid(settings.modelId)
      && (settings.variant === null || nonBlankString(settings.variant))
  }
  if (value.driver === 'local') {
    const keys = Object.keys(settings)
    return keys.length > 0 && keys.every((key) => key === 'model' || key === 'effort')
      && keys.every((key) => nonBlankString(settings[key]))
  }
  return true
}

function nonBlankString(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0
}

function isBranchSettingsDto(value: unknown): boolean {
  if (!isRecord(value) || !hasDtoFields<HarnessBranchSettingsDTO>(value, {
    agentId: 'required', agentName: 'required', driver: 'required', execution: 'required',
    modelName: 'required', variant: 'required', agentEnvironmentName: 'optional',
  })) {
    return false
  }
  return isCanonicalUuid(value.agentId)
    && nullableString(value.agentName)
    && (value.driver === null || value.driver === 'builtin' || value.driver === 'local')
    && (value.execution === null || isExecutionSelectionDto(value.execution))
    && nullableString(value.modelName)
    && nullableString(value.variant)
    && (value.agentEnvironmentName == null || typeof value.agentEnvironmentName === 'string')
}

function isThreadDTO(value: unknown, threadId: string, version: string): boolean {
  if (!hasDtoFields<HarnessThreadDTO>(value, {
    agentEnvironmentName: 'optional', threadId: 'required', parentThreadId: 'required', name: 'required',
    sessionId: 'required', headEntryId: 'required', rootThreadId: 'required', yoloEnabled: 'required',
    nextCommandSequence: 'required', version: 'required', status: 'required', executionControl: 'required',
    branchSettings: 'required', contextWindow: 'required', createdAt: 'required', updatedAt: 'required',
  }) || !isRecord(value)) {
    return false
  }
  return value.threadId === threadId
    && value.version === version
    && isCanonicalUuid(value.threadId)
    && (value.parentThreadId === null || isCanonicalUuid(value.parentThreadId))
    && isCanonicalUuid(value.sessionId)
    && isCanonicalUuid(value.headEntryId)
    && isCanonicalUuid(value.rootThreadId)
    && typeof value.name === 'string'
    && (value.agentEnvironmentName == null || typeof value.agentEnvironmentName === 'string')
    && typeof value.yoloEnabled === 'boolean'
    && typeof value.nextCommandSequence === 'string'
    && CANONICAL_DECIMAL.test(value.nextCommandSequence)
    && THREAD_RUNTIME_STATUS_VALUES.includes(value.status as (typeof THREAD_RUNTIME_STATUS_VALUES)[number])
    && THREAD_EXECUTION_CONTROL_VALUES.includes(value.executionControl as (typeof THREAD_EXECUTION_CONTROL_VALUES)[number])
    && isBranchSettingsDto(value.branchSettings)
    && (value.contextWindow === null
      || (Number.isSafeInteger(value.contextWindow) && Number(value.contextWindow) > 0))
    && finiteNumber(value.createdAt)
    && finiteNumber(value.updatedAt)
}

function isThreadSnapshotEntry(value: unknown): boolean {
  if (!isRecord(value)) {
    return false
  }
  return hasDtoFields<HarnessSessionEntryDTO>(value, {
    entryId: 'required', sessionId: 'required', parentEntryId: 'required', entryType: 'required',
    payload: 'required', createdAt: 'required', usageCost: 'required',
  })
    && isCanonicalUuid(value.entryId)
    && isCanonicalUuid(value.sessionId)
    && (value.parentEntryId === null || isCanonicalUuid(value.parentEntryId))
    && ENTRY_TYPE_VALUES.includes(value.entryType as (typeof ENTRY_TYPE_VALUES)[number])
    && finiteNumber(value.createdAt)
    && (value.usageCost === null
      || (hasDtoFields<HarnessUsageCostDTO>(value.usageCost, {
        currency: 'required', amount: 'required', estimated: 'required',
      })
        && isRecord(value.usageCost)
        && typeof value.usageCost.currency === 'string'
        && typeof value.usageCost.amount === 'string'
        && typeof value.usageCost.estimated === 'boolean'))
}

function isThreadCommand(value: unknown): boolean {
  return hasDtoFields<HarnessThreadCommandDTO>(value, {
    threadId: 'required', sequence: 'required', type: 'required', state: 'required',
    idempotencyKey: 'required', payload: 'required', cancelledAt: 'required', createdAt: 'required',
  }) && isRecord(value)
    && isCanonicalUuid(value.threadId)
    && typeof value.sequence === 'string' && CANONICAL_DECIMAL.test(value.sequence)
    && THREAD_COMMAND_TYPE_VALUES.includes(value.type as (typeof THREAD_COMMAND_TYPE_VALUES)[number])
    && THREAD_COMMAND_STATE_VALUES.includes(value.state as (typeof THREAD_COMMAND_STATE_VALUES)[number])
    && typeof value.idempotencyKey === 'string'
    && (value.cancelledAt === null || finiteNumber(value.cancelledAt))
    && finiteNumber(value.createdAt)
}

function isGenerationFailure(value: unknown): boolean {
  return hasDtoFields<HarnessGenerationFailureDTO>(value, {
    generationId: 'required', turnStartEntryId: 'required', requestHeadEntryId: 'required',
    attempt: 'required', sequence: 'required', text: 'required', thinking: 'required',
    errorCode: 'required', errorMessage: 'required', failedAt: 'required', retryAt: 'required',
  }) && isRecord(value)
    && isCanonicalUuid(value.generationId)
    && isCanonicalUuid(value.turnStartEntryId)
    && isCanonicalUuid(value.requestHeadEntryId)
    && Number.isSafeInteger(value.attempt) && Number(value.attempt) > 0
    && typeof value.sequence === 'string' && CANONICAL_DECIMAL.test(value.sequence)
    && ['text', 'thinking', 'errorCode', 'errorMessage'].every((key) => typeof value[key] === 'string')
    && finiteNumber(value.failedAt) && finiteNumber(value.retryAt)
}

function isToolInvocation(value: unknown): boolean {
  return hasDtoFields<ToolInvocationDTO>(value, {
    id: 'required', threadId: 'required', turnStartEntryId: 'required', assistantEntryId: 'required',
    callIndex: 'required', status: 'required', attempt: 'required', toolCallId: 'required',
    queuedBehindToolCallId: 'required', toolName: 'required', rendererKey: 'required',
    environmentId: 'required', requiredEnvironmentId: 'required', requiredEnvironmentName: 'required',
    environmentWaitFreshnessAt: 'required', waitingForEnvironment: 'required', argumentsJson: 'required',
    approval: 'required', result: 'required', error: 'required', createdAt: 'required',
    updatedAt: 'required',
  }) && isRecord(value)
    && isCanonicalUuid(value.id) && isCanonicalUuid(value.threadId)
    && isCanonicalUuid(value.turnStartEntryId)
    && isCanonicalUuid(value.assistantEntryId) && Number.isSafeInteger(value.callIndex)
    && TOOL_INVOCATION_STATUS_VALUES.includes(value.status as (typeof TOOL_INVOCATION_STATUS_VALUES)[number])
    && Number.isSafeInteger(value.attempt) && Number(value.attempt) >= 0
    && typeof value.toolCallId === 'string' && nullableString(value.queuedBehindToolCallId)
    && typeof value.toolName === 'string' && typeof value.rendererKey === 'string'
    && nullableUuid(value.environmentId) && nullableUuid(value.requiredEnvironmentId)
    && nullableString(value.requiredEnvironmentName)
    && (value.environmentWaitFreshnessAt === null || finiteNumber(value.environmentWaitFreshnessAt))
    && typeof value.waitingForEnvironment === 'boolean' && typeof value.argumentsJson === 'string'
    && finiteNumber(value.createdAt) && finiteNumber(value.updatedAt)
}

function isStopReceipt(value: unknown): boolean {
  return hasDtoFields<HarnessStoppedThreadReceiptDTO>(value, {
    threadId: 'required', stopRequestId: 'required', stoppedTurnEndEntryId: 'required',
    cancelledCommandCount: 'required', cancelledInputs: 'required',
  }) && isRecord(value)
    && isCanonicalUuid(value.threadId) && isCanonicalUuid(value.stopRequestId)
    && nullableUuid(value.stoppedTurnEndEntryId)
    && Number.isSafeInteger(value.cancelledCommandCount) && Array.isArray(value.cancelledInputs)
    && value.cancelledInputs.every(isCancelledInput)
}

function isCancelledInput(value: unknown): boolean {
  return hasDtoFields<HarnessCancelledInputDTO>(value, {
    sequence: 'required', idempotencyKey: 'required', type: 'required', payload: 'required',
  })
    && isRecord(value)
    && typeof value.sequence === 'string' && CANONICAL_DECIMAL.test(value.sequence)
    && typeof value.idempotencyKey === 'string'
    && THREAD_COMMAND_TYPE_VALUES.includes(value.type as (typeof THREAD_COMMAND_TYPE_VALUES)[number])
}

function isExecutionExit(value: unknown): boolean {
  return hasDtoFields<HarnessExecutionExitDTO>(value, {
    executionId: 'required', kind: 'required', registeredAt: 'required', turnId: 'required',
    actorId: 'required', expectedVersion: 'required',
  })
    && isRecord(value) && isCanonicalUuid(value.executionId)
    && (value.turnId === null || isCanonicalUuid(value.turnId))
    && (value.actorId === null || isCanonicalUuid(value.actorId))
    && typeof value.expectedVersion === 'string' && CANONICAL_DECIMAL.test(value.expectedVersion)
    && EXECUTION_EXIT_KIND_VALUES.includes(value.kind as (typeof EXECUTION_EXIT_KIND_VALUES)[number])
    && finiteNumber(value.registeredAt)
}

function isActiveAssistantOutput(value: unknown): boolean {
  return hasDtoFields<HarnessActiveAssistantOutputDTO>(value, {
    generationId: 'required', turnStartEntryId: 'required', requestHeadEntryId: 'required',
    status: 'required', attempt: 'required', sequence: 'required', contents: 'required', error: 'required',
    resultEntryId: 'required', createdAt: 'required', updatedAt: 'required',
  }) && isRecord(value)
    && isCanonicalUuid(value.generationId) && isCanonicalUuid(value.turnStartEntryId)
    && isCanonicalUuid(value.requestHeadEntryId)
    && GENERATION_STATUS_VALUES.includes(value.status as (typeof GENERATION_STATUS_VALUES)[number])
    && Number.isSafeInteger(value.attempt) && Number(value.attempt) >= 0
    && typeof value.sequence === 'string' && CANONICAL_DECIMAL.test(value.sequence)
    && Array.isArray(value.contents) && value.contents.every(isActiveContent)
    && (value.error === null || (hasExactFields(value.error, ['code', 'message'])
      && isRecord(value.error) && typeof value.error.code === 'string' && typeof value.error.message === 'string'))
    && (value.resultEntryId === null || isCanonicalUuid(value.resultEntryId))
    && finiteNumber(value.createdAt) && finiteNumber(value.updatedAt)
}

function isActiveContent(value: unknown): boolean {
  if (!isRecord(value) || !hasOnlyFields(value, ['type', 'text', 'tool'])) return false
  if (value.type === 'text' || value.type === 'thinking') {
    return typeof value.text === 'string' && (value.tool == null)
  }
  if (value.type !== 'tool' || value.text != null || !isRecord(value.tool)) return false
  const tool = value.tool
  return hasDtoFields<HarnessActiveToolDTO>(tool, {
    toolCallId: 'required', toolName: 'required', rendererKey: 'required', argumentsJson: 'required',
    status: 'required', resultText: 'required', detailsJson: 'required',
  })
    && ['toolCallId', 'toolName', 'rendererKey', 'argumentsJson', 'detailsJson'].every((key) => typeof tool[key] === 'string')
    && (tool.status === null || TOOL_RESULT_STATUS_VALUES.includes(tool.status as typeof TOOL_RESULT_STATUS_VALUES[number]))
    && nullableString(tool.resultText)
}

function isJob(value: unknown): boolean {
  if (!isRecord(value) || !hasDtoFields<HarnessJobDTO>(value, {
    jobId: 'required', kind: 'required', status: 'required', title: 'required', toolCallId: 'required',
    agent: 'required', model: 'required', activity: 'required', waitingJobs: 'required', turns: 'required',
    toolCalls: 'required', childThreadId: 'required', startedAt: 'required', deadlineAt: 'required',
    stoppable: 'required',
  })) return false
  return typeof value.jobId === 'string' && typeof value.title === 'string'
    && JOB_KIND_VALUES.includes(value.kind as typeof JOB_KIND_VALUES[number])
    && JOB_STATUS_VALUES.includes(value.status as typeof JOB_STATUS_VALUES[number])
    && ['toolCallId', 'agent', 'model', 'activity'].every((key) => nullableString(value[key]))
    && ['waitingJobs', 'turns', 'toolCalls'].every((key) => value[key] === null || (Number.isSafeInteger(value[key]) && Number(value[key]) >= 0))
    && nullableUuid(value.childThreadId) && finiteNumber(value.startedAt)
    && (value.deadlineAt === null || finiteNumber(value.deadlineAt)) && typeof value.stoppable === 'boolean'
}

function finiteNumber(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value)
}

function nullableString(value: unknown): boolean {
  return value === null || typeof value === 'string'
}

function nullableUuid(value: unknown): boolean {
  return value === null || isCanonicalUuid(value)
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

function decodeCanvasRevisionEvent(
  parsed: Record<string, unknown>,
  resource: ApplicationEventResource & { kind: 'canvas' },
): ApplicationEventServerMessage | null {
  const revision = parseSingleCursorField(parsed.data, 'revision')
  // durable 事件必带 canonical cursor（envelope 已保证出现），且与 data.revision 完全相等。
  if (revision == null || parsed.cursor !== revision) {
    return null
  }
  return { type: 'event', resource, name: 'revision', data: { revision }, cursor: revision }
}

function decodeChatSpaceTreeDelta(
  parsed: Record<string, unknown>,
  resource: Extract<ApplicationEventResource, { kind: 'chat-space-tree' }>,
): ApplicationEventServerMessage | null {
  const data = parsed.data
  if (!isRecord(data) || !hasExactFields(data, ['fromCursor', 'groups', 'items', 'removedGroupIds', 'removedItemIds'])) return null
  const cursor = parseCursor(parsed.cursor)
  const fromCursor = parseCursor(data.fromCursor)
  const { removedGroupIds, removedItemIds } = data
  const tree = { treeVersion: cursor, groups: data.groups, items: data.items }
  if (cursor == null || fromCursor == null || BigInt(cursor) <= BigInt(fromCursor) || !isChatSpaceTree(tree)
    || !isUuidList(removedGroupIds) || !isUuidList(removedItemIds)) return null
  return { type: 'event', resource, name: 'delta', cursor, data: { fromCursor, groups: tree.groups, items: tree.items, removedGroupIds, removedItemIds } }
}

function isUuidList(value: unknown): value is string[] {
  return Array.isArray(value) && value.every(isCanonicalUuid) && new Set(value).size === value.length
}
function decodeChatSpaceTreeSnapshotEvent(
  parsed: Record<string, unknown>,
  resource: ApplicationEventResource & { kind: 'chat-space-tree' },
): ApplicationEventServerMessage | null {
  if (!isChatSpaceTree(parsed.data)) {
    return null
  }
  const cursor = parseCursor(parsed.cursor)
  if (cursor == null || cursor !== parsed.data.treeVersion) {
    return null
  }
  return { type: 'event', resource, name: 'snapshot', data: parsed.data, cursor }
}

function isChatSpaceTree(value: unknown): value is ChatSpaceTreeDTO {
  if (!isRecord(value) || !hasExactFields(value, ['treeVersion', 'groups', 'items'])
    || typeof value.treeVersion !== 'string' || !CANONICAL_DECIMAL.test(value.treeVersion)
    || !Array.isArray(value.groups) || !Array.isArray(value.items)) {
    return false
  }
  return value.groups.every(group => isRecord(group)
    && hasOnlyFields(group, ['id', 'parentId', 'name', 'position'])
    && isCanonicalUuid(group.id)
    && (group.parentId == null || isCanonicalUuid(group.parentId))
    && typeof group.name === 'string'
    && Number.isSafeInteger(group.position))
    && value.items.every(item => isRecord(item)
      && hasOnlyFields(item, ['id', 'groupId', 'position', 'kind', 'harnessSessionId', 'canvasId', 'canvasTitle', 'sessionTitle', 'branches', 'environmentId', 'cwd', 'createdByUserId'])
      && isCanonicalUuid(item.id)
      && (item.groupId == null || isCanonicalUuid(item.groupId))
      && Number.isSafeInteger(item.position)
      && (item.kind === 'SESSION' || item.kind === 'CANVAS')
      && (item.harnessSessionId == null || isCanonicalUuid(item.harnessSessionId))
      && (item.canvasId == null || isCanonicalUuid(item.canvasId))
      && (item.canvasTitle == null || typeof item.canvasTitle === 'string')
      && (item.sessionTitle == null || typeof item.sessionTitle === 'string')
      && (item.branches == null || (Array.isArray(item.branches) && item.branches.every(branch =>
        isRecord(branch) && hasExactFields(branch, ['id', 'title'])
          && isCanonicalUuid(branch.id) && typeof branch.title === 'string')))
      && (item.environmentId == null || isCanonicalUuid(item.environmentId))
      && (item.cwd == null || typeof item.cwd === 'string')
      && isCanonicalUuid(item.createdByUserId))
}

function isTreeCursor(value: unknown): value is string {
  return typeof value === 'string' && /^[0-9a-f]{64}$/.test(value)
}

function decodeThreadTreeEvent(
  parsed: Record<string, unknown>,
  resource: Extract<ApplicationEventResource, { kind: 'thread-tree' }>,
  name: ApplicationEventName,
): ApplicationEventServerMessage | null {
  const { data, cursor } = parsed
  if (!isTreeCursor(cursor) || !isRecord(data) || !Array.isArray(data.nodes) || !data.nodes.every(isThreadTreeNode)) return null
  if (name === 'snapshot' && hasExactFields(data, ['nodes'])) {
    return { type: 'event', resource, name, cursor, data: { nodes: data.nodes } }
  }
  if (name === 'delta' && hasExactFields(data, ['fromCursor', 'nodes', 'removedThreadIds'])
    && isTreeCursor(data.fromCursor) && data.fromCursor !== cursor && isUuidList(data.removedThreadIds)) {
    return { type: 'event', resource, name, cursor, data: { fromCursor: data.fromCursor, nodes: data.nodes, removedThreadIds: data.removedThreadIds } }
  }
  return null
}

function isThreadTreeNode(value: unknown): value is HarnessThreadTreeNodeDTO {
  if (!isRecord(value)) {
    return false
  }
  return hasDtoFields<HarnessThreadTreeNodeDTO>(value, {
    agentEnvironmentName: 'optional', threadId: 'required', headEntryId: 'required', version: 'required',
    currentActorId: 'required', kind: 'required', parentThreadId: 'required', name: 'required',
    agentId: 'required', agentName: 'required', driver: 'required', execution: 'required', modelName: 'required',
    variant: 'required', status: 'required', executionControl: 'required',
    turnCount: 'required', toolCallCount: 'required', outcome: 'required', updatedAt: 'required',
  })
    && isCanonicalUuid(value.threadId)
    && isCanonicalUuid(value.headEntryId)
    && parseCursor(value.version) != null
    && (value.currentActorId === null || isCanonicalUuid(value.currentActorId))
    && (value.parentThreadId === null || isCanonicalUuid(value.parentThreadId))
    && THREAD_KIND_VALUES.includes(value.kind as HarnessThreadTreeNodeDTO['kind'])
    && typeof value.name === 'string'
    && isCanonicalUuid(value.agentId)
    && nullableString(value.agentName)
    && (value.driver === null || value.driver === 'builtin' || value.driver === 'local')
    && (value.agentEnvironmentName == null || typeof value.agentEnvironmentName === 'string')
    && (value.execution === null || isExecutionSelectionDto(value.execution))
    && nullableString(value.modelName)
    && nullableString(value.variant)
    && THREAD_RUNTIME_STATUS_VALUES.includes(value.status as HarnessThreadTreeNodeDTO['status'])
    && THREAD_EXECUTION_CONTROL_VALUES.includes(
      value.executionControl as HarnessThreadTreeNodeDTO['executionControl'],
    )
    && Number.isSafeInteger(value.turnCount)
    && Number.isSafeInteger(value.toolCallCount)
    && (value.outcome === null
      || TURN_END_OUTCOME_VALUES.includes(
        value.outcome as NonNullable<HarnessThreadTreeNodeDTO['outcome']>,
      ))
    && typeof value.updatedAt === 'number'
    && Number.isFinite(value.updatedAt)
}

function decodeListChangedEvent(
  parsed: Record<string, unknown>,
  resource: ApplicationEventResource & { kind: 'environments' | 'actor-threads' },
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
  const rootThreadId = parseSingleUuidField(parsed.data, 'rootThreadId')
  if (rootThreadId == null) {
    return null
  }
  return { type: 'event', resource, name: 'changed', data: { rootThreadId } }
}

/** 只允许声明过的字段；多余/未知字段拒绝。 */
function hasOnlyFields(
  value: Record<string, unknown>,
  fields: readonly string[],
): boolean {
  return Object.keys(value).every((key) => fields.includes(key))
}

function parseResource(value: unknown): ApplicationEventResource | null {
  if (!isRecord(value) || typeof value.kind !== 'string') {
    return null
  }
  if (value.kind === 'actor-threads' || value.kind === 'interactions' || value.kind === 'environments' || value.kind === 'chat-spaces') {
    return hasExactFields(value, ['kind']) ? { kind: value.kind } : null
  }
  if (
    (value.kind !== 'thread' && value.kind !== 'canvas' && value.kind !== 'thread-tree' && value.kind !== 'chat-space' && value.kind !== 'chat-space-tree')
    || !hasExactFields(value, ['kind', 'id'])
    || !isCanonicalUuid(value.id)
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
    || kind === 'environments'
    || kind === 'chat-space'
    || kind === 'chat-spaces'
  )
}

function isEventName(value: unknown): value is ApplicationEventName {
  return value === 'realtime'
    || value === 'changed'
    || value === 'revision'
    || value === 'snapshot'
    || value === 'delta'
}

function parseCursor(value: unknown): ApplicationEventCursor | null {
  return typeof value === 'string' && CANONICAL_DECIMAL.test(value) ? value : null
}

/** revision 只接受正 canonical 十进制，且必须不超过有符号 64 位上限。 */
function parseRevision(value: unknown): ApplicationEventRevision | null {
  if (typeof value !== 'string' || !CANONICAL_POSITIVE_DECIMAL.test(value)) {
    return null
  }
  if (
    value.length > MAX_SIGNED_LONG_DECIMAL.length
    || (value.length === MAX_SIGNED_LONG_DECIMAL.length && value > MAX_SIGNED_LONG_DECIMAL)
  ) {
    return null
  }
  return value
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

/** durable version 事件的精确 data：单字段对象且字段值为 canonical 十进制字符串。 */
function parseSingleCursorField(
  data: unknown,
  key: 'version' | 'revision',
): ApplicationEventCursor | null {
  if (!isRecord(data) || Object.keys(data).length !== 1) {
    return null
  }
  return parseCursor(data[key])
}

function parseSingleUuidField(data: unknown, key: 'projectId' | 'rootThreadId'): string | null {
  if (!hasExactFields(data, [key])) {
    return null
  }
  const value = (data as Record<string, unknown>)[key]
  return parseUuid(value)
}

function parseUuid(value: unknown): string | null {
  return isCanonicalUuid(value) ? value : null
}

function hasExactFields(value: unknown, fields: readonly string[]): boolean {
  return (
    isRecord(value) && Object.keys(value).length === fields.length && hasOnlyFields(value, fields)
  )
}

/** 契约类型的字段清单：契约增减字段或改变可选性时，清单不同步则编译失败。 */
type DtoFields<T> = { [K in keyof T]-?: object extends Pick<T, K> ? 'optional' : 'required' }

/** 只接受契约声明的字段，且必需字段齐全。 */
function hasDtoFields<T>(value: unknown, fields: DtoFields<T>): boolean {
  return isRecord(value)
    && hasOnlyFields(value, Object.keys(fields))
    && Object.entries(fields).every(([field, presence]) => presence === 'optional' || Object.hasOwn(value, field))
}
