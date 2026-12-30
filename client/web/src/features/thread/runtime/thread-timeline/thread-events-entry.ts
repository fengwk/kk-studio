import { asRecord, getRecordList } from '@/features/thread/runtime/thread-timeline/payload-json'
import { getString } from '@/shared/lib/value'
import { translate } from '@/shared/i18n'
import { contentText } from '@/features/thread/runtime/thread-timeline/content-utils'
import { formatUsageCost, formatTurnUsageText } from '@/features/thread/runtime/thread-timeline/turn-usage-format'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'
import type { TurnUsage } from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import type {
  EntryTurnContext,
  RecordBase,
  ThreadEventDetailRow,
  ThreadEventRecord,
} from '@/features/thread/runtime/thread-timeline/thread-events-types'
import {
  hasAssistantMetadata,
  prettyJson,
  scalarText,
  summarizeField,
  withTime,
} from '@/features/thread/runtime/thread-timeline/thread-events-json'

function messageContentsText(contents: Array<Record<string, unknown>>): string {
  return contents.map(contentText).filter(Boolean).join(' ').trim()
}

/** tool_result content 的正文（text/json 内层 contents）。 */
function toolResultText(contents: Array<Record<string, unknown>>): string {
  for (const content of contents) {
    if (getString(content.type) === 'tool_result') {
      const text = messageContentsText(getRecordList(content.contents))
      if (text) {
        return text
      }
    }
  }
  return ''
}

function usageDetailRows(usage: TurnUsage | null): ThreadEventDetailRow[] {
  if (usage == null) {
    return []
  }
  const noData = translate('ai.runtime.status.noData')
  const value = (input: number | null) => (input != null ? String(input) : noData)
  return [
    { label: translate('ai.runtime.event.detail.input'), value: value(usage.input) },
    { label: translate('ai.runtime.event.detail.output'), value: value(usage.output) },
    { label: translate('ai.runtime.event.detail.cacheRead'), value: value(usage.cacheRead) },
    { label: translate('ai.runtime.event.detail.cacheWrite'), value: value(usage.cacheWrite) },
    { label: translate('ai.runtime.event.detail.reasoning'), value: value(usage.reasoning) },
    { label: translate('ai.runtime.event.detail.providerTotal'), value: value(usage.providerTotal) },
    { label: translate('ai.runtime.event.detail.cost'), value: formatUsageCost(usage.cost) ?? noData },
  ]
}

export function projectEntryRecord(
  entry: HarnessSessionEntryDTO,
  payload: Record<string, unknown>,
  turn: EntryTurnContext,
): ThreadEventRecord {
  const baseDetails: ThreadEventDetailRow[] = [
    { label: translate('ai.runtime.event.detail.entryId'), value: entry.entryId },
    {
      label: translate('ai.runtime.event.detail.entryType'),
      value: entry.entryType || translate('ai.runtime.entry.unknownType'),
    },
    ...(turn.turnNumber > 0
      ? [{ label: translate('ai.runtime.event.detail.turn'), value: String(turn.turnNumber) }]
      : []),
  ]
  const base: RecordBase = {
    id: `entry:${entry.entryId}`,
    source: 'entry',
    entryId: entry.entryId,
    turnStartEntryId: turn.turnStartEntryId,
    turnNumber: turn.turnNumber,
    createdAt: entry.createdAt,
    rawJson: prettyJson(entry.payload),
    details: baseDetails,
  }

  switch (entry.entryType) {
    case 'SYSTEM': {
      const baseline = payload.baseline === true
      const sectionNames = namedList(payload.sections)
      const removedSections = stringList(payload.removedSections)
      const addedTools = namedList(payload.addedTools)
      const removedTools = stringList(payload.removedTools)
      const addedHostedTools = namedList(payload.addedHostedTools)
      const removedHostedTools = stringList(payload.removedHostedTools)
      const changes = [
        ...sectionNames.map((name) => translate('ai.runtime.event.system.sectionUpdated', { name })),
        ...removedSections.map((name) => translate('ai.runtime.event.system.sectionRemoved', { name })),
        ...addedTools.map((name) => translate('ai.runtime.event.system.toolAdded', { name })),
        ...removedTools.map((name) => translate('ai.runtime.event.system.toolRemoved', { name })),
        ...addedHostedTools.map((name) => translate('ai.runtime.event.system.hostedToolAdded', { name })),
        ...removedHostedTools.map((name) => translate('ai.runtime.event.system.hostedToolRemoved', { name })),
      ]
      return {
        ...base,
        kind: 'SYSTEM',
        status: 'completed',
        title: 'SYSTEM',
        summary: baseline
          ? translate('ai.runtime.event.system.baseline', { sections: sectionNames.join(', ') })
          : changes.join(' · '),
        details: withTime(base.details, entry.createdAt),
      }
    }
    case 'NATIVE_COMPACTION': {
      const values = [
        getString(payload.trigger),
        tokenSummary(payload.preTokens, payload.postTokens),
        scalarText(payload.cumulativeDroppedTokens)
          ? translate('ai.runtime.event.nativeCompaction.dropped', { count: scalarText(payload.cumulativeDroppedTokens) })
          : '',
        scalarText(payload.durationMs)
          ? translate('ai.runtime.event.nativeCompaction.duration', { duration: scalarText(payload.durationMs) })
          : '',
      ].filter(Boolean)
      return {
        ...base,
        kind: 'NATIVE_COMPACTION',
        status: 'completed',
        title: 'NATIVE_COMPACTION',
        summary: values.join(' · '),
        details: withTime(base.details, entry.createdAt),
      }
    }
    case 'ROOT':
      return {
        ...base,
        kind: 'ROOT',
        status: 'completed',
        title: 'ROOT',
        summary: translate('ai.runtime.entry.rootText'),
        details: withTime(base.details, entry.createdAt),
      }
    case 'TURN_START':
      return {
        ...base,
        kind: 'TURN_START',
        status: 'completed',
        title: 'TURN_START',
        summary: summarizeField(getString(payload.reason), translate('ai.runtime.event.emptyText')),
        details: withTime(base.details, entry.createdAt),
      }
    case 'SETTINGS':
      return {
        ...base,
        kind: 'SETTINGS',
        status: 'completed',
        title: 'SETTINGS',
        summary: '',
        details: withTime(base.details, entry.createdAt),
      }
    case 'COMPACTION':
      return {
        ...base,
        kind: 'COMPACTION',
        status: 'completed',
        title: 'COMPACTION',
        summary: summarizeField(getString(payload.summaryText), translate('ai.runtime.event.emptyText')),
        // 只有真实模型输出（携带 canonical metadata）才可读取历史请求预览；纯摘要无请求可重建。
        historicalPreviewEligible: hasAssistantMetadata(payload),
        details: withTime(base.details, entry.createdAt),
      }
    case 'COMPACTION_START': {
      const compaction = asRecord(payload.compaction)
      const mode = getString(compaction.mode)
      const trigger = getString(compaction.trigger)
      return {
        ...base,
        kind: 'COMPACTION_START',
        status: 'completed',
        title: 'COMPACTION_START',
        summary: [mode, trigger].filter(Boolean).join(' · ') || translate('ai.runtime.event.emptyText'),
        details: withTime(base.details, entry.createdAt),
      }
    }
    case 'COMPACTION_END': {
      const outcome = getString(payload.outcome)
      const usage = turn.pendingUsage
      return {
        ...base,
        kind: 'COMPACTION_END',
        status: outcome === 'COMPLETED' ? 'completed' : outcome === 'STOPPED' ? 'stopped' : 'failed',
        title: 'COMPACTION_END',
        summary: [
          outcome,
          ...(usage != null ? [formatTurnUsageText(usage)] : []),
        ].filter(Boolean).join(' · '),
        details: withTime([
          ...base.details,
          ...usageDetailRows(usage),
          { label: translate('ai.runtime.event.detail.outcome'), value: outcome },
        ], entry.createdAt),
      }
    }
    case 'NATIVE_LAUNCH':
      return {
        ...base,
        kind: 'NATIVE_LAUNCH',
        status: 'completed',
        title: 'NATIVE_LAUNCH',
        summary: nativeInputSummary(payload.input),
        details: withTime(base.details, entry.createdAt),
      }
    case 'NATIVE_TERMINAL': {
      const outcome = getString(payload.status)
      const code = getString(asRecord(payload.error).code)
      return {
        ...base,
        kind: 'NATIVE_TERMINAL',
        status: outcome === 'SUCCEEDED' ? 'completed' : outcome === 'CANCELLED' ? 'stopped' : 'failed',
        title: 'NATIVE_TERMINAL',
        summary: [outcome, code].filter(Boolean).join(' · '),
        details: withTime([
          ...base.details,
          { label: translate('ai.runtime.event.detail.outcome'), value: outcome },
          ...(code ? [{ label: translate('ai.runtime.event.detail.errorCode'), value: code }] : []),
        ], entry.createdAt),
      }
    }
    case 'TURN_END': {
      const outcome = getString(payload.outcome)
      const usage = turn.pendingUsage
      return {
        ...base,
        kind: 'TURN_END',
        status: 'completed',
        title: 'TURN_END',
        summary: [
          outcome,
          ...(usage != null ? [formatTurnUsageText(usage)] : []),
        ].filter(Boolean).join(' · '),
        details: withTime([
          ...base.details,
          ...usageDetailRows(usage),
          { label: translate('ai.runtime.event.detail.outcome'), value: outcome },
        ], entry.createdAt),
      }
    }
    case 'MODEL_ATTEMPT_FAILURE': {
      const attempt = asRecord(payload.attempt)
      const error = asRecord(payload.error)
      // attempt.attempt 在 durable payload 中是数字（JSON number）。
      const attemptText = scalarText(attempt.attempt)
      const code = getString(error.code)
      return {
        ...base,
        kind: 'MODEL_ATTEMPT_FAILURE',
        status: 'failed',
        title: 'MODEL_ATTEMPT_FAILURE',
        summary: [`attempt ${attemptText}`, code].filter(Boolean).join(' · '),
        details: withTime([
          ...base.details,
          { label: translate('ai.runtime.event.detail.attempt'), value: attemptText },
          { label: translate('ai.runtime.event.detail.sequence'), value: scalarText(attempt.sequence) },
          { label: translate('ai.runtime.event.detail.errorCode'), value: code },
          {
            label: translate('ai.runtime.event.detail.errorMessage'),
            value: getString(error.message),
          },
        ], entry.createdAt),
      }
    }
    case 'ASSISTANT_ERROR': {
      const error = asRecord(payload.error)
      return {
        ...base,
        kind: 'ASSISTANT_ERROR',
        status: 'failed',
        title: 'ASSISTANT_ERROR',
        summary: summarizeField(
          getString(error.message),
          translate('ai.runtime.entry.assistantRequestFailed'),
        ),
        details: withTime([
          ...base.details,
          {
            label: translate('ai.runtime.event.detail.errorMessage'),
            value: getString(error.message),
          },
        ], entry.createdAt),
      }
    }
    case 'ASSISTANT_ABORTED':
      return {
        ...base,
        kind: 'ASSISTANT_ABORTED',
        status: 'stopped',
        title: 'ASSISTANT_ABORTED',
        summary: translate('ai.runtime.event.abortedText'),
        details: withTime(base.details, entry.createdAt),
      }
    case 'STOP':
      return {
        ...base,
        kind: 'STOP',
        status: 'stopped',
        title: 'STOP',
        summary: getString(payload.reason) ?? '',
        details: withTime(base.details, entry.createdAt),
      }
    case 'CUSTOM_MESSAGE':
      return projectMessageRecord(base, payload, 'CUSTOM_MESSAGE')
    case 'NOTIFICATION': {
      // 系统结果通知：它是 runtime 的上下文事实，不是人类输入。按真实 kind 呈现，绝不伪装成人类消息。
      const notificationKind = getString(payload.kind)
      return {
        ...base,
        kind: 'NOTIFICATION',
        status: 'completed',
        title: notificationKind || translate('ai.runtime.event.unknownType', { type: entry.entryType }),
        summary: notificationKind,
        details: withTime([
          ...base.details,
          ...(getString(payload.sourceThreadId)
            ? [{
              label: translate('ai.runtime.notification.entry.source'),
              value: getString(payload.sourceThreadId),
            }]
            : []),
        ], entry.createdAt),
      }
    }
    case 'MESSAGE': {
      const message = asRecord(payload.message)
      const role = getString(message.role)
      if (role === 'USER') {
        return projectMessageRecord(base, payload, 'USER_MESSAGE')
      }
      if (role === 'ASSISTANT') {
        const contents = getRecordList(message.contents)
        const record = contents.some((content) => getString(content.type) === 'tool_call')
          ? projectToolCallRecord(base, payload)
          : projectMessageRecord(base, payload, 'ASSISTANT_MESSAGE')
        // 模型输出来源以 assistantMetadata 判定：普通输出与带 tool_call 的输出同样可读取历史预览。
        return hasAssistantMetadata(payload)
          ? { ...record, historicalPreviewEligible: true }
          : record
      }
      if (role === 'TOOL') {
        return projectToolResultRecord(base, payload)
      }
      // 其他未知角色按 CUSTOM_MESSAGE 处理。
      return projectMessageRecord(base, payload, 'CUSTOM_MESSAGE')
    }
    default:
      // 未知 Entry 类型：审计视图不丢信息，并以原类型标签展示。
      return {
        ...base,
        kind: 'UNKNOWN_ENTRY',
        status: 'completed',
        title: translate('ai.runtime.event.unknownType', { type: entry.entryType }),
        summary: translate('ai.runtime.event.emptyText'),
        details: withTime(base.details, entry.createdAt),
      }
  }
}

function nativeInputSummary(input: unknown): string {
  const text = getRecordList(input)
    .map((message) => messageContentsText(getRecordList(message.contents)))
    .filter(Boolean)
    .join(' ')
  return summarizeField(text, translate('ai.runtime.event.emptyText'))
}

function stringList(value: unknown): string[] {
  return Array.isArray(value)
    ? value.filter((item): item is string => typeof item === 'string' && item.length > 0)
    : []
}

function namedList(value: unknown): string[] {
  return Array.isArray(value)
    ? value.map((item) => getString(asRecord(item).name)).filter(Boolean)
    : []
}

function tokenSummary(before: unknown, after: unknown): string {
  const beforeText = scalarText(before)
  const afterText = scalarText(after)
  if (!beforeText && !afterText) {
    return ''
  }
  return translate('ai.runtime.event.nativeCompaction.tokens', {
    before: beforeText || '?',
    after: afterText || '?',
  })
}

function projectMessageRecord(
  base: RecordBase,
  payload: Record<string, unknown>,
  kind: 'USER_MESSAGE' | 'ASSISTANT_MESSAGE' | 'CUSTOM_MESSAGE',
): ThreadEventRecord {
  const message = asRecord(payload.message)
  const role = getString(message.role) || translate('ai.runtime.entry.unknownRole')
  const text = messageContentsText(getRecordList(message.contents))
  return {
    ...base,
    kind,
    status: 'completed',
    // 标题取消息真实角色（USER/ASSISTANT/TOOL/SYSTEM）。
    title: role,
    summary: summarizeField(text, role),
    details: withTime([
      ...base.details,
      { label: translate('ai.runtime.event.detail.role'), value: role },
    ], base.createdAt),
  }
}

function projectToolCallRecord(
  base: RecordBase,
  payload: Record<string, unknown>,
): ThreadEventRecord {
  const message = asRecord(payload.message)
  const contents = getRecordList(message.contents)
  const toolCall = contents.find((content) => getString(content.type) === 'tool_call')
  const toolName = getString(toolCall?.toolName) || translate('ai.runtime.event.unknownTool')
  const text = messageContentsText(contents)
  return {
    ...base,
    kind: 'TOOL_CALL',
    status: 'completed',
    // 带 tool_call 的输出仍是 ASSISTANT：kind 保留 TOOL_CALL，标题仍是真实角色。
    title: getString(message.role) || translate('ai.runtime.entry.unknownRole'),
    summary: summarizeField([text, toolName].filter(Boolean).join(' · '), toolName),
    details: withTime([
      ...base.details,
      { label: translate('ai.runtime.event.detail.role'), value: getString(message.role) },
      { label: translate('ai.runtime.event.detail.toolName'), value: toolName },
      { label: translate('ai.runtime.event.detail.toolCallId'), value: getString(toolCall?.toolCallId) },
    ], base.createdAt),
  }
}

function projectToolResultRecord(
  base: RecordBase,
  payload: Record<string, unknown>,
): ThreadEventRecord {
  const message = asRecord(payload.message)
  const contents = getRecordList(message.contents)
  const toolResult = contents.find((content) => getString(content.type) === 'tool_result')
  const text = toolResultText(contents)
  const status = asRecord(payload.toolResultMetadata).status
  // UNKNOWN 是携带错误的终态，五态审计列表与活跃调用一致，原始状态保留在 rawJson。
  const failed = status === 'FAILED' || status === 'UNKNOWN' || toolResult?.error === true
  return {
    ...base,
    kind: 'TOOL_RESULT',
    status: status === 'CANCELLED' ? 'stopped' : failed ? 'failed' : 'completed',
    title: getString(message.role) || 'TOOL',
    summary: summarizeField(text, translate('ai.runtime.event.emptyText')),
    details: withTime([
      ...base.details,
      {
        label: translate('ai.runtime.event.detail.toolCallId'),
        value: getString(toolResult?.toolCallId),
      },
    ], base.createdAt),
  }
}
