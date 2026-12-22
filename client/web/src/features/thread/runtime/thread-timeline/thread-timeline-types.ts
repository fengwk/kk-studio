import type { JobReceipt } from './job-facts'
import type { NativeToolDetails } from './native-tool'
import type { EditReview } from '@/features/thread/runtime/state/mutation-review'
import type { ImageInputTier } from '@/shared/api/contracts/ai-runtime'

type DialogueRole =
  | 'user'
  | 'assistant'
  | 'tool'
  | 'meta'
  | 'entry'
  | 'model_attempt_failure'
type DialogueStatus = 'streaming' | 'done' | 'error'
export type ToolAttachmentType = 'image' | 'audio' | 'video' | 'file'
/** 控制面/回合摘要等特殊消息，与 user/assistant/tool 正文区分 */
type MetaMessageKind = 'turn_usage'
/** Durable Entry 的非对话审计事件；未知值也必须留在时间线中。 */
type EntryEventKind =
  | 'process_notice'
  | 'system'
  | 'root'
  | 'settings_change'
  | 'invalid_settings'
  | 'notification'
  | 'fork'
  | 'compaction'
  | 'compaction_separator'
  | 'empty_message'
  | 'unsupported_message'
  | 'unknown_entry'

/**
 * 读取投影的估算费用：currency 与后端按当前目录价格计算的精确十进制文本 amount。
 * 它不是历史 payload 事实，前端只做精确求和与格式化，绝不自行定价。
 */
export interface UsageCost {
  currency: string
  amount: string
  estimated?: boolean
}

/**
 * 已关闭 Turn 或 branch 的 provider usage；reasoning 是 output 的子集，不可重复累加。
 * input、output、cacheRead、cacheWrite 允许为 nullable（null 表示未知）。
 * reasoning 与 providerTotal 为 nullable（null 表示未知/未提供）。
 * cost 是读取投影（null 表示未定价/不适用/未知），只累加已知部分，跨币种分别列出。
 */
export interface TurnUsage {
  contextWindow?: number | null
  missingSteps?: number
  excludesJobs?: boolean
  costs?: UsageCost[]

  input: number | null
  output: number | null
  cacheRead: number | null
  cacheWrite: number | null
  reasoning: number | null
  providerTotal: number | null
  cost: UsageCost | null
  /** 解码输出 token 数（outputTokens，已含 reasoning），用于与 decodeDurationMillis 配对计算 tok/s */
  decodeTokens?: number | null
  /** 解码耗时（毫秒），严格有限正值，来自 assistantMetadata.decodeDurationMillis */
  decodeDurationMillis?: number | null
  /** 最新一次成功模型调用的已知上下文输入估计 (input + cacheRead + cacheWrite) */
  contextInputTokens?: number | null
}

export interface ToolAttachment {
  type: ToolAttachmentType
  name: string
  mime: string
  /** 稳定 URI（data:/http:/https:/...）；自身始终不是 base64 负载。 */
  data: string
  preview?: string
  size?: number | null
  sha256?: string | null
  /** 共享存储的持久资源 id（RESOURCE parts）；URL 仅在渲染时通过 storage service 解析。 */
  blobId?: string
  tempReceiptId?: string
}

/** 由 ToolInvocation approval 投影得到的、未决/已决的 Tool 审批状态。 */
export interface ToolApprovalState {
  required: boolean
  decision: 'ALLOWED' | 'DENIED' | null
  decisionId: string | null
  reason: string | null
  editReview?: EditReview | null
}

/**
 * 工具结果的有序内容。
 *
 * 保持模型产出的类型与顺序：Text 忠实展示、JSON 格式化、Resource 按权威 MIME 渲染；
 * 展示层不得把它们压平成「全部文本 + 全部附件」。空文本与非法资源在投影时丢弃。
 */
export type ToolContent =
  | { type: 'text'; text: string }
  | { type: 'json'; value: unknown }
  | { type: 'resource'; attachment: ToolAttachment }

interface BaseDialogueMessage {
  id: string
  role: DialogueRole
  subjectEntryId: string | null
  /** epoch 毫秒。 */
  createdAt: number
  status?: DialogueStatus
}

export type DialogueContent =
  | { type: 'text'; text: string }
  | { type: 'resource'; attachment: ToolAttachment; imageTier?: ImageInputTier }

export interface TextDialogueMessage extends BaseDialogueMessage {
  role: 'user' | 'assistant'
  text: string
  /**
   * 用户消息的有序内容块；存在时作为展示事实源，text 仅用于摘要。
   * 资源 URL 只在渲染时通过 storage service 解析。
   */
  contents?: DialogueContent[]
  // 可选的 assistant 思考文本。仅在本次 attempt 中 assistant 确实产生过思考时存在；
  // 纯文本响应及非 assistant 角色不会出现该字段。
  thinking?: string
  /**
   * 表示该 assistant 回合被用户通过 /stop 显式中断：其 text/thinking 反映的是
   * 停止那一刻的 snapshot，刷新后仍可见，但 UI 应当展示 "已停止" 标识，
   * 并抑制 realtime overlay。
   */
  aborted?: boolean
  metadata?: Record<string, unknown>
  /** Server-projected Local facts; never reconstructed from the private MESSAGE payload. */
}

/** Model attempt 失败审计：partial 与具体错误分离，避免把 partial 当成错误 raw text。 */
export interface ModelAttemptFailureDialogueMessage extends BaseDialogueMessage {
  role: 'model_attempt_failure'
  /** 本地步骤错误不对应任何模型请求，为 null。 */
  attempt: number | null
  /** bigint-safe 的 canonical 非负十进制 sequence。 */
  sequence: string
  text: string
  thinking: string
  errorCode: string
  errorMessage: string
  /** epoch 毫秒。 */
  failedAt: number
  /** 下一次尝试的 epoch 毫秒；没有后续重试时为 null。 */
  retryAt: number | null
  /** 活动态为 attempt + 1；terminal ASSISTANT_ERROR 没有后续重试。 */
  nextAttempt: number | null
  /** 活动 snapshot 的稳定 generation 身份；durable Entry 不携带这些字段。 */
  generationId?: string
  turnStartEntryId?: string
  requestHeadEntryId?: string
}

export interface ToolDialogueMessage extends BaseDialogueMessage {
  role: 'tool'
  rendererKey: string
  phase: 'call' | 'result'
  toolCallId: string
  toolName: string
  arguments: string
  /** result 阶段的有序结果内容；call 阶段为空数组。 */
  contents: ToolContent[]
  details?: Record<string, unknown>
  native?: NativeToolDetails
  status?: DialogueStatus
  errorMessage?: string
  /** Structured ToolInvocationError kind, retained to render specific recovery UX. */
  errorKind?: string
  /** 同批同文件最近前序调用的 toolCallId（API 静态排序投影）。 */
  queuedBehindToolCallId?: string | null
  /** 当前视图中前序调用仍未结束时为 true。 */
  queuedBehindToolCallUnfinished?: boolean
  /** 持久结果到达之前的瞬态有序内容；只有 text/json（runtime 禁止 partial 携带 Resource）。 */
  partialContents?: ToolContent[]
  partialErrorText?: string
  /** 持有此次调用持久状态（approval/partial）的 ToolInvocation id。 */
  invocationId?: string
  /** 原始 durable 状态；缺失时只是模型生成的调用，并非已经执行。 */
  invocationStatus?: string
  /** Frozen binding/routing Environment id from ToolInvocationDTO (not Work affinity). */
  environmentId?: string | null
  requiredEnvironmentId?: string | null
  waitingForEnvironment?: boolean
  requiredEnvironmentName?: string | null
  environmentWaitFreshnessAt?: number | null
  /** 该 Tool 归属的 Thread id（用于归属解析）。 */
  threadId?: string
  /** task invocation 创建的子 Thread；在结果回执物化前用于查看执行。 */
  childThreadId?: string | null
  /** 投影的审批状态（当 tool invocation 不带审批时为 null）。 */
  approval?: ToolApprovalState
  /** 经权威审查产生的真实 diff（来源自 approval.editReview 或终态 result details.editReview/writeReview）。 */
  editReview?: EditReview | null
  /**
   * 一次工具调用的严格身份：`${assistantEntryId}:${callIndex}`。
   * 相同 toolCallId 可以出现在不同 assistant Entry 上，配对和去重必须使用该身份。
   */
  callIdentity?: string
  /** React identity shared by a model draft and its materialized call; not used to pair results. */
  cardKey?: string
}

export interface MetaDialogueMessage extends BaseDialogueMessage {
  role: 'meta'
  kind: MetaMessageKind
  text: string
  stepLabel?: string
  /** TURN_END 后发射的类型化 usage；Branch Usage 只聚合该字段。无 usage 的纯回合结束 footer 不带该字段。 */
  turnUsage?: TurnUsage
  /**
   * 该回合真正关闭它的 TURN_END Entry id；由 TURN_END 绑定方填写。
   * 存在即表示为一次已关闭回合的 footer：无 usage 也必须展示结束信息与分支入口。
   */
  endEntryId?: string | null
  /** 可选结构化字段（token/费用等），便于以后扩展 */
  details?: Record<string, unknown>
}

/**
 * NOTIFICATION Entry 的权威 kind 与来源。kind 保留后端原文，未知值不得被假定为子代理结果。
 */
export interface EntryNotification {
  job: JobReceipt | null
  kind: string
  sourceThreadId: string | null
}

/**
 * FORK Entry 的来源事实：mode 为 BRANCH 或 SESSION，sourceEntryId 为切点 Entry，
 * sourceThreadId 仅在 SESSION fork 时非 null。
 */
interface EntryFork {
  mode: string
  sourceEntryId: string | null
  sourceThreadId: string | null
}

/** 压缩卡的四个持久状态：只由压缩回合的真实 Entry 事实推导。 */
export type CompactionCardState = 'running' | 'compacted' | 'failed' | 'stopped'

/**
 * 主 Thread 压缩回合的持久事实投影。
 *
 * childThreadId 与 cutEntryId 来自 TURN_START.compaction；errorCode 来自回合内
 * ASSISTANT_ERROR 的稳定错误码；成功摘要正文仍是 COMPACTION Entry 的逐字文本。
 */
export interface CompactionCardFact {
  state: CompactionCardState
  childThreadId: string | null
  cutEntryId: string | null
  errorCode: string | null
}

interface EntryEventBase extends BaseDialogueMessage {
  role: 'entry'
  title: string
  text: string
}

/** 只陈述自身事实的审计 Entry（会话起点、设置变更、未知/不支持内容等）。 */
export interface EntryAuditMessage extends EntryEventBase {
  systemContext?: { sessionId: string; baseline: boolean; sections: { name: string; bytes: number }[]; removedSections: string[]; addedTools: number; removedTools: number }

  kind: Exclude<EntryEventKind, 'notification' | 'fork' | 'compaction'>
}

/** NOTIFICATION Entry：kind 与来源保留原文，原始 payload 不再进入会话时间线。 */
export interface EntryNotificationMessage extends EntryEventBase {
  kind: 'notification'
  notification: EntryNotification
}

/** FORK Entry：真实复制模式与来源切点。 */
export interface EntryForkMessage extends EntryEventBase {
  kind: 'fork'
  fork: EntryFork
}

/** 压缩卡：回合事实由压缩回合投影始终填满。 */
export interface EntryCompactionMessage extends EntryEventBase {
  kind: 'compaction'
  compaction: CompactionCardFact
}

/**
 * 持久 Entry 的独立投影，其语义并非对话回合。
 *
 * 让该形态独立于 Harness DTO，可被任何能提供稳定 timeline 契约的调用方复用 transcript。
 * 三种携带结构化事实的 Entry 各自成一支，消费方按 kind 收窄后直接读取事实。
 */
export type EntryEventDialogueMessage =
  | EntryAuditMessage
  | EntryNotificationMessage
  | EntryForkMessage
  | EntryCompactionMessage

export type DialogueMessage =
  | TextDialogueMessage
  | ModelAttemptFailureDialogueMessage
  | ToolDialogueMessage
  | MetaDialogueMessage
  | EntryEventDialogueMessage

/** 一次工具调用的严格身份。相同 toolCallId 跨 assistant Entry 时不能共用。 */
export function toolCallIdentity(assistantEntryId: string, callIndex: number): string {
  return `${assistantEntryId}:${callIndex}`
}

export function modelToolCardKey(requestHeadEntryId: string, attempt: number, index: number): string {
  return `model-tool:${requestHeadEntryId}:${attempt}:${index}`
}

/**
 * 判断 call/result 是否同一次调用。
 * 任一侧带 callIdentity 时必须精确相同，并同时匹配 toolCallId 与 rendererKey。
 * 便携 panel 双方都没有身份时，才按 toolCallId + rendererKey 配对。
 */
export function sameToolCall(
  left: Pick<ToolDialogueMessage, 'callIdentity' | 'toolCallId' | 'rendererKey'>,
  right: Pick<ToolDialogueMessage, 'callIdentity' | 'toolCallId' | 'rendererKey'>,
): boolean {
  if (left.callIdentity || right.callIdentity) {
    return left.callIdentity === right.callIdentity
      && left.toolCallId === right.toolCallId
      && left.rendererKey === right.rendererKey
  }
  return Boolean(left.toolCallId)
    && left.toolCallId === right.toolCallId
    && left.rendererKey === right.rendererKey
}

/** 在持久 transcript 之外展示的 QUEUED mailbox 命令；sequence 保持十进制字符串。 */
export interface QueuedThreadMessage {
  /** 稳定客户端幂等键（DTO idempotencyKey）；也是 UI 渲染 key。 */
  idempotencyKey: string
  role: 'user'
  text: string
  /** 原始文本与资源的有序展示投影；资源保留 blobId，不提前解析 URL。 */
  contents?: DialogueContent[]
  sequence: string
}

export interface ThreadTimeline {
  messages: DialogueMessage[]
  /** 在持久 transcript 之外展示的可编辑 QUEUED USER_MESSAGE 命令。 */
  queuedMessages: QueuedThreadMessage[]
  /** 当 mailbox 中仍有排队的人类输入（USER_MESSAGE）时为 true。 */
  hasPendingInputs: boolean
  /** 未关闭的压缩卡已表达当前工作阶段。 */
  compactionInProgress: boolean
}

/** Portable Thread Panel 消费的结构化模型请求 Debug 投影；不依赖 API DTO。 */
export interface ThreadModelRequestDebugData {
  kind: string
  generatedAt: number
  model: {
    modelName: string
    variant?: string | null
  }
  environmentName: string | null
  systemInstruction: string
  tools: ThreadModelRequestDebugTool[]
  subagents: ThreadModelRequestDebugSubagent[]
  cacheControl: ThreadModelRequestDebugCacheControl | null
  planningError: string | null
  frozenInvocation: ThreadModelRequestDebugFrozenInvocation | null
  historySummary?: unknown
}

export interface ThreadModelRequestDebugTool {
  name: string
  description: string
  inputSchema: unknown
  environmentSupport: 'NONE' | 'ROUTED' | 'REQUIRED'
  provenance: string
}

export interface ThreadModelRequestDebugSubagent {
  name: string
  description: string
  tools: string[]
  skills: string[]
  subagents: string[]
  configuration: unknown
}

interface ThreadModelRequestDebugCacheControl {
  retention: string
  key: string | null
}

interface ThreadModelRequestDebugFrozenInvocation {
  kind: string
  /** Builtin generation 的稳定身份（canonical UUID string）。 */
  generationId: string
  /** 冻结请求所属 generation 的 attempt。 */
  attempt: number
  requestJson: string
}

/**
 * Portable Thread Panel 消费的请求预览投影；不依赖 API DTO。
 * 仅展示从已记录历史派生的结构摘要。
 */
export interface ThreadProviderRequestPreviewData {
  kind: 'HISTORICAL_REQUEST_PREVIEW'
  providerType?: string | null
  modelName?: string | null
  bodyByteSize: number
  bodyJson: string
  sourceHeadEntryId?: string | null
  generatedAt: number
  notice?: string | null
}
