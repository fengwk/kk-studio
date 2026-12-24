import { ApiError } from '@/shared/api/client'
import type { InterpolationValues, TranslationKey } from '@/shared/i18n'
import { apiErrorCategoryKey } from '@/shared/lib/user-facing-error'
import type { RuntimeInventoryKind } from './local-resources'

export type Translate = (key: TranslationKey, values?: InterpolationValues) => string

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
