import type { AgentDraft } from '@/features/catalog/ai-console-types'
import { trimToNull } from '@/features/catalog/ai-resource-draft-primitives'
import { DraftError } from '@/features/catalog/draft-error'
import {
  isSupportedLocalRuntime,
  runtimeSupportsLaunchArgs,
  runtimeSupportsSkills,
} from '@/features/catalog/agent-runtime-catalog'
import { translate } from '@/shared/i18n'
import type {
  AgentCreateDTO,
  AgentDTO,
  AgentUpdateDTO,
  ModelDTO,
} from '@/shared/api/generated/contracts'

import { isCanonicalPositiveSigned64 } from '@/shared/lib/decimal'

export const MAX_AGENT_SKILLS = 128

function normalizeValues(items: string[] | null | undefined): string[] {
  if (!items?.length) return []
  return items.map((item) => item.trim()).filter(Boolean)
}

function normalizeUnique(items: string[], kind: 'tools' | 'subagents'): string[] {
  const values = normalizeValues(items)
  const seen = new Set<string>()
  const duplicates = new Set<string>()
  for (const value of values) {
    if (seen.has(value)) duplicates.add(value)
    seen.add(value)
  }
  if (duplicates.size) {
    throw new DraftError(kind === 'tools' ? 'tools' : 'subagentIds', translate('ai.catalog.validation.capabilityDuplicate', {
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
    skillIds: [],
    useProjectSkills: false,
    allowDelegation: false,
    subagentIds: [],
    environmentId: '',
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
    skillIds: [...agent.skillIds],
    useProjectSkills: agent.useProjectSkills,
    allowDelegation: agent.allowDelegation,
    subagentIds: normalizeValues(agent.subagentIds),
    environmentId: agent.environmentId ?? '',
    runtime: agent.runtime ?? '',
    model: agent.model ?? '',
    effort: agent.effort ?? '',
    nativeAgent: agent.nativeAgent ?? '',
    launchArgs: agent.launchArgs ? [...agent.launchArgs] : [],
  }
}

function editableProperties(draft: AgentDraft): AgentCreateDTO {
  const name = draft.name.trim()
  if (!name) throw new DraftError('name', translate('ai.catalog.validation.name'))
  const defaultModelId = draft.defaultModelId || null
  if (defaultModelId && !isCanonicalPositiveSigned64(defaultModelId)) {
    throw new DraftError('defaultModelId', translate('ai.catalog.validation.businessIdFormat'))
  }
  const skillIds = [...draft.skillIds]
  if (skillIds.length > MAX_AGENT_SKILLS) {
    throw new DraftError('skillIds', translate('ai.catalog.validation.skillsLimit', { max: MAX_AGENT_SKILLS }))
  }
  const driver = draft.driver.trim() || 'builtin'
  if (driver === 'builtin') {
    if (!defaultModelId) throw new DraftError('defaultModelId', translate('ai.catalog.validation.agentModel'))
    return {
      name,
      description: trimToNull(draft.description),
      driver,
      systemPrompt: trimToNull(draft.systemPrompt),
      defaultModelId,
      variant: trimToNull(draft.variant),
      tools: normalizeUnique(draft.tools, 'tools'),
      skillIds,
      useProjectSkills: draft.useProjectSkills,
      allowDelegation: draft.allowDelegation,
      subagentIds: normalizeUnique(draft.subagentIds, 'subagents'),
      environmentId: null,
      runtime: null,
      model: null,
      effort: null,
      nativeAgent: null,
      launchArgs: [],
    }
  }
  if (driver !== 'local') {
    throw new DraftError('general', translate('ai.catalog.validation.saveForm'))
  }
  const environmentId = draft.environmentId
  if (!environmentId) {
    throw new DraftError('environmentId', translate('ai.catalog.validation.environmentId'))
  }
  if (!isCanonicalPositiveSigned64(environmentId)) {
    throw new DraftError('environmentId', translate('ai.catalog.validation.businessIdFormat'))
  }
  const runtime = trimToNull(draft.runtime)
  if (!runtime || !isSupportedLocalRuntime(runtime)) {
    throw new DraftError('runtime', translate('ai.catalog.validation.localRuntime'))
  }
  const nativeAgent = trimToNull(draft.nativeAgent)
  const launchArgs = [...draft.launchArgs]
  if (nativeAgent && runtime !== 'claude') {
    throw new DraftError('runtime', translate('ai.catalog.validation.nativeAgentUnsupported'))
  }
  if (launchArgs.length && !runtimeSupportsLaunchArgs(runtime)) {
    throw new DraftError('runtime', translate('ai.catalog.validation.launchArgsUnsupported'))
  }
  if ((skillIds.length || draft.useProjectSkills) && !runtimeSupportsSkills(runtime)) {
    throw new DraftError('skillIds', translate('ai.catalog.validation.skillsUnsupportedRuntime'))
  }
  return {
    name,
    description: trimToNull(draft.description),
    driver,
    systemPrompt: null,
    defaultModelId: null,
    variant: null,
    tools: [],
    skillIds,
    useProjectSkills: draft.useProjectSkills,
    allowDelegation: draft.allowDelegation,
    subagentIds: [],
    environmentId,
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
