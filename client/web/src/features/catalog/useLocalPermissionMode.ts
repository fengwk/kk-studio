import { useQuery } from '@tanstack/react-query'
import { listLocalRuntimes } from '@/features/environment/local-resources'

const PROBE_STALE_MILLIS = 5 * 60 * 1000

/** Cards on one Environment share a single probe: each probe starts runtime checks on the user's host. */
export function useLocalPermissionMode(
  environmentId: string | null,
  runtime: string | null | undefined,
  online: boolean,
): string | null | undefined {
  const probe = useQuery({
    queryKey: ['environment-local-runtimes', environmentId],
    queryFn: ({ signal }) => listLocalRuntimes(environmentId!, signal),
    enabled: environmentId != null && online,
    staleTime: PROBE_STALE_MILLIS,
    retry: false,
  })
  return probe.data?.find(item => item.runtime === runtime)?.permissionMode
}
