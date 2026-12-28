import { asRecord } from '@/features/thread/runtime/thread-timeline/payload-json'
import type {
  CompactionCardFact,
  CompactionCardState,
  EntryAuditMessage,
  EntryCompactionMessage,
} from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { getString } from '@/shared/lib/value'
import { translate, type TranslationKey } from '@/shared/i18n'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'

/**
 * 压缩协调区间的时间线投影：卡片随 COMPACTION_START 立即出现，区间内的错误与摘要补充事实，
 * 匹配的 COMPACTION_END 决定最终状态。卡片只在真实 Entry 事实到达时改变，不做任何推测。
 */
interface CompactionSummary {
  startEntryId: string
  summaryText: string
  cutEntryId: string | null
}

export interface CompactionTurnProjection extends CompactionSummary {
  errorCode: string | null
  childThreadId: string | null
  message: EntryCompactionMessage
}

const COMPACTION_TITLE_KEYS: Record<CompactionCardState, TranslationKey> = {
  running: 'ai.runtime.entry.compactionRunning',
  compacted: 'ai.runtime.entry.compactionTitle',
  failed: 'ai.runtime.entry.compactionFailed',
  stopped: 'ai.runtime.entry.compactionStopped',
}

const COMPACTION_FAILURE_KEYS: Record<string, TranslationKey> = {
  COMPACTION_FAILED: 'ai.runtime.entry.compactionReason.failed',
  COMPACTION_OUTPUT_TRUNCATED: 'ai.runtime.entry.compactionReason.truncated',
  COMPACTION_CONTENT_FILTERED: 'ai.runtime.entry.compactionReason.filtered',
  COMPACTION_INVALID_RESPONSE: 'ai.runtime.entry.compactionReason.invalidResponse',
  COMPACTION_EMPTY_SUMMARY: 'ai.runtime.entry.compactionReason.emptySummary',
  COMPACTION_BUDGET_EXCEEDED: 'ai.runtime.entry.compactionReason.budgetExceeded',
  CONTEXT_LIMIT: 'ai.runtime.entry.compactionReason.contextLimit',
}

/** 压缩卡标题：状态是唯一输入，文案与 locale 无关地稳定映射。 */
export function compactionCardTitleKey(state: CompactionCardState): TranslationKey {
  return COMPACTION_TITLE_KEYS[state]
}

/**
 * 失败原因的用户文案：只按稳定错误码映射成短句，未知码回落为通用失败，
 * 不把 Provider 原始错误正文带进卡片标题。
 */
export function compactionFailureReasonKey(errorCode: string | null): TranslationKey {
  if (errorCode == null) {
    return COMPACTION_FAILURE_KEYS.COMPACTION_FAILED
  }
  return COMPACTION_FAILURE_KEYS[errorCode] ?? COMPACTION_FAILURE_KEYS.COMPACTION_FAILED
}

/** 打开中的压缩区间：卡片立即出现在 COMPACTION_START 的位置，状态为进行中。 */
export function beginCompactionTurn(entry: HarnessSessionEntryDTO): CompactionTurnProjection {
  const compaction = asRecord(asRecord(entry.payload).compaction)
  const fact: CompactionCardFact = {
    state: 'running',
    childThreadId: getString(compaction.childThreadId) || null,
    cutEntryId: getString(compaction.cutEntryId) || null,
    errorCode: null,
  }
  return {
    startEntryId: entry.entryId,
    summaryText: '',
    errorCode: null,
    cutEntryId: fact.cutEntryId,
    childThreadId: fact.childThreadId,
    message: {
      id: `entry:${entry.entryId}`,
      role: 'entry',
      kind: 'compaction',
      title: translate(compactionCardTitleKey('running')),
      text: '',
      subjectEntryId: entry.entryId,
      createdAt: entry.createdAt,
      status: 'done',
      compaction: fact,
    },
  }
}

/** 区间内的失败审计与摘要结果；其它 Entry 由 builder 屏蔽，不产生独立对话消息。 */
export function recordCompactionTurnEntry(
  turn: CompactionTurnProjection,
  entry: HarnessSessionEntryDTO,
): void {
  if (entry.entryType === 'ASSISTANT_ERROR') {
    const code = getString(asRecord(asRecord(entry.payload).error).code)
    if (code !== '') {
      turn.errorCode = code
    }
    return
  }
  recordSummary(turn, entry)
}

function recordSummary(turn: CompactionSummary, entry: HarnessSessionEntryDTO): void {
  if (entry.entryType === 'COMPACTION') {
    const text = getString(asRecord(entry.payload).summaryText)
    if (text.trim() !== '') {
      turn.summaryText = text
    }
  }
}

function isCompleted(turn: CompactionSummary, payload: Record<string, unknown>): boolean {
  return payload.compactionStartEntryId === turn.startEntryId
    && payload.outcome === 'COMPLETED' && turn.summaryText !== ''
}

/**
 * 关闭压缩区间：带摘要且匹配 COMPLETED 才是已压缩，与父模型是否续作无关；
 * STOPPED 是用户停止；其余关闭都按失败呈现，保证卡片不会停留在进行中。
 *
 * 卡片对象已经在 COMPACTION_START 时进入 messages，因此这里原地更新而不是替换引用。
 */
export function closeCompactionTurn(
  turn: CompactionTurnProjection,
  compactionEndPayload: Record<string, unknown>,
): void {
  const outcome = getString(compactionEndPayload.outcome)
  let state: CompactionCardState
  if (outcome === 'STOPPED') {
    state = 'stopped'
  } else if (isCompleted(turn, compactionEndPayload)) {
    state = 'compacted'
  } else {
    state = 'failed'
  }
  const fact: CompactionCardFact = {
    state,
    childThreadId: turn.childThreadId,
    cutEntryId: turn.cutEntryId,
    errorCode: state === 'failed' ? turn.errorCode : null,
  }
  turn.message.title = translate(compactionCardTitleKey(state))
  turn.message.text = state === 'compacted' ? turn.summaryText : ''
  turn.message.compaction = fact
}

interface CompactionRetainedAnchor {
  cutEntryId: string
  beforeEntryId: string
}

/**
 * 最新一次成功压缩的保留段起点：`cutEntryId` 之后路径上的第一条 Entry。
 * 只有匹配 COMPLETED 且带摘要的压缩会移动保留段；失败/停止不移动。
 */
export function latestRetainedAnchor(
  entries: readonly HarnessSessionEntryDTO[],
): CompactionRetainedAnchor | null {
  const positions = new Map(entries.map((entry, index) => [entry.entryId, index]))
  let open: CompactionSummary | null = null
  let anchor: CompactionRetainedAnchor | null = null
  for (const entry of entries) {
    if (entry.entryType === 'TURN_START') {
      open = null
      continue
    }
    if (entry.entryType === 'COMPACTION_START') {
      const payload = asRecord(entry.payload)
      const compaction = asRecord(payload.compaction)
      const cutEntryId = getString(compaction.cutEntryId)
      open = compaction.mode !== 'NATIVE' && cutEntryId !== ''
        ? { startEntryId: entry.entryId, cutEntryId, summaryText: '' }
        : null
      continue
    }
    if (open == null) {
      continue
    }
    if (entry.entryType !== 'COMPACTION_END') {
      recordSummary(open, entry)
      continue
    }
    const payload = asRecord(entry.payload)
    if (getString(payload.compactionStartEntryId) !== open.startEntryId) {
      continue
    }
    if (open.cutEntryId != null && isCompleted(open, payload)) {
      const cutIndex = positions.get(open.cutEntryId)
      const next = cutIndex != null ? entries[cutIndex + 1] : undefined
      if (next != null) {
        anchor = { cutEntryId: open.cutEntryId, beforeEntryId: next.entryId }
      }
    }
    open = null
  }
  return anchor
}

/** 保留段分隔线：只陈述“上面的内容已经被压缩成摘要”，不伪造回合或 Entry 身份。 */
export function projectCompactionSeparator(
  cutEntryId: string,
  createdAt: number,
): EntryAuditMessage {
  const label = translate('ai.runtime.entry.compactionSeparator')
  return {
    id: `compaction-separator:${cutEntryId}`,
    role: 'entry',
    kind: 'compaction_separator',
    title: label,
    text: label,
    subjectEntryId: null,
    createdAt,
    status: 'done',
  }
}
