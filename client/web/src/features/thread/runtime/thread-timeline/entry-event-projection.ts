import { formatAgentLabel } from '@/shared/lib/agent-label'
import { parseJobReceipt } from './job-facts'
import type {
  EntryAuditMessage,
  EntryForkMessage,
  EntryNotificationMessage,
} from '@/features/thread/runtime/thread-timeline/thread-timeline-types'
import { formatExecutionModelLabel } from '@/features/catalog'
import { isSameExecution } from '@/shared/api/contracts/ai-runtime'
import { translate, type TranslationKey } from '@/shared/i18n'
import { hasExactKeys, isRecord, nonBlank } from '@/shared/lib/value'
import { isCanonicalUuid } from '@/shared/lib/uuid'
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

function isNullableText(value: unknown): value is string | null {
  return value === null || nonBlank(value)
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
    if (!isCanonicalUuid(settings.modelId)) return null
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
  TASK_BUDGET: 'ai.runtime.notification.entry.TASK_BUDGETTitle',
}

/**
 * FORK Entry 的模型可见固定英文通知正文（与后端 ForkPayload.NOTICE 保持逐字一致）。
 * 只陈述事实，不包含行为引导，也不是更高权限的 system 指令。
 */
const FORK_NOTICE_TEXT =
  'This thread was forked. Earlier tool calls and background tasks will not resume or report here. Subagent thread IDs inherited from history are no longer valid.'

const FORK_TITLE_KEYS: Record<string, TranslationKey> = {
  BRANCH: 'ai.runtime.entry.forkBranchTitle',
  SESSION: 'ai.runtime.entry.forkSessionTitle',
}

/**
 * fork 事实节点（FORK Entry）：呈现固定英文通知正文与真实 mode/sourceEntryId/sourceThreadId，
 * 与平台系统通知一样使用独立系统外观，绝不伪装成人类输入，也不进入可编辑草稿。
 */
export function projectForkEntry(
  entry: HarnessSessionEntryDTO,
  payload: unknown,
): EntryForkMessage {
  const record = payload != null && typeof payload === 'object' && !Array.isArray(payload)
    ? payload as Record<string, unknown>
    : {}
  const mode = typeof record.mode === 'string' ? record.mode : ''
  const sourceEntryId = typeof record.sourceEntryId === 'string' && record.sourceEntryId
    ? record.sourceEntryId
    : null
  const sourceThreadId = typeof record.sourceThreadId === 'string' && record.sourceThreadId
    ? record.sourceThreadId
    : null
  const titleKey = FORK_TITLE_KEYS[mode] ?? 'ai.runtime.entry.forkTitle'
  return {
    ...eventFields(entry, translate(titleKey), FORK_NOTICE_TEXT),
    kind: 'fork',
    fork: { mode, sourceEntryId, sourceThreadId },
  }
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
  const message = record.message
  const text = message != null && typeof message === 'object' && !Array.isArray(message)
    ? messageContentsText((message as Record<string, unknown>).contents)
    : ''
  const job = kind === 'JOB_RESULT' ? parseJobReceipt(record.job) : null
  const titleKey = kind === 'JOB_RESULT' && !job ? undefined : NOTIFICATION_TITLE_KEYS[kind]
  return {
    ...eventFields(
      entry,
      titleKey != null
        ? translate(titleKey)
        : translate('ai.runtime.notification.entry.unknownTitle'),
      text || translate('ai.runtime.notification.entry.emptyText'),
    ),
    kind: 'notification',
    notification: { kind, sourceThreadId, job },
  }
}

/** NOTIFICATION 的 message 是 USER AgentMessage；只提取文本内容作为展示事实。 */
function messageContentsText(contents: unknown): string {
  if (!Array.isArray(contents)) {
    return ''
  }
  return contents
    .map((content) => {
      if (content == null || typeof content !== 'object' || Array.isArray(content)) {
        return ''
      }
      const record = content as Record<string, unknown>
      if (record.type !== 'text') {
        return ''
      }
      return typeof record.text === 'string' ? record.text : ''
    })
    .filter(Boolean)
    .join('\n')
    .trim()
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
