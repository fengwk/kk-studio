import type { AgentDTO } from '@/shared/api/generated/contracts'

export const SUBAGENT_ISSUE_KEYS = {
  self: 'ai.catalog.subagent.self',
  duplicate: 'ai.catalog.subagent.duplicate',
} as const

export type SubagentIssue = keyof typeof SUBAGENT_ISSUE_KEYS
type Agent = Pick<AgentDTO, 'id' | 'name'>

/** Match AgentService: NFKC, strip and case-insensitive names. */
export function subagentSelectionIssue(
  candidate: Agent,
  selected: readonly Agent[],
  parentId?: string,
): SubagentIssue | null {
  if (candidate.id === parentId) return 'self'
  const key = (name: string) => name.normalize('NFKC').trim().toLowerCase()
  if (selected.some(agent => agent.id !== candidate.id && key(agent.name) === key(candidate.name))) return 'duplicate'
  return null
}
