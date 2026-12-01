import { useQuery, useQueryClient, type UseQueryResult } from '@tanstack/react-query'
import { request } from '@/shared/api/client'
import type { InteractionDTO, WorkspaceDTO } from '@/shared/api/generated/contracts'
import { useResourceSync } from '@/shared/app-events/useResourceSync'

export type InboxInteraction = Pick<InteractionDTO, 'rootThreadId' | 'createdAt'> & {
  source: { kind: 'WORKSPACE'; id: string; title?: string | null } | { kind: 'AGENT_TASK'; title?: string | null }
}

export type WorkspaceInboxState = {
  queryKey: readonly unknown[]
  pending: UseQueryResult<InboxInteraction[], Error>
}

async function listPending(workspaceIds: string[], signal: AbortSignal) {
  const allowed = new Set(workspaceIds)
  const roots = new Map<string, InboxInteraction>()
  let cursor: string | undefined
  do {
    const page = await request('GET /api/harness/interactions', { query: { cursor, limit: 100 } }, { signal })
    for (const { type, rootThreadId, source, createdAt } of page.items) {
      if (type === 'ENVIRONMENT_WAIT') continue
      const last = roots.get(rootThreadId)
      if (last && createdAt <= last.createdAt) continue
      if (source.kind === 'WORKSPACE' && source.id && allowed.has(source.id)) {
        roots.set(rootThreadId, { rootThreadId, createdAt, source: { kind: 'WORKSPACE', id: source.id, title: source.title } })
      } else if (source.kind === 'AGENT_TASK') {
        roots.set(rootThreadId, { rootThreadId, createdAt, source: { kind: 'AGENT_TASK', title: source.title } })
      }
    }
    cursor = page.nextCursor ?? undefined
  } while (cursor)
  return [...roots.values()].sort((a, b) => Number(b.source.kind === 'WORKSPACE') - Number(a.source.kind === 'WORKSPACE') || b.createdAt - a.createdAt)
}

export function useWorkspaceInboxState(userId: string, spaces: Pick<WorkspaceDTO, 'id'>[]): WorkspaceInboxState {
  const client = useQueryClient()
  // Membership changes retire the old Inbox rows and in-flight reads, not just their links.
  const workspaceIds = spaces.map(space => space.id).sort()
  const queryKey = ['workspace-inbox', userId, workspaceIds] as const
  const pending = useQuery({ queryKey, queryFn: ({ signal }) => listPending(workspaceIds, signal), staleTime: 10_000, gcTime: 0 })
  useResourceSync({ kind: 'interactions' }, { sync: async () => {
    await client.cancelQueries({ queryKey, exact: true })
    await client.invalidateQueries({ queryKey, exact: true })
  }, syncOn: name => name === 'changed' })
  return { queryKey, pending }
}
