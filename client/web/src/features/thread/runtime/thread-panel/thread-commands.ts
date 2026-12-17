import type { TranslationKey } from '@/shared/i18n'
import type { HarnessManualCompactionDTO } from '@/shared/api/generated/contracts'

export type CommandCompactionState =
  | { status: 'checking' }
  | { status: 'busy' }
  | { status: 'failed' }
  | { status: 'ready'; availability: HarnessManualCompactionDTO }

const COMPACTION_DISABLED_REASON_KEYS: Record<string, TranslationKey> = {
  THREAD_STOPPED: 'ai.runtime.command.disabled.compaction.threadStopped',
  THREAD_BUSY: 'ai.runtime.command.disabled.compaction.threadBusy',
  OWNERSHIP_BARRIER: 'ai.runtime.command.disabled.compaction.ownershipBarrier',
  NO_RESOLVED_CONTEXT: 'ai.runtime.command.disabled.compaction.noResolvedContext',
  EXECUTION_UNSUPPORTED: 'ai.runtime.command.disabled.compaction.executionUnsupported',
  NOTHING_TO_COMPACT: 'ai.runtime.command.disabled.compaction.nothingToCompact',
}

export function manualCompactionDisabledReasonKey(reason: string | null | undefined): TranslationKey {
  if (reason == null || !reason.trim()) {
    return 'ai.runtime.action.compactUnavailable'
  }
  return COMPACTION_DISABLED_REASON_KEYS[reason] ?? 'ai.runtime.action.compactUnavailable'
}

export function extractManualCompactionDisabledReason(detail: string | null | undefined): string | null {
  if (!detail) {
    return null
  }
  const match = detail.match(
    /\b(THREAD_STOPPED|THREAD_BUSY|OWNERSHIP_BARRIER|NO_RESOLVED_CONTEXT|EXECUTION_UNSUPPORTED|NOTHING_TO_COMPACT)\b/,
  )
  return match?.[1] ?? null
}

export interface ThreadCommand {
  id: string
  label: string
  description: string
  labelKey?: TranslationKey
  descriptionKey?: TranslationKey
  keywords?: string[]
  disabled?: boolean
  disabledReason?: string
  disabledReasonKey?: TranslationKey
}

const COMMAND_META: Record<
  'agent' | 'models' | 'stop' | 'upload' | 'debug' | 'compact' | 'tree',
  { labelKey: TranslationKey; descriptionKey: TranslationKey }
> = {
  agent: {
    labelKey: 'ai.runtime.command.agentLabel',
    descriptionKey: 'ai.runtime.command.agent',
  },
  models: {
    labelKey: 'ai.runtime.command.modelsLabel',
    descriptionKey: 'ai.runtime.command.models',
  },
  stop: {
    labelKey: 'ai.runtime.command.stopLabel',
    descriptionKey: 'ai.runtime.command.stop',
  },
  upload: {
    labelKey: 'ai.runtime.command.uploadLabel',
    descriptionKey: 'ai.runtime.command.upload',
  },
  debug: {
    labelKey: 'ai.runtime.command.debugLabel',
    descriptionKey: 'ai.runtime.command.debug',
  },
  compact: {
    labelKey: 'ai.runtime.command.compactLabel',
    descriptionKey: 'ai.runtime.command.compact',
  },
  tree: {
    labelKey: 'ai.runtime.command.treeLabel',
    descriptionKey: 'ai.runtime.command.tree',
  },
}

/** The user-visible thread composer command registry. */
export const THREAD_COMMANDS: ThreadCommand[] = [
  command('models', ['model', 'variant', 'provider', 'switch']),
  command('stop', ['cancel', 'interrupt', 'thread']),
  command('upload', ['attach', 'file', 'image', 'video', 'audio', 'paste']),
  command('debug', ['log', 'audit', 'activity', 'entry', 'conversation', 'inspect']),
  command('agent', ['agents', 'switch agent']),
]

export type StopCommandAvailability = {
  disabled?: boolean
  disabledReasonKey?: TranslationKey
  descriptionKey?: TranslationKey
}

export function createCompactCommand(
  compactionState: CommandCompactionState | null,
  compactPending = false,
): ThreadCommand {
  const base = command('compact', ['summarize', 'compress', 'context'])
  if (compactPending) {
    return {
      ...base,
      disabled: true,
      disabledReasonKey: 'ai.runtime.command.disabled.compaction.pending',
    }
  }
  if (compactionState?.status === 'busy') {
    return {
      ...base,
      disabled: true,
      disabledReasonKey: 'ai.runtime.command.disabled.compaction.threadBusy',
    }
  }
  if (compactionState == null || compactionState.status === 'checking') {
    return {
      ...base,
      disabled: true,
      disabledReasonKey: 'ai.runtime.command.disabled.compaction.checking',
    }
  }
  if (compactionState.status === 'failed') {
    return {
      ...base,
      disabled: true,
      disabledReasonKey: 'ai.runtime.command.disabled.compaction.checkFailed',
    }
  }
  if (!compactionState.availability.available) {
    return {
      ...base,
      disabled: true,
      disabledReasonKey: manualCompactionDisabledReasonKey(compactionState.availability.disabledReason),
    }
  }
  return base
}

export function createTreeCommand(): ThreadCommand {
  return command('tree', ['directory', 'sidebar', 'explorer', 'focus'])
}

export function dedupeThreadCommands(commands: readonly ThreadCommand[]): ThreadCommand[] {
  const seen = new Set<string>()
  const result: ThreadCommand[] = []
  for (const item of commands) {
    if (!seen.has(item.id)) {
      seen.add(item.id)
      result.push(item)
    }
  }
  return result
}

export function buildThreadCommands({
  includeCompact = false,
  compactionState = null,
  compactPending = false,
  includeTree = false,
  stopAvailability,
}: {
  includeCompact?: boolean
  compactionState?: CommandCompactionState | null
  compactPending?: boolean
  includeTree?: boolean
  stopAvailability?: StopCommandAvailability
}): ThreadCommand[] {
  const items: ThreadCommand[] = THREAD_COMMANDS.map((item) => {
    if (item.id !== 'stop' || stopAvailability == null) {
      return item
    }
    return {
      ...item,
      ...(stopAvailability.descriptionKey != null ? { descriptionKey: stopAvailability.descriptionKey } : {}),
      disabled: Boolean(stopAvailability.disabled),
      ...(stopAvailability.disabled && stopAvailability.disabledReasonKey != null
        ? { disabledReasonKey: stopAvailability.disabledReasonKey }
        : {}),
    }
  })
  if (includeCompact) {
    items.push(createCompactCommand(compactionState, compactPending))
  }
  if (includeTree) {
    items.push(createTreeCommand())
  }
  return dedupeThreadCommands(items)
}

function command(
  id: 'agent' | 'models' | 'stop' | 'upload' | 'debug' | 'compact' | 'tree',
  keywords: string[],
): ThreadCommand {
  const meta = COMMAND_META[id]
  return {
    id,
    label: id,
    description: '',
    labelKey: meta.labelKey,
    descriptionKey: meta.descriptionKey,
    keywords,
  }
}

export function filterThreadCommands(
  query: string,
  commands: ThreadCommand[] = THREAD_COMMANDS,
): ThreadCommand[] {
  const uniqueCommands = dedupeThreadCommands(commands)
  const normalized = query.trim().replace(/^\//, '').toLowerCase()
  if (!normalized) {
    return uniqueCommands
  }
  const result: ThreadCommand[] = []
  const seen = new Set<string>()
  const add = (items: ThreadCommand[]) => {
    for (const item of items) {
      if (!seen.has(item.id)) {
        seen.add(item.id)
        result.push(item)
      }
    }
  }
  add(uniqueCommands.filter((item) => item.id.startsWith(normalized)))
  add(uniqueCommands.filter((item) => item.keywords?.some((keyword) => keyword.startsWith(normalized)) ?? false))
  add(uniqueCommands.filter((item) => `${item.id} ${item.description}`.toLowerCase().includes(normalized)))
  return result
}
