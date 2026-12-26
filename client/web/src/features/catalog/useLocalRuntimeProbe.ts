import { useQuery } from '@tanstack/react-query'
import { localRuntimesQueryOptions } from '@/features/environment/environment-queries'
import type { LocalRuntime } from '@/features/environment/local-resources'

export interface LocalRuntimeProbeState {
  status: 'idle' | 'loading' | 'ready' | 'error'
  runtimes: LocalRuntime[]
  retry: () => void
}

/** Probe the selected Environment on demand; offline Environments keep their editable fallback options. */
export function useLocalRuntimeProbe(environmentId: string, enabled: boolean): LocalRuntimeProbeState {
  const active = enabled && environmentId !== ''
  const probe = useQuery({ ...localRuntimesQueryOptions(environmentId), enabled: active })
  const status: LocalRuntimeProbeState['status'] = !active
    ? 'idle'
    : probe.isPending || (probe.isError && probe.isFetching)
      ? 'loading'
      : probe.isError ? 'error' : 'ready'
  return {
    status,
    runtimes: status === 'ready' ? (probe.data ?? []) : [],
    retry: () => { void probe.refetch({ cancelRefetch: false }) },
  }
}
