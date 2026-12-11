import { useCallback } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useResourceSync } from '@/shared/app-events/useResourceSync'
import { queryKeys } from '@/shared/lib/query-keys'
import { environmentService } from './environment-service'
import { useEnvironmentStatusRecheck } from './useEnvironmentStatusRecheck'

const empty = [] as const

/** The platform summary endpoint lists only the current user's environments. */
export function useEnvironmentSummaries(enabled = true) {
  const cache = useQueryClient()
  const query = useQuery({
    queryKey: queryKeys.environments.summaries,
    queryFn: environmentService.listEnvironmentSummaries,
    enabled,
  })
  const invalidate = useCallback(() => cache.invalidateQueries({ queryKey: queryKeys.environments.summaries }), [cache])
  useResourceSync(enabled ? { kind: 'environments' } : null, { sync: invalidate, syncOn: name => name === 'changed' })
  useEnvironmentStatusRecheck(enabled ? query.data ?? empty : empty, invalidate)
  return query
}
