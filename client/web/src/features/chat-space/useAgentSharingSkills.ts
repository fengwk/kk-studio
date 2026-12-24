import { useQuery } from '@tanstack/react-query'
import { agentService } from '@/shared/api/agent-service'
import type { AgentDTO } from '@/shared/api/generated/contracts'
import { queryKeys } from '@/shared/lib/query-keys'

/**
 * 共享自有 Agent 前需要告知的技能事实。空间目录不含技能选择，因此读取个人 Agent 目录；
 * `ready` 为 false 时结论未知，调用方不得提交共享。
 */
export function useAgentSharingSkills(agentId: string | undefined) {
  const catalog = useQuery({
    queryKey: queryKeys.agents.list,
    enabled: agentId != null,
    queryFn: ({ signal }) => agentService.listAgents(signal),
  })
  return {
    ready: catalog.isSuccess && !catalog.isFetching,
    failed: catalog.isError,
    retry: () => void catalog.refetch(),
    installsSkills: agentId != null && selectsSkills(catalog.data ?? [], agentId),
  }
}

/** Agent 本身或任一层子 Agent 选用了技能。 */
function selectsSkills(agents: readonly AgentDTO[], rootId: string): boolean {
  const byId = new Map(agents.map(agent => [agent.id, agent]))
  const pending = [rootId]
  const visited = new Set<string>()
  while (pending.length > 0) {
    const id = pending.pop()!
    const agent = byId.get(id)
    if (agent == null || visited.has(id)) continue
    if (agent.skillIds.length > 0) return true
    visited.add(id)
    pending.push(...agent.subagentIds)
  }
  return false
}
