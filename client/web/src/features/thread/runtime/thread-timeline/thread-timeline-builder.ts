import { projectLiveNativeTools } from './live-native-tools'
import { asRecord } from '@/features/thread/runtime/thread-timeline/payload-json'
import { getString } from '@/shared/lib/value'
import type {
  RealtimeModelStream,
} from '@/features/thread/runtime/thread-realtime/model-stream'
import type {
  RealtimeToolStream,
} from '@/features/thread/runtime/thread-realtime/tool-stream'
import {
  modelToolCardKey,
  type DialogueMessage,
  type QueuedThreadMessage,
  type ThreadTimeline,
} from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import {
  projectDurableEntry,
  type EntryProjectionContext,
} from '@/features/thread/runtime/thread-timeline/entry-projection'
import {
  beginCompactionTurn,
  closeCompactionTurn,
  latestRetainedAnchor,
  projectCompactionSeparator,
  recordCompactionTurnEntry,
  type CompactionTurnProjection,
} from '@/features/thread/runtime/thread-timeline/compaction-turn'
import { indexDurableTools, projectInvocationOverlays } from '@/features/thread/runtime/thread-timeline/invocation-overlay-projection'
import { projectGenerationFailures } from '@/features/thread/runtime/thread-timeline/failure-projection'
import {
  isProjectableGenerationFailure,
  projectModelStream,
} from '@/features/thread/runtime/thread-timeline/model-stream-projection'
import { extractQueuedMessage } from '@/features/thread/runtime/thread-timeline/queued-message-projection'
import type {
  HarnessActiveAssistantOutputDTO,
  HarnessGenerationFailureDTO,
  HarnessSessionEntryDTO,
  HarnessThreadCommandDTO,
  ToolInvocationDTO,
} from '@/shared/api/generated/contracts'

/**
 * Thread transcript 投影：
 * 持久路径的 Entries 是 transcript 的唯一权威来源；
 * 仅 QUEUED USER_MESSAGE 命令会作为可编辑的装饰性 overlay 渲染；NOTIFICATION 等系统事实
 * 与 CUSTOM_MESSAGE 编排产物只出现在持久 transcript 中，不进入可编辑队列、草稿与上下键历史；
 * 活动 generation 的 typed activeAssistantOutput 以及 ToolInvocation 的 partial，作为
 * 瞬态 overlay 渲染，直到对应的持久 Entry 到达为止。
 */
export function buildThreadTimeline(
  entries: HarnessSessionEntryDTO[],
  queuedCommands: HarnessThreadCommandDTO[],
  toolInvocations: ToolInvocationDTO[],
  modelStream: RealtimeModelStream | null = null,
  toolStreams: ReadonlyMap<string, RealtimeToolStream> | null = null,
  generationFailures: readonly HarnessGenerationFailureDTO[] = [],
  activeAssistantOutput: HarnessActiveAssistantOutputDTO | null = null,
  contextWindow: number | null = null,
): ThreadTimeline {
  return overlayThreadTimeline(prepareThreadTimeline(entries, contextWindow), queuedCommands,
    toolInvocations, modelStream, toolStreams, generationFailures, activeAssistantOutput)
}

export function prepareThreadTimeline(entries: HarnessSessionEntryDTO[], contextWindow: number | null) {
  const messages: DialogueMessage[] = []
  // Turn usage 挂起上下文：summary 在相应 TURN_END 之后投影。
  const projectionContext: EntryProjectionContext = {
    pendingTurnSummary: null,
    lastSettings: null,
    contextWindow,
  }
  const durableToolArguments = new Map<string, string[]>()
  const summary = projectDurableEntries(entries, messages, durableToolArguments, projectionContext)
  const entriesById = new Map(entries.map((entry) => [entry.entryId, entry]))
  assignDurableToolCardKeys(entriesById, messages)
  return { messages, summary, entriesById, tools: indexDurableTools(messages) }
}

export function overlayThreadTimeline(
  history: ReturnType<typeof prepareThreadTimeline>,
  queuedCommands: HarnessThreadCommandDTO[],
  toolInvocations: ToolInvocationDTO[],
  modelStream: RealtimeModelStream | null,
  toolStreams: ReadonlyMap<string, RealtimeToolStream> | null,
  generationFailures: readonly HarnessGenerationFailureDTO[],
  activeAssistantOutput: HarnessActiveAssistantOutputDTO | null,
): ThreadTimeline {
  const { summary, tools, entriesById } = history
  const messages = history.messages.slice()
  const tail: DialogueMessage[] = []
  const queuedMessages = projectQueuedMessages(queuedCommands)

  projectInvocationOverlays(
    messages,
    tools,
    toolInvocations,
    toolStreams,
    toolInvocations[0]?.threadId,
  )

  if (!summary.latestTurnIsCompaction) {
    projectGenerationFailures(tail, generationFailures, activeAssistantOutput)
    const streamAttemptFailed = isStreamAttemptFailed(modelStream, generationFailures)
    if (modelStream != null) {
      projectModelStream(tail, modelStream, streamAttemptFailed, activeAssistantOutput, tools.cardKeys)
    }
  }

  if (!activeAssistantOutput?.resultEntryId || !entriesById.has(activeAssistantOutput.resultEntryId)) {
    projectLiveNativeTools(tail, activeAssistantOutput, tools.cardKeys)
  }
  messages.push(...tail)

  return {
    messages,
    queuedMessages,
    hasPendingInputs: queuedMessages.length > 0,
    compactionInProgress: summary.compactionInProgress,
  }
}

/** A model result is appended to the request head through its materialized failed attempts. */
function assignDurableToolCardKeys(entriesById: ReadonlyMap<string, HarnessSessionEntryDTO>, messages: DialogueMessage[]) {
  const nextIndex = new Map<string, number>()
  for (const message of messages) {
    if (message.role !== 'tool' || message.phase !== 'call' || message.cardKey || !message.subjectEntryId) {
      continue
    }
    const entryId = message.subjectEntryId
    const index = nextIndex.get(entryId) ?? 0
    nextIndex.set(entryId, index + 1)
    let head = entriesById.get(entryId)?.parentEntryId
    let attempt = 1
    while (head && entriesById.get(head)?.entryType === 'MODEL_ATTEMPT_FAILURE') {
      head = entriesById.get(head)?.parentEntryId
      attempt += 1
    }
    if (head) {
      message.cardKey = modelToolCardKey(head, attempt, index)
    }
  }
}

interface DurableProjectionSummary {
  /** 最新区间是否压缩协调区间：压缩进行中的失败/流式 overlay 不进入对话视图。 */
  latestTurnIsCompaction: boolean
  compactionInProgress: boolean
}

interface OpenCompactionSpan {
  startEntryId: string
  /** SUMMARY 协调区间投影独立压缩卡；NATIVE 区间只保留事实，不伪造摘要卡。 */
  card: CompactionTurnProjection | null
}

/**
 * 顺序投影 durable Entries：压缩卡在一开始（COMPACTION_START）出现、区间内事实在 COMPACTION_END
 * 关闭时定稿；协调区间不产出 TURN_END 页脚或模型回合 overlay，其余 Entry 走通用 durable 投影。
 */
function projectDurableEntries(
  entries: readonly HarnessSessionEntryDTO[],
  messages: DialogueMessage[],
  durableToolArguments: Map<string, string[]>,
  projectionContext: EntryProjectionContext,
): DurableProjectionSummary {
  let latestTurnIsCompaction = false
  let openSpan: OpenCompactionSpan | null = null
  // 最新成功压缩的保留段起点：分隔线只出现一次，且在首条保留 Entry 之前。
  const retainedAnchor = latestRetainedAnchor(entries)
  let separatorPending = retainedAnchor != null

  for (const entry of entries) {
    if (
      separatorPending
      && retainedAnchor != null
      && entry.entryId === retainedAnchor.beforeEntryId
    ) {
      messages.push(projectCompactionSeparator(retainedAnchor.cutEntryId, entry.createdAt))
      separatorPending = false
    }
    if (entry.entryType === 'COMPACTION_START') {
      latestTurnIsCompaction = true
      const card = asRecord(asRecord(entry.payload).compaction).mode === 'NATIVE'
        ? null
        : beginCompactionTurn(entry)
      if (card != null) {
        messages.push(card.message)
      }
      openSpan = { startEntryId: entry.entryId, card }
      continue
    }
    if (openSpan != null) {
      if (entry.entryType === 'COMPACTION_END') {
        const payload = asRecord(entry.payload)
        if (getString(payload.compactionStartEntryId) === openSpan.startEntryId) {
          if (openSpan.card != null) {
            closeCompactionTurn(openSpan.card, payload)
          }
          openSpan = null
        }
      } else if (openSpan.card != null) {
        recordCompactionTurnEntry(openSpan.card, entry)
        continue
      } else {
        projectDurableEntry(entry, messages, durableToolArguments, projectionContext)
        continue
      }
      continue
    }
    if (entry.entryType === 'TURN_START') {
      latestTurnIsCompaction = false
      projectDurableEntry(entry, messages, durableToolArguments, projectionContext)
      continue
    }
    if (entry.entryType === 'COMPACTION_END') {
      continue
    }
    projectDurableEntry(entry, messages, durableToolArguments, projectionContext)
  }
  return { latestTurnIsCompaction, compactionInProgress: openSpan != null }
}

/**
 * 可编辑队列只承载人类输入：NOTIFICATION（系统结果事实）、CUSTOM_MESSAGE（编排产物）
 * 与配置命令都不进入。
 */
function projectQueuedMessages(
  queuedCommands: readonly HarnessThreadCommandDTO[],
): QueuedThreadMessage[] {
  const queuedMessages: QueuedThreadMessage[] = []
  for (const command of queuedCommands) {
    if (command.state !== 'QUEUED' || command.type !== 'USER_MESSAGE') {
      continue
    }
    const queuedMessage = extractQueuedMessage(command.payload)
    if (!queuedMessage) {
      continue
    }
    queuedMessages.push({
      idempotencyKey: command.idempotencyKey,
      role: queuedMessage.role,
      text: queuedMessage.text,
      contents: queuedMessage.contents,
      sequence: command.sequence,
    })
  }
  return queuedMessages
}

/** 当前实时 model stream 的 attempt 是否已被记录为失败（同一 generation/attempt）。 */
function isStreamAttemptFailed(
  modelStream: RealtimeModelStream | null,
  generationFailures: readonly HarnessGenerationFailureDTO[],
): boolean {
  return modelStream != null
    && generationFailures.some(
      (failure) =>
        isProjectableGenerationFailure(failure)
        && failure.generationId === modelStream.invocationId
        && failure.attempt === modelStream.attempt,
    )
}
