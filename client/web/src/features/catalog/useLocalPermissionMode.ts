import { useQuery } from '@tanstack/react-query'
import { localRuntimesQueryOptions } from '@/features/environment/environment-queries'

/** Cards on one Environment share a single probe: each probe starts runtime checks on the user's host. */
export function useLocalPermissionMode(
  environmentId: string | null,
  runtime: string | null | undefined,
  online: boolean,
): string | null | undefined {
  const probe = useQuery({
    ...localRuntimesQueryOptions(environmentId ?? ''),
    enabled: environmentId != null && online,
  })
  if (!online || environmentId == null || !probe.isSuccess) return undefined
  return probe.data.find(item => item.runtime === runtime)?.permissionMode
}
