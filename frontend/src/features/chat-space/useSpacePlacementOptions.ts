import { useQuery, type QueryStatus } from '@tanstack/react-query'
import { agentService } from '@/shared/api/agent-service'
import { useI18n } from '@/shared/i18n'
import type { SelectOption } from '@/shared/ui/controls/Select'
import { listChatSpaceAgents, listChatSpaceEnvironments } from './chat-space-api'
import { chatSpaceKeys } from './queries'

export interface PlacementChoices {
  options: SelectOption[]
  status: QueryStatus
}

/** Session and schedule placement use the same eligible assets, not the personal settings inventory. */
export function useSpacePlacementOptions(spaceId: string, userId: string, enabled = true) {
  const { t } = useI18n()
  const environments = useQuery({
    queryKey: [...chatSpaceKeys.space(spaceId), 'environments'],
    queryFn: ({ signal }) => listChatSpaceEnvironments(spaceId, signal),
    enabled,
  })
  const spaceAgents = useQuery({
    queryKey: chatSpaceKeys.agents(spaceId),
    queryFn: ({ signal }) => listChatSpaceAgents(spaceId, signal),
    enabled,
  })
  const personal = useQuery({
    queryKey: ['catalog-agents', userId],
    queryFn: ({ signal }) => agentService.listAgents(signal),
    enabled,
  })

  function option(asset: { id: string; name: string }, owned: boolean): SelectOption {
    return { value: asset.id, label: `${asset.name} (${t(owned ? 'chatSpace.owned' : 'chatSpace.shared')})` }
  }

  // Own assets stay first and keep their owner label when also shared with this space.
  const agents = new Map<string, SelectOption>()
  for (const agent of personal.data ?? []) {
    if (!agent.archived) agents.set(agent.id, option(agent, true))
  }
  for (const agent of spaceAgents.data ?? []) {
    if (!agents.has(agent.id)) agents.set(agent.id, option(agent, agent.ownerId === userId))
  }

  // Do not select a shared default while the personal inventory is still in flight.
  const agentChoices: PlacementChoices = {
    status: personal.isError || spaceAgents.isError ? 'error' : personal.isPending || spaceAgents.isPending ? 'pending' : 'success',
    options: personal.isSuccess && spaceAgents.isSuccess ? [...agents.values()] : [],
  }
  const environmentChoices: PlacementChoices = {
    status: environments.status,
    options: environments.isSuccess ? environments.data.filter(env => env.ready).map(env => option(env, env.ownerId === userId)) : [],
  }
  return {
    agents: agentChoices,
    environments: environmentChoices,
    pending: agentChoices.status === 'pending' || environmentChoices.status === 'pending',
    failed: agentChoices.status === 'error' || environmentChoices.status === 'error',
  }
}
