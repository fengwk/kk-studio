import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'
import { formatAgentLabel } from '@/shared/lib/agent-label'
import { parseJobReceipt, parseJobWaitReminder } from './job-facts'
import type {
  EntryAuditMessage,
  EntryNotificationMessage,
} from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { formatExecutionModelLabel } from '@/features/catalog'
import { isSameExecution } from '@/shared/api/contracts/ai-runtime'
import { translate, type TranslationKey } from '@/shared/i18n'
import { hasExactKeys, isNullableText, isRecord, nonBlank } from '@/shared/lib/value'
import type { HarnessSessionEntryDTO } from '@/shared/api/generated/contracts'

interface SettingsExecution {
  driver: string
  settings: Record<string, unknown>
  modelName: string | null
}

export interface SettingsSnapshot {
  agentId: string
  agentName: string | null
  execution: SettingsExecution | null
}

function parseExecutionSnapshot(value: unknown): SettingsExecution | null {
  if (!isRecord(value) || !hasExactKeys(value, ['driver', 'settings', 'modelName'])) {
    return null
  }
  if (!nonBlank(value.driver) || !isRecord(value.settings) || !isNullableText(value.modelName)) {
    return null
  }
  const settings = value.settings
  if (value.driver === 'builtin') {
    if (!Object.keys(settings).every((key) => key === 'modelId' || key === 'variant')) return null
    if (!isCanonicalPositiveSigned64(settings.modelId)) return null
    if (!(settings.variant === undefined || settings.variant === null || nonBlank(settings.variant))) return null
  } else if (value.driver === 'local') {
    const keys = Object.keys(settings)
    if (keys.length === 0 || !keys.every((key) => key === 'model' || key === 'effort')) return null
    if (!(settings.model === undefined || settings.model === null || nonBlank(settings.model))) return null
    if (!(settings.effort === undefined || settings.effort === null || nonBlank(settings.effort))) return null
  }
  return {
    driver: value.driver,
    settings: { ...settings },
    modelName: value.modelName,
  }
}

/** 不完整的分支配置快照不能参与差值比较。 */
export function parseSettingsSnapshot(value: unknown): SettingsSnapshot | null {
  if (!isRecord(value) || !hasExactKeys(value, ['agentId', 'agentName', 'execution'])) return null
  if (!nonBlank(value.agentId)) return null
  if (!(value.agentName === null || nonBlank(value.agentName))) return null
  const execution = value.execution === null ? null : parseExecutionSnapshot(value.execution)
  if (value.execution !== null && execution === null) return null
  return {
    agentId: value.agentId,
    agentName: value.agentName,
    execution,
  }
}

export function projectRootSettings(
  entry: HarnessSessionEntryDTO,
  settings: SettingsSnapshot,
): EntryAuditMessage {
  const agentDefault = translate('ai.runtime.composer.agentDefault')
  return auditEvent(
    entry,
    'root',
    translate('ai.runtime.entry.rootSettings', {
      agent: formatAgentLabel(settings.agentName),
      model: settings.execution == null
        ? agentDefault
        : formatExecutionModelLabel(settings.execution, agentDefault),
    }),
    '',
  )
}

export function projectInvalidSettings(entry: HarnessSessionEntryDTO): EntryAuditMessage {
  return auditEvent(entry, 'invalid_settings', translate('ai.runtime.entry.invalidSettings'), '')
}

export function projectSettingsChanges(
  entry: HarnessSessionEntryDTO,
  before: SettingsSnapshot,
  after: SettingsSnapshot,
): EntryAuditMessage[] {
  const changes: EntryAuditMessage[] = []
  const agentChanged = before.agentId !== after.agentId
  if (agentChanged) {
    changes.push({ ...auditEvent(entry, 'settings_change', translate('ai.runtime.entry.agentChanged', {
      agent: formatAgentLabel(after.agentName),
    }), ''), id: `entry:${entry.entryId}:agent` })
  }
  if ((!agentChanged || after.execution != null) && !isSameExecution(before.execution, after.execution)) {
    const agentDefault = translate('ai.runtime.composer.agentDefault')
    const afterLabel = after.execution == null
      ? agentDefault
      : formatExecutionModelLabel(after.execution, agentDefault)
    changes.push({ ...auditEvent(entry, 'settings_change', translate('ai.runtime.entry.modelChanged', {
      model: afterLabel,
    }), ''), id: `entry:${entry.entryId}:model` })
  }
  return changes
}

export function projectEmptyMessageEntry(
  entry: HarnessSessionEntryDTO,
  role: string,
): EntryAuditMessage {
  return auditEvent(
    entry,
    'empty_message',
    translate(role === 'ASSISTANT'
      ? 'ai.runtime.entry.emptyAssistant'
      : 'ai.runtime.entry.emptyMessage'),
    '',
  )
}

export function projectUnsupportedMessageEntry(
  entry: HarnessSessionEntryDTO,
  role: string,
): EntryAuditMessage {
  return auditEvent(
    entry,
    'unsupported_message',
    translate('ai.runtime.entry.unsupportedTitle'),
    role
      ? translate('ai.runtime.entry.unsupportedRoleText', { role })
      : translate('ai.runtime.entry.unsupportedText'),
  )
}

export function projectUnknownEntry(entry: HarnessSessionEntryDTO): EntryAuditMessage {
  return auditEvent(
    entry,
    'unknown_entry',
    translate('ai.runtime.entry.unknownTitle', {
      type: entry.entryType || translate('ai.runtime.entry.unknownType'),
    }),
    translate('ai.runtime.entry.unknownText'),
  )
}

const NOTIFICATION_TITLE_KEYS: Record<string, TranslationKey> = {
  JOB_RESULT: 'ai.runtime.notification.entry.JOB_RESULTTitle',
  JOB_WAIT_REMINDER: 'ai.runtime.notification.entry.JOB_WAIT_REMINDERTitle',
}

/**
 * 系统结果通知（NOTIFICATION）：它是 runtime 的上下文事实，不是人类输入。
 * 使用独立系统样式渲染，既不进入 composer 草稿，也不进入队列与上下键消息历史。
 * kind 与来源以原文显式投影；未知 kind 不假定为子代理结果。
 */
export function projectNotificationEntry(
  entry: HarnessSessionEntryDTO,
  payload: unknown,
): EntryNotificationMessage {
  const record = payload != null && typeof payload === 'object' && !Array.isArray(payload)
    ? payload as Record<string, unknown>
    : {}
  const kind = typeof record.kind === 'string' ? record.kind : ''
  const sourceThreadId = typeof record.sourceThreadId === 'string' && record.sourceThreadId
    ? record.sourceThreadId
    : null
  const job = kind === 'JOB_RESULT' ? parseJobReceipt(record.job) : null
  const waitReminder = kind === 'JOB_WAIT_REMINDER' ? parseJobWaitReminder(record.waitReminder) : null
  const titleKey = NOTIFICATION_TITLE_KEYS[kind]
  return {
    ...eventFields(
      entry,
      titleKey != null
        ? translate(titleKey)
        : translate('ai.runtime.notification.entry.unknownTitle'),
      translate('ai.runtime.notification.entry.emptyText'),
    ),
    kind: 'notification',
    notification: { kind, sourceThreadId, job, waitReminder },
  }
}

/** 每条 Entry 事实共享的稳定身份与展示字段；具体 kind 与结构化事实由调用方补上。 */
function eventFields(
  entry: HarnessSessionEntryDTO,
  title: string,
  text: string,
): Omit<EntryAuditMessage, 'kind'> {
  return {
    id: `entry:${entry.entryId}`,
    role: 'entry',
    title,
    text,
    subjectEntryId: entry.entryId,
    createdAt: entry.createdAt,
    status: 'done',
  }
}

function auditEvent(
  entry: HarnessSessionEntryDTO,
  kind: EntryAuditMessage['kind'],
  title: string,
  text: string,
): EntryAuditMessage {
  return { ...eventFields(entry, title, text), kind }
}
