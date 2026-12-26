import type { AgentDTO } from '@/shared/api/generated/contracts'
import { useQuery, type QueryStatus } from '@tanstack/react-query'
import { agentSelectOptions } from '@/shared/lib/agent-groups'
import { ownAgentsQuery } from '@/shared/api/catalog-queries'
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

/** Session and schedule placement use the same eligible assets, not the personal settings inventory. */
export function useSpacePlacementOptions(spaceId: string, userId: string, enabled = true) {
  const { t } = useI18n()
  const environments = useQuery({ ...chatSpaceEnvironmentsQuery(spaceId), enabled })
  const spaceAgents = useQuery({ ...chatSpaceAgentsQuery(spaceId), enabled })
  const personal = useQuery({ ...ownAgentsQuery, enabled })

  function option(asset: { id: string; name: string }, owned: boolean): SelectOption {
    return { value: asset.id, label: `${asset.name} (${t(owned ? 'chatSpace.owned' : 'chatSpace.shared')})` }
  }

  type PlacementAgent = Pick<AgentDTO,
    'id' | 'name' | 'driver' | 'environmentId' | 'environmentName' | 'environmentReady'
  > & { owned: boolean }
  const agents = new Map<string, PlacementAgent>(
    (personal.data ?? []).map(agent => [agent.id, { ...agent, owned: true }]),
  )
  for (const agent of spaceAgents.data ?? []) {
    if (!agents.has(agent.id)) agents.set(agent.id, { ...agent, owned: agent.ownerId === userId })
  }

  const environmentByAgent = new Map<string, string | null>()
  const boundEnvironment = (agent: { driver: string; environmentId?: string | null }) => (
    agent.driver === 'local' ? agent.environmentId ?? null : null
  )
  const agentsLoaded = personal.data != null && spaceAgents.data != null
  if (agentsLoaded) {
    for (const agent of personal.data) {
      environmentByAgent.set(agent.id, boundEnvironment(agent))
    }
    for (const agent of spaceAgents.data) {
      if (!environmentByAgent.has(agent.id)) {
        environmentByAgent.set(agent.id, boundEnvironment(agent))
      }
    }
  }

  // Do not select a shared default while the personal inventory is still in flight.
  const agentChoices: PlacementAgentChoices = {
    status: agentsLoaded ? 'success' : personal.isError || spaceAgents.isError ? 'error' : 'pending',
    options: agentsLoaded ? agentSelectOptions([...agents.values()], environments.data ?? [], {
      builtin: t('ai.catalog.group.builtin'),
      unavailable: t('ai.catalog.form.environmentUnavailable'),
      ownership: agent => t(agent.owned ? 'chatSpace.owned' : 'chatSpace.shared'),
    }) : [],
    ...(agentsLoaded ? { environmentByAgent } : {}),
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
