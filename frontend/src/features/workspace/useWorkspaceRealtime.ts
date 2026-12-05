import { useResourceSync } from '@/shared/app-events/useResourceSync'
import { workspaceKeys } from './queries'
import { useQueryClient } from '@tanstack/react-query'

/** ChatSpace changed events are invalidation hints; reload the authoritative flat directory over HTTP. */
export function useWorkspaceRealtime(spaceId: string, onAccessLost?: () => void) {
  const query = useQueryClient()
  useResourceSync({ kind: 'chat-space', id: spaceId }, {
    sync: () => query.invalidateQueries({ queryKey: workspaceKeys.tree(spaceId), exact: true }),
    syncOn: name => name === 'changed',
    onError: code => {
      if (code === 'RESOURCE_NOT_FOUND') onAccessLost?.()
      else void query.invalidateQueries({ queryKey: workspaceKeys.tree(spaceId), exact: true })
    },
  })
}
