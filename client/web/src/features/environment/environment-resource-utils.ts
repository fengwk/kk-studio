import { ApiError } from '@/shared/api/client'
import type { InterpolationValues, TranslationKey } from '@/shared/i18n'
import type { BadgeTone } from '@/shared/ui/data/Badge'
import { apiErrorCategoryKey } from '@/shared/lib/user-facing-error'
import type { RuntimeInventoryKind, SkillItem } from './local-resources'

export type Translate = (key: TranslationKey, values?: InterpolationValues) => string

export const SKILL_STATUS_LABEL_KEY: Record<string, TranslationKey> = {
  available: 'ai.environment.skills.status.available',
  installed: 'ai.environment.skills.status.installed',
  local: 'ai.environment.skills.status.local',
  modified: 'ai.environment.skills.status.modified',
  missing: 'ai.environment.skills.status.missing',
  invalid: 'ai.environment.skills.status.invalid',
  current: 'ai.environment.skills.status.current',
  update: 'ai.environment.skills.status.update',
  removed: 'ai.environment.skills.status.removed',
}

export function skillStatusLabel(status: string, t: Translate): string {
  const key = SKILL_STATUS_LABEL_KEY[status]
  return key ? t(key) : status
}

export function skillStatusTone(status: string): BadgeTone {
  switch (status) {
    case 'installed':
    case 'current':
      return 'success'
    case 'available':
    case 'update':
      return 'info'
    case 'modified':
    case 'missing':
      return 'warning'
    case 'invalid':
      return 'danger'
    default:
      return 'neutral'
  }
}

export function shortCommit(commit: string | null | undefined): string {
  if (!commit) return ''
  return commit.length > 7 ? commit.slice(0, 7) : commit
}

/** 手动放入、仅用于预览的候选不提供受管更新或删除；受管但格式无效的条目仍可管理。 */
export function isManagedSkill(item: SkillItem): boolean {
  if (item.status === 'local' || item.status === 'available' || item.status === 'removed') {
    return false
  }
  if (item.status === 'invalid') {
    return Boolean(item.repository || item.contentHash)
  }
  return true
}

/** 预览候选与当前环境已存在技能同名时返回冲突状态；候选自身非 available 也视为冲突。 */
export function skillConflictStatus(
  item: SkillItem,
  existingSkills: readonly SkillItem[],
): string | null {
  const existing = existingSkills.find(
    (skill) => skill.name === item.name && skill.status !== 'removed',
  )
  if (existing) return existing.status
  return item.status !== 'available' ? item.status : null
}

export function mergeSkillCheckResult(item: SkillItem, checked: SkillItem | undefined): SkillItem {
  if (!checked || item.status === 'modified' || item.status === 'missing' || item.status === 'invalid') return item
  if (item.contentHash && checked.contentHash && item.contentHash !== checked.contentHash) {
    return item
  }
  return { ...item, ...checked }
}

/** 写操作超时、断连或服务端失败时结果未知，必须回读列表核对而不是断言失败。 */
export function isUncertainWriteError(error: unknown): boolean {
  return error instanceof ApiError
    && ((error.status !== undefined && error.status >= 500)
      || (error.status === undefined && (error.code === 'network_error' || error.code === 'timeout')))
}

export function environmentResourceErrorText(
  error: unknown,
  t: Translate,
  fallbackKey: TranslationKey = 'shared.requestFailed',
): string {
  if (error instanceof ApiError) {
    if (error.code === 'unexpected_response') return t(fallbackKey)
    if (error.detail?.trim()) return error.detail.trim()
    const categoryKey = apiErrorCategoryKey(error)
    if (categoryKey) return t(categoryKey)
    if (error.message.trim()) return error.message.trim()
  } else if (error instanceof Error && error.message.trim()) {
    return error.message.trim()
  }
  return t(fallbackKey)
}

export function isAbsolutePath(value: string): boolean {
  const trimmed = value.trim()
  if (trimmed === '') return false
  return trimmed.startsWith('/')
    || /^[A-Za-z]:[\\/]/u.test(trimmed)
    || trimmed.startsWith('\\\\')
}

export const RUNTIME_INVENTORY_KINDS: readonly RuntimeInventoryKind[] = [
  'skills',
  'commands',
  'tools',
  'mcpServers',
  'models',
]

export const RUNTIME_INVENTORY_KIND_LABEL_KEY: Record<RuntimeInventoryKind, TranslationKey> = {
  skills: 'ai.environment.runtimes.kind.skills',
  commands: 'ai.environment.runtimes.kind.commands',
  tools: 'ai.environment.runtimes.kind.tools',
  mcpServers: 'ai.environment.runtimes.kind.mcpServers',
  models: 'ai.environment.runtimes.kind.models',
}
