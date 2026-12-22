import type { AgentDTO, EnvironmentDTO } from '@/shared/api/generated/contracts'
import { naturalNameCompare } from '@/shared/lib/search-utils'

export function groupAgents(agents: AgentDTO[], environments: EnvironmentDTO[], searching = false) {
  const sorted = [...agents].sort((a, b) => naturalNameCompare(a.name, b.name))
  const groups = [
    { id: 'builtin', name: '', ready: null as boolean | null, agents: sorted.filter(a => a.driver !== 'local') },
    ...[...environments].sort((a, b) => Number(b.ready) - Number(a.ready) || naturalNameCompare(a.name, b.name))
      .map(e => ({ id: e.id, name: e.name, ready: e.ready, agents: sorted.filter(a => a.driver === 'local' && a.environmentId === e.id) })),
    { id: 'unavailable', name: '', ready: null, agents: sorted.filter(a => a.driver === 'local' && !environments.some(e => e.id === a.environmentId)) },
  ]
  return groups.filter(g => g.agents.length > 0 || (!searching && (g.id === 'builtin' || g.ready === true)))
}
