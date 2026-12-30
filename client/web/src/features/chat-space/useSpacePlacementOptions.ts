import { useQuery, type QueryStatus } from '@tanstack/react-query'
import { agentSelectOptions } from '@/shared/lib/agent-groups'
import { useI18n } from '@/shared/i18n'
import type { SelectOption } from '@/shared/lib/select-option'
import { chatSpaceAgentsQuery, chatSpaceEnvironmentsQuery } from './queries'

export interface PlacementChoices {
  options: SelectOption[]
  status: QueryStatus
  /** Display names for assets that may be missing from the selectable options (e.g. offline bindings). */
  labels?: ReadonlyMap<string, string>
}

export interface PlacementAgentChoices extends PlacementChoices {
  /** Environment each Local Agent is pinned to; Builtin Agents map to null. */
  environmentByAgent?: ReadonlyMap<string, string | null>
}

/** Session placement use the same eligible assets, not the personal settings inventory. */
export function useSpacePlacementOptions(spaceId: string, userId: string, enabled = true) {
  const { t } = useI18n()
  const environments = useQuery({ ...chatSpaceEnvironmentsQuery(spaceId), enabled })
  const spaceAgents = useQuery({ ...chatSpaceAgentsQuery(spaceId), enabled })

  function option(asset: { id: string; name: string }, owned: boolean): SelectOption {
    return { value: asset.id, label: `${asset.name} (${t(owned ? 'chatSpace.owned' : 'chatSpace.shared')})` }
  }

  const agents = spaceAgents.data
  const agentChoices: PlacementAgentChoices = {
    status: agents ? 'success' : spaceAgents.status,
    options: agents ? agentSelectOptions(agents, environments.data ?? [], {
      builtin: t('ai.catalog.group.builtin'),
      unavailable: t('ai.catalog.form.environmentUnavailable'),
      ownership: agent => t(agent.ownerId === userId ? 'chatSpace.owned' : 'chatSpace.shared'),
    }) : [],
    ...(agents ? { environmentByAgent: new Map(agents.map(agent => [agent.id, agent.driver === 'local' ? agent.environmentId ?? null : null])) } : {}),
  }
  const environmentsLoaded = environments.data != null
  const environmentChoices: PlacementChoices = {
    status: environmentsLoaded ? 'success' : environments.status,
    options: environmentsLoaded ? environments.data.filter(env => env.status === 'READY').map(env => option(env, env.ownerId === userId)) : [],
    ...(environments.data
      ? { labels: new Map(environments.data.map(env => [env.id, env.name])) }
      : {}),
  }
  return {
    agents: agentChoices,
    environments: environmentChoices,
    pending: agentChoices.status === 'pending' || environmentChoices.status === 'pending',
    failed: agentChoices.status === 'error' || environmentChoices.status === 'error',
  }
}
