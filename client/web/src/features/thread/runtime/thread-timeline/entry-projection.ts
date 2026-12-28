import { LOCAL_STEP_ERROR_CODES, modelFailureKindKeys } from './model-failure-summary'
import { stepAgentLabel, stepModelLabel } from './step-footer'
import {
  asRecord,
  getRecordList,
  integerValue,
} from '@/features/thread/runtime/thread-timeline/payload-json'
import { getString } from '@/shared/lib/value'
import { parseCodecInstantMillis } from '@/shared/lib/date-format'
import type {
  DialogueMessage,
  MetaDialogueMessage,
} from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { contentText } from '@/features/thread/runtime/thread-timeline/content-utils'
import { createModelAttemptFailureMessage } from '@/features/thread/runtime/thread-timeline/model-attempt-failure'
import {
  projectInvalidSettings,
  projectRootSettings,
  projectSettingsChanges,
  parseSettingsSnapshot,
  projectNotificationEntry,
  projectUnknownEntry,
} from '@/features/thread/runtime/thread-timeline/entry-event-projection'
import { projectMessageEntry, projectNativeInput } from '@/features/thread/runtime/thread-timeline/entry-message-projection'
import type { EntryProjectionContext } from '@/features/thread/runtime/thread-timeline/entry-projection-context'
import { translate } from '@/shared/i18n'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'

export type { EntryProjectionContext } from '@/features/thread/runtime/thread-timeline/entry-projection-context'

/** durable tool_call 已记录的 arguments，按调用身份排队等待同名 tool_result 配对。 */
type DurableToolArguments = Map<string, string[]>

/**
 * 一条 durable Entry 投影到对话消息：
 * 控制边界（TURN_START / TURN_END）更新 turn 上下文但不产生对话行；COMPACTION_START /
 * COMPACTION_END / COMPACTION 协调区间事实不进入对话行，其余 Entry 类型各自投影。
 */
export function projectDurableEntry(
  entry: HarnessSessionEntryDTO,
  messages: DialogueMessage[],
  durableToolArguments: DurableToolArguments,
  context: EntryProjectionContext,
): void {
  const payload = asRecord(entry.payload)
  const entryType = entry.entryType
  if (entryType === 'TURN_START') context.turnStartEntryId = entry.entryId
  if (entryType === 'COMPACTION' || entryType === 'COMPACTION_START' || entryType === 'COMPACTION_END') {
    // 父 Thread 压缩协调区间由 builder 投影独立卡片；这里绝不产生回合页脚或 TURN_END 分叉入口。
    return
  }
  if (entryType === 'NATIVE_LAUNCH') {
    projectSettingsChange(entry, payload, messages, context)
    projectNativeInput(entry, payload.input, messages)
    context.nativeLaunchEntryId = entry.entryId
    return
  }
  if (entryType === 'NATIVE_TERMINAL') {
    projectNativeInput(entry, payload.unansweredInput, messages)
    context.nativeLaunchEntryId = undefined
    projectNativeOutcome(entry, payload, messages)
    return
  }
  if (entryType === 'ROOT') {
    projectRootEntry(entry, payload, messages, context)
    return
  }
  if (entryType === 'SETTINGS') {
    projectSettingsEntry(entry, payload, messages, context)
    return
  }
  if (entryType === 'TURN_START' || entryType === 'TURN_END') {
    projectTurnBoundary(entry, payload, messages, context)
    return
  }
  if (entryType === 'MODEL_ATTEMPT_FAILURE') {
    const failure = parseModelAttemptFailure(entry, payload)
    messages.push(failure ?? projectUnknownEntry(entry))
    return
  }
  if (entryType === 'ASSISTANT_ERROR') {
    projectAssistantError(entry, payload, messages)
    return
  }
  if (entryType === 'ASSISTANT_ABORTED') {
    projectAssistantAborted(entry, payload, messages)
    return
  }
  if (entryType === 'NOTIFICATION') {
    messages.push(projectNotificationEntry(entry, payload))
    return
  }
  if (entryType === 'SYSTEM') {
    messages.push({ id: `system-${entry.entryId}`, role: 'entry', kind: 'system', title: '', text: '', subjectEntryId: entry.entryId, createdAt: entry.createdAt,
      systemContext: { sessionId: entry.sessionId, baseline: payload.baseline === true,
        sections: getRecordList(payload.sections).filter(section => typeof section.name === 'string' && typeof section.bytes === 'number').map(section => ({ name: String(section.name), bytes: Number(section.bytes) })),
        removedSections: Array.isArray(payload.removedSections) ? payload.removedSections.filter((name): name is string => typeof name === 'string') : [],
        addedTools: Array.isArray(payload.addedTools) ? payload.addedTools.length : 0,
        removedTools: Array.isArray(payload.removedTools) ? payload.removedTools.length : 0,
      },
    })
    return
  }
  if (entryType === 'NATIVE_COMPACTION' || entryType === 'STOP') {
    // 原生压缩与纯停止控制边界只在 Event 审计视图展示，不改写当前对话 transcript，也不伪造回合页脚。
    return
  }
  if (entryType !== 'MESSAGE' && entryType !== 'CUSTOM_MESSAGE') {
    messages.push(projectUnknownEntry(entry))
    return
  }
  projectMessageEntry(entry, payload, entryType, messages, durableToolArguments, context)
}

/** ROOT：建立首份 settings 基准。 */
function projectRootEntry(
  entry: HarnessSessionEntryDTO,
  payload: Record<string, unknown>,
  messages: DialogueMessage[],
  context: EntryProjectionContext,
): void {
  const settings = parseSettingsSnapshot(payload.settings)
  context.lastSettings = settings
  messages.push(settings ? projectRootSettings(entry, settings) : projectInvalidSettings(entry))
}

/** SETTINGS：安全点快照更新差值基准，不改变回合或用量上下文。 */
function projectSettingsEntry(
  entry: HarnessSessionEntryDTO,
  payload: Record<string, unknown>,
  messages: DialogueMessage[],
  context: EntryProjectionContext,
): void {
  const settings = parseSettingsSnapshot(payload.settings)
  if (settings === null) {
    context.lastSettings = null
    messages.push(projectInvalidSettings(entry))
    return
  }
  if (context.lastSettings !== null) {
    messages.push(...projectSettingsChanges(entry, context.lastSettings, settings))
  }
  context.lastSettings = settings
}

/**
 * 控制边界：不显示成 unknown entry，也不进入对话时间线。
 *
 * TURN_END 消费挂起的 TurnSummary；TURN_START 丢弃上一 turn 未关闭的残留 usage 并投影设置差值。
 */
function projectTurnBoundary(
  entry: HarnessSessionEntryDTO,
  payload: Record<string, unknown>,
  messages: DialogueMessage[],
  context: EntryProjectionContext,
): void {
  if (entry.entryType === 'TURN_END') {
    // TurnSummary：usage 挂起至相应 TURN_END 之后投影（绝不紧跟 Assistant）。
    const summary = context.pendingTurnSummary
    context.pendingTurnSummary = null
    context.pendingTurnUsage = null
    // 无论该回合是否有 usage，TURN_END 都必须产出一条携带真实 TURN_END Entry id 的
    // 结束 meta：回合 footer 的“从此处分支”只以这个 id 分叉（未消费 usage 的回合、
    // 以及作为 head 的最新回合同样可用）。
    const footer = turnEndMeta(summary, entry)
    const model = stepModelLabel(context.stepMetadata, context.stepModelName)
    const label = model ? [stepAgentLabel(context.stepStart), model].filter(Boolean).join(' · ') : ''
    const execution = getString(context.stepStart?.controlId)
    footer.stepLabel = execution && execution === context.previousExecution && label === context.previousStepLabel ? '' : label
    context.previousStepLabel = label
    context.previousExecution = execution
    const native = asRecord(asRecord(context.stepMetadata).nativeStep)
    const notice = (suffix: string, title: string): DialogueMessage => ({
      id: `notice-${entry.entryId}-${suffix}`, role: 'entry', kind: 'process_notice',
      subjectEntryId: entry.entryId, createdAt: entry.createdAt, title, text: '',
    })
    if (native.gapBefore === true) {
      messages.splice(
        context.stepContentIndex ?? messages.length, 0,
        notice('gap', translate('ai.runtime.message.historyGapBefore')),
      )
    }
    if (native.truncated === true) {
      messages.push(notice('truncated', translate('ai.runtime.message.stepTruncated')))
    }
    messages.push(footer)
    return
  }
  // 新 turn 开始：丢弃上一 turn 未关闭的残留 usage。
  context.pendingTurnSummary = null
  context.pendingTurnUsage = null
  context.stepStart = payload
  context.stepMetadata = null
  context.stepModelName = undefined
  if (entry.entryType === 'TURN_START') {
    retireNativeLaunchInput(messages, context)
    projectSettingsChange(entry, payload, messages, context)
  }
  context.stepContentIndex = messages.length
}

/** 回合已写入同一输入的正式 MESSAGE：移除启动事实的临时展示，用户消息只出现一次。 */
function retireNativeLaunchInput(messages: DialogueMessage[], context: EntryProjectionContext): void {
  const launch = context.nativeLaunchEntryId
  if (launch === undefined) {
    return
  }
  context.nativeLaunchEntryId = undefined
  for (let index = messages.length - 1; index >= 0; index -= 1) {
    const message = messages[index]
    if (message.role === 'user' && message.subjectEntryId === launch) {
      messages.splice(index, 1)
    }
  }
}

/** 未进入模型回合的原生执行结局：失败按错误展示，取消按用户停止展示。 */
function projectNativeOutcome(
  entry: HarnessSessionEntryDTO,
  payload: Record<string, unknown>,
  messages: DialogueMessage[],
): void {
  if (payload.status === 'FAILED') {
    projectAssistantError(entry, { error: payload.error }, messages)
  } else if (payload.status === 'CANCELLED') {
    projectAssistantError(entry, { error: { code: 'CANCELLED' } }, messages)
  }
}

/** 执行起点的设置差值，并推进 settings 基准。 */
function projectSettingsChange(
  entry: HarnessSessionEntryDTO,
  payload: Record<string, unknown>,
  messages: DialogueMessage[],
  context: EntryProjectionContext,
): void {
  const settings = parseSettingsSnapshot(payload.settings)
  if (settings === null) {
    messages.push(projectInvalidSettings(entry))
  } else if (context.lastSettings !== null) {
    messages.push(...projectSettingsChanges(entry, context.lastSettings, settings))
  }
  context.lastSettings = settings
}

/** 回合页脚只展示用量；缺失时文本为空，分支始终绑定真实 TURN_END Entry id。 */
type TurnEndMeta = MetaDialogueMessage & { endEntryId: string }

function turnEndMeta(
  summary: MetaDialogueMessage | null,
  entry: HarnessSessionEntryDTO,
): TurnEndMeta {
  if (summary != null) {
    return { ...summary, endEntryId: entry.entryId }
  }
  return {
    id: `meta-turn-end-${entry.entryId}`,
    role: 'meta',
    kind: 'turn_usage',
    subjectEntryId: entry.entryId,
    text: '',
    createdAt: entry.createdAt,
    status: 'done',
    endEntryId: entry.entryId,
  }
}

function parseModelAttemptFailure(
  entry: HarnessSessionEntryDTO,
  payload: Record<string, unknown>,
) {
  const attempt = parseAttemptSnapshot(payload.attempt)
  const error = asRecord(payload.error)
  // payload 是历史 codec JSON：节点内时间只接受 Java Instant.toString() 的毫秒精度文本。
  const retryAt = parseCodecInstantMillis(payload.retryAt)
  if (attempt == null || retryAt == null) {
    return null
  }
  return createModelAttemptFailureMessage({
    id: entry.entryId,
    subjectEntryId: entry.entryId,
    createdAt: entry.createdAt,
    attempt: attempt.attempt,
    sequence: attempt.sequence,
    text: attempt.text,
    thinking: '',
    errorCode: getString(error.code),
    errorMessage: getString(error.message) || translate('ai.runtime.message.assistantFailed'),
    failedAt: entry.createdAt,
    retryAt,
    nextAttempt: attempt.attempt + 1,
  })
}

function parseAttemptSnapshot(value: unknown): {
  attempt: number
  sequence: string
  text: string
} | null {
  const snapshot = asRecord(value)
  const attempt = integerValue(snapshot.attempt)
  const sequence = integerValue(snapshot.sequence)
  const text = snapshot.text
  if (
    attempt == null
    || attempt <= 0
    || sequence == null
    || sequence < 0
    || typeof text !== 'string'
  ) {
    return null
  }
  return { attempt, sequence: String(sequence), text }
}

/** ASSISTANT_ERROR：有 attempt 快照时投影为可重试失败，否则是一条错误消息。 */
function projectAssistantError(
  entry: HarnessSessionEntryDTO,
  payload: Record<string, unknown>,
  messages: DialogueMessage[],
): void {
  const error = asRecord(payload.error)
  const attempt = parseAttemptSnapshot(payload.attempt)
  if (attempt != null || LOCAL_STEP_ERROR_CODES.some(code => code === getString(error.code))) {
    messages.push(
      createModelAttemptFailureMessage({
        id: entry.entryId,
        subjectEntryId: entry.entryId,
        createdAt: entry.createdAt,
        attempt: attempt?.attempt ?? null,
        sequence: attempt?.sequence ?? '0',
        text: attempt?.text ?? '',
        thinking: '',
        errorCode: getString(error.code),
        errorMessage: getString(error.message) || translate('ai.runtime.message.assistantFailed'),
        failedAt: entry.createdAt,
        retryAt: null,
        nextAttempt: null,
      }),
    )
    return
  }
  const code = getString(error.code)
  if (code === 'CANCELLED') {
    // 停止是用户的操作结果，不按错误展示。
    messages.push({
      id: entry.entryId, role: 'entry', kind: 'process_notice', subjectEntryId: entry.entryId,
      createdAt: entry.createdAt, title: translate('ai.runtime.message.stopped'), text: '',
    })
    return
  }
  const kindKey = code ? modelFailureKindKeys.get(code) : undefined
  messages.push({
    id: entry.entryId,
    role: 'assistant',
    subjectEntryId: entry.entryId,
    text: translate(kindKey ?? 'ai.runtime.message.assistantFailed'),
    createdAt: entry.createdAt,
    status: 'error',
  })
}

/** ASSISTANT_ABORTED：只保留已产出的正文与思考，全空时不占位。 */
function projectAssistantAborted(
  entry: HarnessSessionEntryDTO,
  payload: Record<string, unknown>,
  messages: DialogueMessage[],
): void {
  const message = asRecord(payload.message)
  const contents = getRecordList(message.contents)
  const text = contents.filter((content) => getString(content.type) === 'text').map(contentText).join('')
  if (text) {
    messages.push({
      id: entry.entryId,
      role: 'assistant',
      subjectEntryId: entry.entryId,
      text,
      createdAt: entry.createdAt,
      status: 'done',
      aborted: true,
    })
  }
}
