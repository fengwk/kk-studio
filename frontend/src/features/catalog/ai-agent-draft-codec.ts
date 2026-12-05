import type { AgentDraft } from '@/features/catalog/ai-console-types'
import { trimToNull } from '@/features/catalog/ai-resource-draft-primitives'
import { translate } from '@/shared/i18n'
import type {
  AgentCreateDTO,
  AgentDTO,
  AgentUpdateDTO,
  ModelDTO,
} from '@/shared/api/generated/contracts'

export const LOCAL_RUNTIMES = ['claude', 'codex', 'opencode', 'pi', 'antigravity'] as const

function normalizeValues(items: string[] | null | undefined): string[] {
  if (!items?.length) return []
  return items.map((item) => item.trim()).filter(Boolean)
}

function normalizeUnique(items: string[], kind: 'tools' | 'skills' | 'subagents'): string[] {
  const values = normalizeValues(items)
  const seen = new Set<string>()
  const duplicates = new Set<string>()
  for (const value of values) {
    if (seen.has(value)) duplicates.add(value)
    seen.add(value)
  }
  if (duplicates.size) {
    throw new Error(translate('ai.catalog.validation.capabilityDuplicate', {
      kind,
      names: [...duplicates].join(', '),
    }))
  }
  return values
}

export function emptyAgentDraft(model?: ModelDTO): AgentDraft {
  return {
    name: '',
    description: '',
    driver: 'builtin',
    systemPrompt: '',
    defaultModelId: model?.id ?? '',
    variant: '',
    tools: [],
    skills: [],
    subagentIds: [],
    runtime: '',
    model: '',
    effort: '',
    nativeAgent: '',
    launchArgs: [],
  }
}

export function toAgentDraft(agent: AgentDTO): AgentDraft {
  return {
    name: agent.name,
    description: agent.description || '',
    driver: agent.driver,
    systemPrompt: agent.systemPrompt || '',
    defaultModelId: agent.defaultModelId ?? '',
    variant: agent.variant ?? '',
    tools: normalizeValues(agent.tools),
    skills: normalizeValues(agent.skills),
    subagentIds: normalizeValues(agent.subagentIds),
    runtime: agent.runtime ?? '',
    model: agent.model ?? '',
    effort: agent.effort ?? '',
    nativeAgent: agent.nativeAgent ?? '',
    launchArgs: agent.launchArgs ? [...agent.launchArgs] : [],
  }
}

function editableProperties(draft: AgentDraft) {
  const name = draft.name.trim()
  if (!name) throw new Error('name must not be blank')
  const defaultModelId = trimToNull(draft.defaultModelId)
  if (defaultModelId && !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(defaultModelId)) {
    throw new Error('defaultModelId must be a UUID')
  }
  const driver = draft.driver.trim() || 'builtin'
  if (driver === 'builtin') {
    if (!defaultModelId) throw new Error('defaultModelId is required for builtin Agents')
    return {
      name,
      description: trimToNull(draft.description),
      driver,
      systemPrompt: trimToNull(draft.systemPrompt),
      defaultModelId,
      variant: trimToNull(draft.variant),
      tools: normalizeUnique(draft.tools, 'tools'),
      skills: normalizeUnique(draft.skills, 'skills'),
      subagentIds: normalizeUnique(draft.subagentIds, 'subagents'),
      runtime: null,
      model: null,
      effort: null,
      nativeAgent: null,
      launchArgs: [],
    }
  }
  if (driver !== 'local') throw new Error('driver must be builtin or local')
  const runtime = trimToNull(draft.runtime)
  if (!LOCAL_RUNTIMES.some((value) => value === runtime)) {
    throw new Error(translate('ai.catalog.validation.localRuntime'))
  }
  const nativeAgent = trimToNull(draft.nativeAgent)
  const launchArgs = [...draft.launchArgs]
  if (nativeAgent && runtime !== 'claude') {
    throw new Error(translate('ai.catalog.validation.nativeAgentUnsupported'))
  }
  if (launchArgs.length && runtime === 'pi') {
    throw new Error(translate('ai.catalog.validation.launchArgsUnsupported'))
  }
  return {
    name,
    description: trimToNull(draft.description),
    driver,
    systemPrompt: null,
    defaultModelId: null,
    variant: null,
    tools: [],
    skills: [],
    subagentIds: [],
    runtime,
    model: trimToNull(draft.model),
    effort: trimToNull(draft.effort),
    nativeAgent,
    launchArgs,
  }
}

export function toEditableAgent(draft: AgentDraft): AgentCreateDTO {
  return editableProperties(draft)
}

export function toEditableAgentUpdate(
  draft: AgentDraft,
): Omit<AgentUpdateDTO, 'expectedVersion'> {
  const { name, ...properties } = editableProperties(draft)
  void name
  return properties
}
