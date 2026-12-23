import { naturalNameCompare } from './search-utils'
import { formatAgentLabel } from './agent-label'
import type { SelectOption } from '@/shared/ui/controls/select-option'

interface AgentIdentity {
  id: string
  name: string
  driver: string
  environmentId?: string | null
  environmentName?: string | null
  environmentReady?: boolean | null
}
interface EnvironmentIdentity {
  id: string
  name: string
  ready?: boolean | null
}

export function groupAgents<T extends AgentIdentity>(
  agents: T[], environments: EnvironmentIdentity[], searching = false,
) {
  const sorted = [...agents].sort((a, b) => naturalNameCompare(a.name, b.name))
  const known = new Map(environments.map(e => [e.id, e]))
  for (const agent of agents) {
    if (agent.driver === 'local' && agent.environmentId && agent.environmentName && !known.has(agent.environmentId)) {
      known.set(agent.environmentId, {
        id: agent.environmentId, name: agent.environmentName, ready: agent.environmentReady,
      })
    }
  }
  const groups = [
    { id: 'builtin', name: '', ready: null as boolean | null, agents: sorted.filter(a => a.driver !== 'local') },
    ...[...known.values()].sort((a, b) =>
      Number(b.ready === true) - Number(a.ready === true) || naturalNameCompare(a.name, b.name))
      .map(e => ({
        id: e.id, name: e.name, ready: e.ready ?? null,
        agents: sorted.filter(a => a.driver === 'local' && a.environmentId === e.id),
      })),
    {
      id: 'unavailable', name: '', ready: null,
      agents: sorted.filter(a => a.driver === 'local' && !known.has(a.environmentId ?? '')),
    },
  ]
  return groups.filter(g => g.agents.length > 0 || (!searching && (g.id === 'builtin' || g.ready === true)))
}

export function agentSelectOptions<T extends AgentIdentity>(
  agents: T[],
  environments: EnvironmentIdentity[],
  labels: { builtin: string; unavailable: string; ownership: (agent: T) => string },
): SelectOption[] {
  return groupAgents(agents, environments, true).flatMap(group => group.agents.map(agent => {
    const duplicate = group.agents.filter(other => other.name === agent.name).length > 1
    return {
      value: agent.id,
      label: duplicate ? `${agent.name} (${labels.ownership(agent)})` : agent.name,
      triggerLabel: formatAgentLabel(agent.name, agent.environmentName || group.name),
      group: {
        id: group.id,
        label: group.name || (group.id === 'builtin' ? labels.builtin : labels.unavailable),
        ready: group.ready,
      },
    }
  }))
}
